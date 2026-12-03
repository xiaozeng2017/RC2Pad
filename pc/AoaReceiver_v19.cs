using System;
using System.Collections.Generic;
using System.IO;
using System.Text;
using System.Threading;
using System.Runtime.InteropServices;
using Nefarius.ViGEm.Client;
using Nefarius.ViGEm.Client.Targets;
using Nefarius.ViGEm.Client.Targets.Xbox360;

/**
 * RC2 AOA 接收器 v19
 *
 * v18 之后又查出来的问题，这一版全改掉：
 *   A) 异步 OVERLAPPED 的生命周期是错的：等待超时返回时 IO 还挂在内核里，
 *      那个 OVERLAPPED 结构体已经出了作用域，GC 一搬就写坏内存；
 *      而且没 CancelIoEx，下一轮又 ResetEvent 同一个事件，状态永远错乱。
 *      —— 这就是“进程卡死、taskkill 报句柄无效”的根源。
 *      改法：整条链路改成同步 IO（CreateFile 不再带 FILE_FLAG_OVERLAPPED），
 *      超时交给 WinUSB 的 PIPE_TRANSFER_TIMEOUT，由内核负责，不存在悬挂请求。
 *   B) GetOverlappedResult 传的是文件句柄，WinUSB 的 IO 该配 WinUsb_GetOverlappedResult，
 *      混用是错的。同步模式后这类 API 一个都不用了。
 *   C) LogLine 直接 Console.WriteLine：Windows 控制台开着快速编辑时，
 *      鼠标一选中文字，所有写入会阻塞，日志线程卡住 → 震动线程跟着卡。
 *      改法：默认只写文件，加 -console 参数才回显。
 *   D) 日志文件无限增长。改法：超过 2MB 自动轮转成 .old。
 *
 * 保留 v18 的：单实例互斥、震动下发全量日志、只认数值变化的保活、
 * 2.5 秒硬上限、归零连发 5 帧、启动与退出补零、20 秒无数据重开。
 */
class AoaReceiverV19 {

    static readonly string VER = "v19";
    static readonly string LOGPATH = @"C:\rc2pad\pad_v19.txt";
    static bool echoConsole = false;

    const int HOLD_MS = 2500;
    const int HOLD_RESEND_MS = 200;
    const int IO_TIMEOUT_MS = 500;

    static Guid GUID_MI00 = new Guid("3E3B17E1-CCB3-57B7-BE2B-FAEB24A23444");

    [DllImport("setupapi.dll", CharSet = CharSet.Auto, SetLastError = true)]
    static extern IntPtr SetupDiGetClassDevs(ref Guid ClassGuid, IntPtr Enumerator, IntPtr hwndParent, int Flags);
    [DllImport("setupapi.dll", CharSet = CharSet.Auto, SetLastError = true)]
    static extern bool SetupDiEnumDeviceInterfaces(IntPtr DeviceInfoSet, IntPtr DeviceInfoData, ref Guid InterfaceClassGuid, int MemberIndex, ref SP_DEVICE_INTERFACE_DATA DeviceInterfaceData);
    [DllImport("setupapi.dll", CharSet = CharSet.Auto, SetLastError = true)]
    static extern bool SetupDiGetDeviceInterfaceDetail(IntPtr DeviceInfoSet, ref SP_DEVICE_INTERFACE_DATA DeviceInterfaceData, IntPtr DeviceInterfaceDetailData, int DeviceInterfaceDetailDataSize, out int RequiredSize, IntPtr DeviceInfoData);
    [DllImport("setupapi.dll", SetLastError = true)]
    static extern bool SetupDiDestroyDeviceInfoList(IntPtr DeviceInfoSet);

    [StructLayout(LayoutKind.Sequential)]
    struct SP_DEVICE_INTERFACE_DATA {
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
    static extern bool WinUsb_SetPipePolicy(IntPtr InterfaceHandle, byte PipeID, uint PolicyType, uint ValueLength, ref uint Value);
    [DllImport("winusb.dll", SetLastError = true)]
    static extern bool WinUsb_WritePipe(IntPtr InterfaceHandle, byte PipeID, byte[] Buffer, int BufferLength, out int LengthTransferred, IntPtr Overlapped);
    [DllImport("winusb.dll", SetLastError = true)]
    static extern bool WinUsb_Free(IntPtr InterfaceHandle);

