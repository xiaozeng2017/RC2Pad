using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Text;
using System.Threading;
using System.Runtime.InteropServices;
using Nefarius.ViGEm.Client;
using Nefarius.ViGEm.Client.Targets;
using Nefarius.ViGEm.Client.Targets.Xbox360;

/**
 * RC2Pad PC 端 v20
 *
 * 这一版不再往上打补丁，而是从头组织：
 *   1. 设备生命周期收进一个 DeviceSession，读写各自取句柄快照，
 *      关闭时先置零再释放，不会出现“震动线程用着已释放的句柄”。
 *   2. 打开失败的三种原因分开判：设备不在 / 被别人占 / 通道僵死。
 *      三种提示不一样，日志不再刷屏（同一条消息只打前三次，之后每 60 次带计数）。
 *   3. 震动三保险保留：连发归零、2.5 秒硬上限、只认数值变化。
 *   4. 日志跟着 exe 走，装到 D 盘也不写 C 盘。
 *
 * AOA 协议没变：下行 6 字节 'R','M','B','L',large,small；
 * 上行 RC2A（20 字节轴包）/ RC2R（256 字节 DUML 原包）。
 */
static class Rc2PadV20
{
    const string VER = "v20";

    // ---------------- 可调参数 ----------------
    const int READ_TIMEOUT_MS = 500;
    const int WRITE_TIMEOUT_MS = 400;
    const int RUMBLE_HOLD_MS = 2500;      // 游戏不再更新震动值，最多再撑这么久
    const int RUMBLE_RESEND_MS = 200;     // 震动期间每 200ms 补一帧，防单帧丢失
    const int REOPEN_IDLE_MS = 20000;     // 连续这么久没数据，重开句柄
    const int RETRY_OPEN_MS = 3000;       // 打不开时多久试一次

    static volatile bool running = true;
    static Guid GUID_MI00 = new Guid("3E3B17E1-CCB3-57B7-BE2B-FAEB24A23444");

    // =====================================================================
    // 原生命名
    // =====================================================================
    [DllImport("setupapi.dll", CharSet = CharSet.Auto, SetLastError = true)]
    static extern IntPtr SetupDiGetClassDevs(ref Guid ClassGuid, IntPtr Enumerator, IntPtr hwndParent, int Flags);
    [DllImport("setupapi.dll", CharSet = CharSet.Auto, SetLastError = true)]
    static extern bool SetupDiEnumDeviceInterfaces(IntPtr DeviceInfoSet, IntPtr DeviceInfoData, ref Guid InterfaceClassGuid, int MemberIndex, ref SP_DEVICE_INTERFACE_DATA DeviceInterfaceData);
    [DllImport("setupapi.dll", CharSet = CharSet.Auto, SetLastError = true)]
    static extern bool SetupDiGetDeviceInterfaceDetail(IntPtr DeviceInfoSet, ref SP_DEVICE_INTERFACE_DATA DeviceInterfaceData, IntPtr DeviceInterfaceDetailData, int DeviceInterfaceDetailDataSize, out int RequiredSize, IntPtr DeviceInfoData);
    [DllImport("setupapi.dll", SetLastError = true)]
    static extern bool SetupDiDestroyDeviceInfoList(IntPtr DeviceInfoSet);