    [StructLayout(LayoutKind.Sequential)]
    struct USB_INTERFACE_DESCRIPTOR {
        public byte bLength, bDescriptorType, bInterfaceNumber, bAlternateSetting;
        public byte bNumEndpoints, bInterfaceClass, bInterfaceSubClass, bInterfaceProtocol, iInterface;
    }
    [StructLayout(LayoutKind.Sequential)]
    struct WINUSB_PIPE_INFORMATION {
        public int PipeType;
        public byte PipeId;
        public ushort MaximumPacketSize;
        public byte Interval;
    }

    const uint PIPE_TRANSFER_TIMEOUT = 3;

    static IntPtr hDev = IntPtr.Zero;
    static IntPtr hWinUsb = IntPtr.Zero;
    static byte pipeIn = 0x81;
    static byte pipeOut = 0;
    static readonly object devLock = new object();

    static volatile int rumbleLarge = 0;
    static volatile int rumbleSmall = 0;
    static volatile int rumbleSent = 0;
    static volatile int rumbleFails = 0;
    static volatile int rumbleLastEvent = 0;
    static Thread rumbleThread;
    static volatile bool running = true;

    static ViGEmClient client;
    static IXbox360Controller pad;

    static ushort s0 = 1024, s1 = 1024, s2 = 1024, s3 = 1024;
    static ushort w4 = 1024, w5 = 1024;
    static long lastWheelAt = 0;
    static short lastLX = short.MinValue, lastLY = 0, lastRX = 0, lastRY = 0;
    static byte lastLT = 0, lastRT = 0;

    static int axeFrames = 0, rawFrames = 0, wheelFrames = 0, badBytes = 0, reopens = 0;
    static int ioTimeouts = 0;
    static StreamWriter log = null;
    static readonly object logLock = new object();

    static void LogLine(string s) {
        if (echoConsole) { try { Console.WriteLine(s); } catch { } }
        try {
            lock (logLock) {
                if (log != null) { log.WriteLine(DateTime.Now.ToString("HH:mm:ss.fff") + " " + s); log.Flush(); }
            }
        } catch { }
    }

    static void InitLog() {
        try {
            if (File.Exists(LOGPATH)) {
                long len = 0;
                try { len = new FileInfo(LOGPATH).Length; } catch { }
                if (len > 2 * 1024 * 1024) {
                    try { if (File.Exists(LOGPATH + ".old")) File.Delete(LOGPATH + ".old"); } catch { }
                    try { File.Move(LOGPATH, LOGPATH + ".old"); } catch { }
                }
            }
            log = new StreamWriter(LOGPATH, true, Encoding.UTF8);
        } catch { }
    }

    static bool IsAoaPresent() {
        IntPtr hInfo = SetupDiGetClassDevs(ref GUID_MI00, IntPtr.Zero, IntPtr.Zero, 0x12);
        if (hInfo == (IntPtr)(-1)) return false;
        SP_DEVICE_INTERFACE_DATA did = new SP_DEVICE_INTERFACE_DATA();
        did.cbSize = Marshal.SizeOf(did);
        bool found = false;
        int idx = 0;
        while (SetupDiEnumDeviceInterfaces(hInfo, IntPtr.Zero, ref GUID_MI00, idx, ref did)) {
            int req = 0;
            SetupDiGetDeviceInterfaceDetail(hInfo, ref did, IntPtr.Zero, 0, out req, IntPtr.Zero);
            if (req > 0) {
                IntPtr buf = Marshal.AllocHGlobal(req);
                Marshal.WriteInt32(buf, IntPtr.Size == 8 ? 8 : 6);
                int got = 0;
                if (SetupDiGetDeviceInterfaceDetail(hInfo, ref did, buf, req, out got, IntPtr.Zero)) {
                    string path = Marshal.PtrToStringAuto(IntPtr.Add(buf, 4));
                    if (path != null && path.ToLower().Contains("vid_18d1")) found = true;
                }
                Marshal.FreeHGlobal(buf);
            }
            idx++;
            if (found) break;
        }
        SetupDiDestroyDeviceInfoList(hInfo);
        return found;
    }