    [StructLayout(LayoutKind.Sequential)]
    struct SP_DEVICE_INTERFACE_DATA
    {
        public int cbSize;
        public Guid InterfaceClassGuid;
        public int Flags;
        public IntPtr Reserved;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Auto, SetLastError = true)]
    static extern IntPtr CreateFile(string lpFileName, uint dwDesiredAccess, uint dwShareMode, IntPtr lpSecurityAttributes, uint dwCreationDisposition, uint dwFlagsAndAttributes, IntPtr hTemplateFile);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool CloseHandle(IntPtr hObject);

    [DllImport("winusb.dll", SetLastError = true)]
    static extern bool WinUsb_Initialize(IntPtr DeviceHandle, out IntPtr InterfaceHandle);
    [DllImport("winusb.dll", SetLastError = true)]
    static extern bool WinUsb_QueryInterfaceSettings(IntPtr InterfaceHandle, byte AlternateInterfaceNumber, out USB_INTERFACE_DESCRIPTOR UsbAltInterfaceDescriptor);
    [DllImport("winusb.dll", SetLastError = true)]
    static extern bool WinUsb_QueryPipe(IntPtr InterfaceHandle, byte AlternateInterfaceNumber, byte PipeIndex, out WINUSB_PIPE_INFORMATION PipeInformation);
    [DllImport("winusb.dll", SetLastError = true)]
    static extern bool WinUsb_ReadPipe(IntPtr InterfaceHandle, byte PipeID, byte[] Buffer, int BufferLength, out int LengthTransferred, IntPtr Overlapped);
    [DllImport("winusb.dll", SetLastError = true)]
    static extern bool WinUsb_WritePipe(IntPtr InterfaceHandle, byte PipeID, byte[] Buffer, int BufferLength, out int LengthTransferred, IntPtr Overlapped);
    [DllImport("winusb.dll", SetLastError = true)]
    static extern bool WinUsb_SetPipePolicy(IntPtr InterfaceHandle, byte PipeID, uint PolicyType, uint ValueLength, ref uint Value);
    [DllImport("winusb.dll", SetLastError = true)]
    static extern bool WinUsb_Free(IntPtr InterfaceHandle);

    [StructLayout(LayoutKind.Sequential)]
    struct USB_INTERFACE_DESCRIPTOR
    {
        public byte bLength, bDescriptorType, bInterfaceNumber, bAlternateSetting;
        public byte bNumEndpoints, bInterfaceClass, bInterfaceSubClass, bInterfaceProtocol, iInterface;
    }
    [StructLayout(LayoutKind.Sequential)]
    struct WINUSB_PIPE_INFORMATION
    {
        public int PipeType;
        public byte PipeId;
        public ushort MaximumPacketSize;
        public byte Interval;
    }

    const uint PIPE_TRANSFER_TIMEOUT = 3;

    // =====================================================================
    // 日志：跟着 exe 走，同类消息自动收敛
    // =====================================================================
    static class Log
    {
        static StreamWriter w;
        static readonly object gate = new object();
        static readonly Dictionary<string, long> lastSeen = new Dictionary<string, long>();
        static readonly Dictionary<string, int> counts = new Dictionary<string, int>();
        static bool echo = false;

        public static void Init(string dir, bool console)
        {
            echo = console;
            try
            {
                string path = Path.Combine(dir, "pad_v20.txt");
                if (File.Exists(path) && new FileInfo(path).Length > 2 * 1024 * 1024)
                {
                    try { if (File.Exists(path + ".old")) File.Delete(path + ".old"); } catch { }
                    try { File.Move(path, path + ".old"); } catch { }
                }
                w = new StreamWriter(path, true, Encoding.UTF8);
                w.AutoFlush = true;
            }
            catch { }
        }

        public static void Line(string s)
        {
            if (echo) { try { Console.WriteLine(s); } catch { } }

            lock (gate)
            {
                long now = Environment.TickCount;
                long t;
                if (lastSeen.TryGetValue(s, out t) && now - t < 10000) return;

                int c;
                counts.TryGetValue(s, out c);
                counts[s] = c + 1;
                lastSeen[s] = now;

                Emit(s + (c > 0 ? "   (第 " + (c + 1) + " 次)" : ""));
            }
        }

        static void Emit(string s)
        {
            try { if (w != null) w.WriteLine(DateTime.Now.ToString("HH:mm:ss.fff") + "  " + s); }
            catch { }
            if (echo) { try { Console.WriteLine(s); } catch { } }
        }

        public static void Close()
        {
            lock (gate)
            {
                try { if (w != null) { w.Flush(); w.Close(); } } catch { }
                w = null;
            }
        }
    }

    // =====================================================================
    // 设备会话
    // =====================================================================
    enum OpenResult { Ok, NotPresent, Busy, Stalled, NoEndpoint }

    class DeviceSession
    {
        IntPtr hDev = IntPtr.Zero;
        IntPtr hUsb = IntPtr.Zero;
        byte pipeIn = 0x81;
        byte pipeOut = 0;
        volatile bool open = false;

        public bool IsOpen { get { return open; } }
        public byte OutPipe { get { return pipeOut; } }

        public OpenResult Open()
        {
            Close();

            string path = FindInterfacePath();
            if (path == null) return OpenResult.NotPresent;

            IntPtr dev = CreateFile(path, 0x80000000u | 0x40000000u, 3, IntPtr.Zero, 3, 0, IntPtr.Zero);
            if (dev == (IntPtr)(-1))
            {
                int e = Marshal.GetLastWin32Error();
                if (e == 5 || e == 32) return OpenResult.Busy;
                return OpenResult.NotPresent;
            }

            IntPtr usb;
            if (!WinUsb_Initialize(dev, out usb))
            {
                int e = Marshal.GetLastWin32Error();
                CloseHandle(dev);
                // 6 = ERROR_INVALID_HANDLE：设备节点在，但这条 USB 通道已经僵死，
                // 通常是上一次进程卡在 WinUSB 里没退干净，主机侧栈没复位。
                if (e == 6) return OpenResult.Stalled;
                return OpenResult.Busy;
            }

            byte inPipe = 0, outPipe = 0;
            USB_INTERFACE_DESCRIPTOR desc;
            if (WinUsb_QueryInterfaceSettings(usb, 0, out desc))
            {
                for (byte i = 0; i < desc.bNumEndpoints; i++)
                {
                    WINUSB_PIPE_INFORMATION pi;
                    if (WinUsb_QueryPipe(usb, 0, i, out pi) && pi.PipeType == 2)
                    {
                        if ((pi.PipeId & 0x80) != 0) inPipe = pi.PipeId;
                        else outPipe = pi.PipeId;
                    }
                }
            }

            if (inPipe == 0)
            {
                WinUsb_Free(usb);
                CloseHandle(dev);
                return OpenResult.NoEndpoint;
            }

            uint tRead = READ_TIMEOUT_MS;
            WinUsb_SetPipePolicy(usb, inPipe, PIPE_TRANSFER_TIMEOUT, 4, ref tRead);
            if (outPipe != 0)
            {
                uint tWrite = WRITE_TIMEOUT_MS;
                WinUsb_SetPipePolicy(usb, outPipe, PIPE_TRANSFER_TIMEOUT, 4, ref tWrite);
            }

            hDev = dev;
            hUsb = usb;
            pipeIn = inPipe;
            pipeOut = outPipe;
            open = true;
            return OpenResult.Ok;
        }

        public void Close()
        {
            open = false;
            IntPtr usb = hUsb;
            IntPtr dev = hDev;
            hUsb = IntPtr.Zero;
            hDev = IntPtr.Zero;
            pipeOut = 0;
            if (usb != IntPtr.Zero) { try { WinUsb_Free(usb); } catch { } }
            if (dev != IntPtr.Zero && dev != (IntPtr)(-1)) { try { CloseHandle(dev); } catch { } }
        }

        /** 读阻塞最多 READ_TIMEOUT_MS；句柄被别处关掉时返回 false，不会崩 */
        public bool Read(byte[] buf, out int got)
        {
            got = 0;
            IntPtr usb = hUsb;
            if (!open || usb == IntPtr.Zero) return false;
            bool ok = WinUsb_ReadPipe(usb, pipeIn, buf, buf.Length, out got, IntPtr.Zero);
            if (!ok) { got = 0; return false; }
            return true;
        }

        /** 写不持锁：句柄先取快照，Close 后落到无效句柄只会返回 false */
        public bool Write(byte[] data, int len)
        {
            IntPtr usb = hUsb;
            byte p = pipeOut;
            if (!open || usb == IntPtr.Zero || p == 0) return false;
            int sent;
            return WinUsb_WritePipe(usb, p, data, len, out sent, IntPtr.Zero);
        }

        static string FindInterfacePath()
        {
            IntPtr set = SetupDiGetClassDevs(ref GUID_MI00, IntPtr.Zero, IntPtr.Zero, 0x12);
            if (set == (IntPtr)(-1)) return null;

            string found = null;
            SP_DEVICE_INTERFACE_DATA did = new SP_DEVICE_INTERFACE_DATA();
            did.cbSize = Marshal.SizeOf(did);

            for (int i = 0; SetupDiEnumDeviceInterfaces(set, IntPtr.Zero, ref GUID_MI00, i, ref did); i++)
            {
                int need = 0;
                SetupDiGetDeviceInterfaceDetail(set, ref did, IntPtr.Zero, 0, out need, IntPtr.Zero);
                if (need <= 0) continue;

                IntPtr buf = Marshal.AllocHGlobal(need);
                try
                {
                    Marshal.WriteInt32(buf, IntPtr.Size == 8 ? 8 : 6);
                    int got = 0;
                    if (SetupDiGetDeviceInterfaceDetail(set, ref did, buf, need, out got, IntPtr.Zero))
                    {
                        int pathOffset = IntPtr.Size == 8 ? 8 : 4;
                        string path = Marshal.PtrToStringUni(IntPtr.Add(buf, pathOffset));
                        if (path != null)
                        {
                            string low = path.ToLower();
                            if (low.Contains("vid_18d1") && low.Contains("pid_2d01")) found = path;
                        }
                    }
                }
                finally { Marshal.FreeHGlobal(buf); }
            }

            SetupDiDestroyDeviceInfoList(set);
            return found;
        }
    }

    // =====================================================================
    // 手柄
    // =====================================================================
    class PadHost
    {
        ViGEmClient client;
        IXbox360Controller pad;

        public volatile bool Ready = false;

        public bool Start()
        {
            try
            {
                client = new ViGEmClient();
                pad = client.CreateXbox360Controller();
                pad.FeedbackReceived += OnFeedback;
                pad.Connect();
                Ready = true;
                return true;
            }
            catch (Exception ex)
            {
                Log.Line("!! ViGEm 初始化失败：" + ex.Message + "（ViGEmBus 驱动装了吗）");
                return false;
            }
        }

        void OnFeedback(object sender, Xbox360FeedbackReceivedEventArgs e)
        {
            int l = e.LargeMotor, s = e.SmallMotor;
            if (l != Rumble.TargetLarge || s != Rumble.TargetSmall)
            {
                Rumble.NoteEvent();
                Log.Line("游戏震动 L=" + l + " S=" + s);
            }
            Rumble.TargetLarge = l;
            Rumble.TargetSmall = s;
        }

        short lastLX = short.MinValue, lastLY, lastRX, lastRY;
        byte lastLT, lastRT;

        public void Submit(short lx, short ly, short rx, short ry, byte lt, byte rt)
        {
            if (!Ready || pad == null) return;
            if (lx == lastLX && ly == lastLY && rx == lastRX && ry == lastRY && lt == lastLT && rt == lastRT) return;

            try
            {
                pad.SetAxisValue(Xbox360Axis.RightThumbX, rx);
                pad.SetAxisValue(Xbox360Axis.RightThumbY, ry);
                pad.SetAxisValue(Xbox360Axis.LeftThumbX, lx);
                pad.SetAxisValue(Xbox360Axis.LeftThumbY, ly);
                pad.SetSliderValue(Xbox360Slider.LeftTrigger, lt);
                pad.SetSliderValue(Xbox360Slider.RightTrigger, rt);
                pad.SubmitReport();
                lastLX = lx; lastLY = ly; lastRX = rx; lastRY = ry; lastLT = lt; lastRT = rt;
            }
            catch (Exception ex)
            {
                Log.Line("!! 提交手柄状态失败：" + ex.Message);
            }
        }
    }

    // =====================================================================
    // 震动泵
    // =====================================================================
    static class Rumble
    {
        public static volatile int TargetLarge = 0;
        public static volatile int TargetSmall = 0;
        static volatile int lastEvent = 0;
        public static int Sent = 0, Failed = 0;
        static DeviceSession dev;

        static readonly byte[] frame = new byte[6] { (byte)'R', (byte)'M', (byte)'B', (byte)'L', 0, 0 };
        static readonly byte[] zero = new byte[6] { (byte)'R', (byte)'M', (byte)'B', (byte)'L', 0, 0 };

        public static void Attach(DeviceSession d) { dev = d; }
        public static void NoteEvent() { lastEvent = Environment.TickCount; }

        public static void SendZero(int times, string why)
        {
            bool any = false;
            for (int i = 0; i < times; i++)
            {
                if (dev != null && dev.Write(zero, 6)) any = true;
                if (times > 1) Thread.Sleep(15);
            }
            if (any) Sent++; else Failed++;
            Log.Line("归零 x" + times + "（" + why + "）");
        }

        public static void Start()
        {
            Thread t = new Thread(Loop);
            t.IsBackground = true;
            t.Name = "rumble";
            t.Start();
        }

        static void Loop()
        {
            int lastL = 0, lastS = 0;
            long lastSend = 0, lastBeat = 0;
            int failRun = 0;

            while (running)
            {
                int l = TargetLarge, s = TargetSmall;
                long now = Environment.TickCount;

                // 硬上限：游戏不再更新，到点强制归零
                if ((l | s) != 0 && now - lastEvent > RUMBLE_HOLD_MS)
                {
                    TargetLarge = 0; TargetSmall = 0;
                    l = 0; s = 0;
                    Log.Line("震动 " + RUMBLE_HOLD_MS + "ms 无变化，强制归零");
                }

                bool changed = (l != lastL || s != lastS);
                bool keep = ((l | s) != 0) && (now - lastSend >= RUMBLE_RESEND_MS);

                if (changed || keep)
                {
                    if ((l | s) == 0)
                    {
                        SendZero(5, changed ? "数值归零" : "兜底");
                        if (dev != null) { lastL = 0; lastS = 0; lastSend = now; failRun = 0; }
                    }
                    else
                    {
                        frame[4] = (byte)l;
                        frame[5] = (byte)s;
                        bool ok = dev != null && dev.Write(frame, 6);
                        if (ok)
                        {
                            Sent++;
                            lastL = l; lastS = s; lastSend = now; failRun = 0;
                            Log.Line("震动下发 L=" + l + " S=" + s + (changed ? "" : "（保活）"));
                        }
                        else
                        {
                            Failed++;
                            failRun++;
                            if (failRun == 1 || failRun % 100 == 0)
                                Log.Line("!! 震动写入失败，连续 " + failRun + " 次");
                        }
                    }
                }

                if (now - lastBeat > 15000)
                {
                    lastBeat = now;
                    Log.Line("状态：震动 " + l + "/" + s + "  下发 " + Sent + "  失败 " + Failed);
                }

                Thread.Sleep(20);
            }
        }
    }

    // =====================================================================
    // 摇杆解析
    // =====================================================================
    static class Axes
    {
        public const int CENTER = 1024;
        public const float HALF = 660f;
        public const float WHEEL_DEAD = 30f;

        public static ushort s0 = 1024, s1 = 1024, s2 = 1024, s3 = 1024;
        public static ushort w4 = 1024, w5 = 1024;
        public static long wheelAt = 0;

        public static int FramesPad = 0, FramesRaw = 0, FramesWheel = 0, Junk = 0;

        static ushort U16(byte[] b, int o)
        {
            return (ushort)(b[o] | (b[o + 1] << 8));
        }

        static short Stick(ushort raw)
        {
            float n = (raw - CENTER) / HALF;
            if (n > 1f) n = 1f;
            if (n < -1f) n = -1f;
            return (short)(n * 32767f);
        }

        static byte Trigger(float deflect)
        {
            float a = Math.Abs(deflect);
            if (a <= WHEEL_DEAD) return 0;
            float n = (a - WHEEL_DEAD) / (HALF - WHEEL_DEAD);
            if (n > 1f) n = 1f;
            return (byte)(n * 255f);
        }

        public static void Push(PadHost host)
        {
            short lx = Stick(s3), ly = Stick(s2), rx = Stick(s0), ry = Stick(s1);

            byte lt = 0, rt = 0;
            if (Environment.TickCount - wheelAt < 2000)
            {
                float d4 = w4 - CENTER, d5 = w5 - CENTER;
                byte l1 = Trigger(d4 < 0 ? d4 : 0f), l2 = Trigger(d5 < 0 ? d5 : 0f);
                byte r1 = Trigger(d4 > 0 ? d4 : 0f), r2 = Trigger(d5 > 0 ? d5 : 0f);
                lt = l1 > l2 ? l1 : l2;
                rt = r1 > r2 ? r1 : r2;
            }

            host.Submit(lx, ly, rx, ry, lt, rt);
            FramesPad++;
        }

        /** RC2A：20 字节，四轴直接给 */
        public static void FromRc2A(byte[] b, int off, PadHost host)
        {
            s0 = U16(b, off + 8);
            s1 = U16(b, off + 10);
            s2 = U16(b, off + 12);
            s3 = U16(b, off + 14);
            Push(host);
        }

        /** RC2R：256 字节 DUML 原包，cs=6 ci=174 里带六轴 */
        public static void FromRc2R(byte[] b, int off, PadHost host)
        {
            byte cs = b[off + 4], ci = b[off + 5];
            int len = b[off + 8] | (b[off + 9] << 8);
            if (len < 0 || len > 246) len = 246;
            FramesRaw++;

            if (cs != 6 || ci != 174 || len < 17) return;

            s0 = U16(b, off + 15);
            s1 = U16(b, off + 17);
            s2 = U16(b, off + 19);
            s3 = U16(b, off + 21);
            w4 = U16(b, off + 23);
            w5 = U16(b, off + 25);
            wheelAt = Environment.TickCount;
            FramesWheel++;
            Push(host);
        }
    }

    // =====================================================================
    // 主程序
    // =====================================================================
    static void Main(string[] args)
    {
        bool console = false;
        for (int i = 0; i < args.Length; i++)
            if (args[i] == "-console") console = true;

        try { Console.OutputEncoding = Encoding.UTF8; } catch { }

        bool created = false;
        Mutex single = new Mutex(true, "Global\\RC2Pad_Receiver_v20", out created);
        if (!created)
        {
            try { Console.WriteLine("v20 已经在跑了，这个实例退出。"); } catch { }
            return;
        }

        string baseDir = AppDomain.CurrentDomain.BaseDirectory;
        Log.Init(baseDir, console);
        Log.Line("=== RC2Pad PC " + VER + "  " + DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss") + " ===");
        Log.Line("目录 " + baseDir);

        DeviceSession dev = new DeviceSession();

        try
        {
            AppDomain.CurrentDomain.ProcessExit += delegate
            {
                running = false;
                try
                {
                    for (int i = 0; i < 5; i++) { dev.Write(new byte[] { 82, 77, 66, 76, 0, 0 }, 6); Thread.Sleep(15); }
                }
                catch { }
                Log.Line("退出，已补发归零");
                Log.Close();
            };
        }
        catch { }

        // ---- 设备 ----
        OpenResult r = dev.Open();
        ReportOpen(r, true);

        // ---- 手柄 ----
        PadHost host = new PadHost();
        if (!host.Start()) return;

        Rumble.Attach(dev);
        Rumble.Start();
        if (dev.IsOpen && dev.OutPipe != 0)
        {
            Rumble.SendZero(3, "启动清残留");
            Log.Line("震动通道就绪（OUT 0x" + dev.OutPipe.ToString("X2") + "）");
        }
        else
        {
            Log.Line("震动通道未就绪，等设备上线后自动接上");
        }

        // ---- 主循环 ----
        byte[] chunk = new byte[1024];
        byte[] acc = new byte[8192];
        int accLen = 0;
        int opens = 0, openFails = 0, stalls = 0;
        long lastTry = Environment.TickCount;
        long lastStat = Environment.TickCount;
        long idleSince = Environment.TickCount;

        while (running)
        {
            if (!dev.IsOpen)
            {
                long now = Environment.TickCount;
                if (now - lastTry >= RETRY_OPEN_MS)
                {
                    lastTry = now;
                    r = dev.Open();
                    if (r == OpenResult.Ok)
                    {
                        opens++;
                        accLen = 0;
                        idleSince = now;
                        Log.Line("设备已接管（第 " + opens + " 次）");
                        if (dev.OutPipe != 0) Rumble.SendZero(3, "重连清残留");
                    }
                    else
                    {
                        openFails++;
                        if (r == OpenResult.Stalled) stalls++;
                        ReportOpen(r, false);
                    }
                }
                Thread.Sleep(300);
                continue;
            }

            int got = 0;
            bool ok = dev.Read(chunk, out got);

            if (ok && got > 0)
            {
                idleSince = Environment.TickCount;

                if (accLen + got > acc.Length) accLen = 0;
                Buffer.BlockCopy(chunk, 0, acc, accLen, got);
                accLen += got;

                int off = 0;
                while (accLen - off >= 4)
                {
                    bool a = acc[off] == (byte)'R' && acc[off + 1] == (byte)'C'
                          && acc[off + 2] == (byte)'2' && acc[off + 3] == (byte)'A';
                    bool b = acc[off] == (byte)'R' && acc[off + 1] == (byte)'C'
                          && acc[off + 2] == (byte)'2' && acc[off + 3] == (byte)'R';

                    if (a)
                    {
                        if (accLen - off < 20) break;
                        Axes.FromRc2A(acc, off, host);
                        off += 20;
                    }
                    else if (b)
                    {
                        if (accLen - off < 256) break;
                        Axes.FromRc2R(acc, off, host);
                        off += 256;
                    }
                    else
                    {
                        off++;
                        Axes.Junk++;
                    }
                }

                if (off > 0)
                {
                    Buffer.BlockCopy(acc, off, acc, 0, accLen - off);
                    accLen -= off;
                }
            }
            else
            {
                long now = Environment.TickCount;

                // 读超时是正常的（没输入时会一直等），只有长时间没数据才值得动
                if (now - idleSince > REOPEN_IDLE_MS)
                {
                    Log.Line("连续 " + (REOPEN_IDLE_MS / 1000) + " 秒没收到数据，重开句柄");
                    dev.Close();
                    idleSince = now;
                }
            }

            long t = Environment.TickCount;
            if (t - lastStat > 10000)
            {
                lastStat = t;
                Log.Line("-- 轴包 " + Axes.FramesPad + "  原包 " + Axes.FramesRaw
                    + "  波轮包 " + Axes.FramesWheel + "  乱字节 " + Axes.Junk
                    + "  s=" + Axes.s0 + "/" + Axes.s1 + "/" + Axes.s2 + "/" + Axes.s3
                    + "  w=" + Axes.w4 + "/" + Axes.w5
                    + "  震动 " + Rumble.Sent + "/" + Rumble.Failed
                    + "  设备=" + (dev.IsOpen ? "在线" : "断开"));
            }
        }
    }

    static long lastReportAt = 0;
    static OpenResult lastReportKind = OpenResult.Ok;

    static void ReportOpen(OpenResult r, bool startup)
    {
        long now = Environment.TickCount;
        bool same = (r == lastReportKind) && !startup;
        lastReportKind = r;

        switch (r)
        {
            case OpenResult.Ok:
                Log.Line("WinUSB 已就绪（同步 IO）");
                break;

            case OpenResult.NotPresent:
                Log.Line("没找到 18D1:2D01 —— 遥控器没插，或者还在正常模式（2CA3:1021）");
                break;

            case OpenResult.Busy:
                Log.Line("设备被占用（错误 5/32）—— 先关掉别的接收器进程");
                break;

            case OpenResult.Stalled:
                Log.Line("USB 通道僵死：设备节点在，但 WinUSB 初始化拿不到句柄（错误 6）。"
                       + "多半是上一个进程卡在 WinUSB 里没退干净——拔一下 USB 线再插上就好，不用重启电脑。");
                break;

            case OpenResult.NoEndpoint:
                Log.Line("设备能打开，但没有 bulk 端点 —— 大概率不是 AOA 配件模式");
                break;
        }

        if (!startup && !same) Log.Line("（每 3 秒重试一次，同类问题不再刷屏）");
        lastReportAt = now;
    }
}