    static void CloseDevice() {
        lock (devLock) {
            if (hWinUsb != IntPtr.Zero) { try { WinUsb_Free(hWinUsb); } catch { } hWinUsb = IntPtr.Zero; }
            if (hDev != IntPtr.Zero && hDev != (IntPtr)(-1)) { try { CloseHandle(hDev); } catch { } hDev = IntPtr.Zero; }
            pipeOut = 0;
        }
    }

    static bool OpenDevice() {
        CloseDevice();
        if (!IsAoaPresent()) {
            LogLine("!! 设备不在配件模式（18D1:2D01）");
            return false;
        }

        IntPtr hInfo = SetupDiGetClassDevs(ref GUID_MI00, IntPtr.Zero, IntPtr.Zero, 0x12);
        if (hInfo == (IntPtr)(-1)) { LogLine("SetupDiGetClassDevs 失败: " + Marshal.GetLastWin32Error()); return false; }

        SP_DEVICE_INTERFACE_DATA did = new SP_DEVICE_INTERFACE_DATA();
        did.cbSize = Marshal.SizeOf(did);

        string target = null;
        int idx = 0;
        while (SetupDiEnumDeviceInterfaces(hInfo, IntPtr.Zero, ref GUID_MI00, idx, ref did)) {
            int req = 0;
            SetupDiGetDeviceInterfaceDetail(hInfo, ref did, IntPtr.Zero, 0, out req, IntPtr.Zero);
            if (req > 0) {
                IntPtr buf = Marshal.AllocHGlobal(req);
                Marshal.WriteInt32(buf, IntPtr.Size == 8 ? 8 : 6);
                int got = 0;
                if (SetupDiGetDeviceInterfaceDetail(hInfo, ref did, buf, req, out got, IntPtr.Zero)) {
                    string path = Marshal.PtrToStringAuto(IntPtr.Add(buf, 4));
                    string low = path == null ? "" : path.ToLower();
                    if (low.Contains("vid_18d1") && low.Contains("pid_2d01")) target = path;
                }
                Marshal.FreeHGlobal(buf);
            }
            idx++;
        }
        SetupDiDestroyDeviceInfoList(hInfo);

        if (target == null) { LogLine("未发现 RC2 配件设备（18D1:2D01）。"); return false; }

        lock (devLock) {
            // 最后一个参数是 0，不是 FILE_FLAG_OVERLAPPED：
            // 同步句柄才不会有“请求还挂在内核里、结构体已经没了”的问题
            hDev = CreateFile(target, 0x80000000 | 0x40000000, 3, IntPtr.Zero, 3, 0, IntPtr.Zero);
            if (hDev == (IntPtr)(-1)) {
                int e = Marshal.GetLastWin32Error();
                hDev = IntPtr.Zero;
                LogLine("CreateFile 失败: " + e + "（错误 5/32 通常是别的进程还占着设备）");
                return false;
            }

            if (!WinUsb_Initialize(hDev, out hWinUsb)) {
                LogLine("WinUsb_Initialize 失败: " + Marshal.GetLastWin32Error());
                CloseDevice();
                return false;
            }

            USB_INTERFACE_DESCRIPTOR desc;
            byte foundIn = 0, foundOut = 0;
            if (WinUsb_QueryInterfaceSettings(hWinUsb, 0, out desc)) {
                for (byte i = 0; i < desc.bNumEndpoints; i++) {
                    WINUSB_PIPE_INFORMATION pi;
                    if (WinUsb_QueryPipe(hWinUsb, 0, i, out pi)) {
                        if (pi.PipeType == 2) {
                            if ((pi.PipeId & 0x80) != 0) foundIn = pi.PipeId;
                            else foundOut = pi.PipeId;
                        }
                    }
                }
            }
            if (foundIn == 0) { LogLine("没找到 bulk IN 端点"); CloseDevice(); return false; }
            pipeIn = foundIn;
            pipeOut = foundOut;

            uint tRead = (uint)IO_TIMEOUT_MS;
            WinUsb_SetPipePolicy(hWinUsb, pipeIn, PIPE_TRANSFER_TIMEOUT, 4, ref tRead);
            if (pipeOut != 0) {
                uint tWrite = 400;
                WinUsb_SetPipePolicy(hWinUsb, pipeOut, PIPE_TRANSFER_TIMEOUT, 4, ref tWrite);
            }
        }

        LogLine("WinUSB 已就绪（同步 IO），IN 端点 0x" + pipeIn.ToString("X2")
            + (pipeOut != 0 ? "，OUT 端点 0x" + pipeOut.ToString("X2") : "，无 OUT 端点（震动不可用）"));
        return true;
    }

    /** 同步读：超时由 WinUSB 的 PIPE_TRANSFER_TIMEOUT 兜，不产生悬挂请求 */
    static bool ReadPacket(byte[] buf, out int read) {
        read = 0;
        if (hWinUsb == IntPtr.Zero) return false;
        bool ok = WinUsb_ReadPipe(hWinUsb, pipeIn, buf, buf.Length, out read, IntPtr.Zero);
        if (!ok) {
            if (Marshal.GetLastWin32Error() == 121) ioTimeouts++;   // ERROR_SEM_TIMEOUT
            return false;
        }
        return true;
    }

    /** 同步写 */
    static bool WriteOut(byte[] b, int n) {
        if (hWinUsb == IntPtr.Zero || pipeOut == 0) return false;
        int sent = 0;
        return WinUsb_WritePipe(hWinUsb, pipeOut, b, n, out sent, IntPtr.Zero);
    }

    static readonly byte[] ZERO = new byte[6] { (byte)'R', (byte)'M', (byte)'B', (byte)'L', 0, 0 };

    static bool SendZeroBurst(int times, string why) {
        bool ok = false;
        for (int k = 0; k < times; k++) {
            if (WriteOut(ZERO, 6)) ok = true;
            if (times > 1) Thread.Sleep(15);
        }
        if (ok) rumbleSent++;
        else rumbleFails++;
        LogLine("归零 x" + times + "（" + why + "）→ " + (ok ? "成功" : "失败"));
        return ok;
    }

    static void StartRumbleSender() {
        rumbleThread = new Thread(new ThreadStart(delegate {
            byte[] pkt = new byte[6] { (byte)'R', (byte)'M', (byte)'B', (byte)'L', 0, 0 };
            int lastL = 0, lastS = 0;
            long lastAt = 0;
            int failRun = 0;
            long lastBeat = 0;

            while (running) {
                int l = rumbleLarge, s = rumbleSmall;
                long now = Environment.TickCount;

                if ((l | s) != 0 && (now - rumbleLastEvent) > HOLD_MS) {
                    rumbleLarge = 0; rumbleSmall = 0;
                    l = 0; s = 0;
                    LogLine("震动超时 " + HOLD_MS + "ms 无变化 → 强制归零");
                }

                bool changed = (l != lastL || s != lastS);
                bool hold = ((l | s) != 0) && (now - lastAt >= HOLD_RESEND_MS);

                if (changed || hold) {
                    pkt[4] = (byte)l; pkt[5] = (byte)s;
                    bool ok;
                    if ((l | s) == 0) {
                        ok = SendZeroBurst(5, changed ? "数值归零" : "兜底");
                    } else {
                        ok = WriteOut(pkt, 6);
                        if (ok) {
                            rumbleSent++;
                            LogLine("震动下发 L=" + l + " S=" + s + (changed ? "（变化）" : "（保活）"));
                        } else {
                            rumbleFails++;
                        }
                    }
                    if (ok) {
                        lastL = l; lastS = s; lastAt = now; failRun = 0;
                    } else {
                        failRun++;
                        if (failRun == 1 || failRun % 50 == 0) LogLine("震动写入失败，已连续 " + failRun + " 次");
                        if (failRun >= 50 && IsAoaPresent()) {
                            LogLine("震动通道连续失败 50 次，重开设备");
                            CloseDevice();
                            failRun = 0;
                        }
                    }
                } else if (now - lastBeat > 15000) {
                    lastBeat = now;
                    LogLine("状态：当前 L=" + l + " S=" + s + "，成功 " + rumbleSent + "，失败 " + rumbleFails);
                }

                Thread.Sleep(20);
            }
        }));
        rumbleThread.IsBackground = true;
        rumbleThread.Start();
    }

    static ushort U16(byte[] b, int off) {
        return (ushort)(b[off] | (b[off + 1] << 8));
    }

    static short MapStick(ushort raw) {
        float n = (raw - 1024f) / 660f;
        if (n > 1f) n = 1f;
        if (n < -1f) n = -1f;
        return (short)(n * 32767f);
    }

    const float WHEEL_DEAD = 30f;
    const float WHEEL_SPAN = 660f;
    static byte TriggerFromDeflect(float d) {
        float a = Math.Abs(d);
        if (a <= WHEEL_DEAD) return 0;
        float n = (a - WHEEL_DEAD) / (WHEEL_SPAN - WHEEL_DEAD);
        if (n > 1f) n = 1f;
        return (byte)(n * 255f);
    }

    static void PushPad() {
        short lx = MapStick(s3), ly = MapStick(s2), rx = MapStick(s0), ry = MapStick(s1);

        byte lt = 0, rt = 0;
        bool fresh = (Environment.TickCount - lastWheelAt) < 2000;
        if (fresh) {
            float d4 = w4 - 1024f, d5 = w5 - 1024f;
            byte lta = TriggerFromDeflect(d4 < 0 ? d4 : 0f);
            byte ltb = TriggerFromDeflect(d5 < 0 ? d5 : 0f);
            byte rta = TriggerFromDeflect(d4 > 0 ? d4 : 0f);
            byte rtb = TriggerFromDeflect(d5 > 0 ? d5 : 0f);
            lt = lta > ltb ? lta : ltb;
            rt = rta > rtb ? rta : rtb;
        }

        if (lx == lastLX && ly == lastLY && rx == lastRX && ry == lastRY && lt == lastLT && rt == lastRT) return;

        pad.SetAxisValue(Xbox360Axis.RightThumbX, rx);
        pad.SetAxisValue(Xbox360Axis.RightThumbY, ry);
        pad.SetAxisValue(Xbox360Axis.LeftThumbY, ly);
        pad.SetAxisValue(Xbox360Axis.LeftThumbX, lx);
        pad.SetSliderValue(Xbox360Slider.LeftTrigger, lt);
        pad.SetSliderValue(Xbox360Slider.RightTrigger, rt);
        pad.SubmitReport();

        lastLX = lx; lastLY = ly; lastRX = rx; lastRY = ry; lastLT = lt; lastRT = rt;
        axeFrames++;

        if (lt > 0 || rt > 0) {
            LogLine("PAD LT=" + lt + " RT=" + rt + "  (w4=" + w4 + " w5=" + w5 + ")");
        }
    }

    static void HandleAxes(byte[] b, int off) {
        s0 = U16(b, off + 8); s1 = U16(b, off + 10);
        s2 = U16(b, off + 12); s3 = U16(b, off + 14);
        PushPad();
    }

    static void HandleRaw(byte[] b, int off) {
        byte cs = b[off + 4], ci = b[off + 5];
        int len = b[off + 8] | (b[off + 9] << 8);
        if (len < 0 || len > 246) len = 246;
        rawFrames++;

        if (cs == 6 && ci == 174 && len >= 17) {
            ushort a0 = U16(b, off + 15), a1 = U16(b, off + 17);
            ushort a2 = U16(b, off + 19), a3 = U16(b, off + 21);
            ushort a4 = U16(b, off + 23), a5 = U16(b, off + 25);

            s0 = a0; s1 = a1; s2 = a2; s3 = a3;
            w4 = a4; w5 = a5;
            lastWheelAt = Environment.TickCount;
            wheelFrames++;
            PushPad();
        }
    }

    static void Main(string[] args) {
        try { Console.OutputEncoding = Encoding.UTF8; } catch { }
        for (int i = 0; i < args.Length; i++) {
            if (args[i] == "-console") echoConsole = true;
        }

        bool createdNew = false;
        Mutex single = new Mutex(true, "Global\\RC2Pad_AoaReceiver_v19", out createdNew);
        if (!createdNew) {
            Console.WriteLine("已经有一个 v19 接收器在跑，本实例退出。");
            return;
        }

        InitLog();
        LogLine("=== RC2 AOA 接收器 " + VER + " 启动 " + DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss") + " ===");

        try {
            AppDomain.CurrentDomain.ProcessExit += delegate {
                try {
                    LogLine("进程退出，补发归零帧");
                    for (int i = 0; i < 5; i++) { WriteOut(ZERO, 6); Thread.Sleep(15); }
                } catch { }
            };
        } catch { }

        if (!OpenDevice()) LogLine("设备暂时不可用，每 3 秒重试…");

        try {
            client = new ViGEmClient();
            pad = client.CreateXbox360Controller();
            pad.FeedbackReceived += delegate(object s2, Xbox360FeedbackReceivedEventArgs e) {
                int nl = e.LargeMotor, ns = e.SmallMotor;
                if (nl != rumbleLarge || ns != rumbleSmall) {
                    rumbleLastEvent = Environment.TickCount;
                    LogLine("收到游戏震动指令 L=" + nl + " S=" + ns);
                }
                rumbleLarge = nl;
                rumbleSmall = ns;
            };
            pad.Connect();
            LogLine("虚拟 Xbox 360 手柄已连接");

            if (pipeOut != 0) {
                for (int i = 0; i < 3; i++) { WriteOut(ZERO, 6); Thread.Sleep(15); }
                LogLine(WriteOut(ZERO, 6) ? "OUT 写入自检通过（震动通道可用）" : "OUT 写入自检失败（震动发不出去）");
            }
            StartRumbleSender();
            LogLine("震动转发已启动（RMBL 帧 → 遥控器扬声器）");
        } catch (Exception e) {
            LogLine("ViGEm 初始化失败: " + e.Message);
            return;
        }

        byte[] buf = new byte[1024];
        byte[] acc = new byte[16384];
        int accLen = 0;
        long lastStat = 0, lastRetry = 0;
        int idleMs = 0;

        while (running) {
            if (hWinUsb == IntPtr.Zero) {
                long t = Environment.TickCount;
                if (t - lastRetry > 3000) {
                    lastRetry = t;
                    if (OpenDevice()) {
                        reopens++;
                        accLen = 0;
                        idleMs = 0;
                        LogLine("已重新接管设备（第 " + reopens + " 次）");
                        if (pipeOut != 0) SendZeroBurst(3, "重连后清残留");
                    }
                }
                Thread.Sleep(500);
                continue;
            }

            int read = 0;
            if (ReadPacket(buf, out read) && read > 0) {
                idleMs = 0;
                if (accLen + read > acc.Length) accLen = 0;
                Buffer.BlockCopy(buf, 0, acc, accLen, read);
                accLen += read;

                int off = 0;
                while (accLen - off >= 4) {
                    if (acc[off] == (byte)'R' && acc[off + 1] == (byte)'C'
                        && acc[off + 2] == (byte)'2' && acc[off + 3] == (byte)'A') {
                        if (accLen - off < 20) break;
                        HandleAxes(acc, off);
                        off += 20;
                    } else if (acc[off] == (byte)'R' && acc[off + 1] == (byte)'C'
                        && acc[off + 2] == (byte)'2' && acc[off + 3] == (byte)'R') {
                        if (accLen - off < 256) break;
                        HandleRaw(acc, off);
                        off += 256;
                    } else {
                        off++;
                        badBytes++;
                    }
                }
                if (off > 0) {
                    Buffer.BlockCopy(acc, off, acc, 0, accLen - off);
                    accLen -= off;
                }
            } else {
                idleMs += IO_TIMEOUT_MS;
                if (idleMs >= 20000 && IsAoaPresent()) {
                    LogLine("连续 20 秒无数据，主动重开设备句柄");
                    CloseDevice();
                    idleMs = 0;
                } else if (!IsAoaPresent()) {
                    LogLine("设备已断开，等待重新插入/切模式…");
                    CloseDevice();
                    idleMs = 0;
                }
            }

            long now = Environment.TickCount;
            if (now - lastStat > 10000) {
                lastStat = now;
                LogLine("-- 摇杆 " + axeFrames + "  原包 " + rawFrames
                    + "  波轮包 " + wheelFrames + "  乱字节 " + badBytes
                    + "  LT=" + lastLT + " RT=" + lastRT + "  w4=" + w4 + " w5=" + w5
                    + "  震动 L=" + rumbleLarge + " S=" + rumbleSmall
                    + "  下发 " + rumbleSent + " 次  失败 " + rumbleFails + " 次"
                    + "  读超时 " + ioTimeouts
                    + "  设备=" + (hWinUsb != IntPtr.Zero ? "在线" : "断开"));
            }
        }
    }
}
