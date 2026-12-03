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
 * RC2 AOA 接收器 v12
 *   在 v11 基础上补上波轮：
 *   RC2R 里 cs=6 ci=174 的 payload 是 6 个 uint16 小端轴
 *     payload[5..6]   -> 右摇杆 X  (ch0)
 *     payload[7..8]   -> 右摇杆 Y  (ch1)
 *     payload[9..10]  -> 左摇杆 Y  (ch2)
 *     payload[11..12] -> 左摇杆 X  (ch3)
 *     payload[13..14] -> 波轮 A    (ch4)
 *     payload[15..16] -> 波轮 B    (ch5)
 *   中心 1024，半程 660。波轮往"小"的方向拨 -> LT，往"大"的方向拨 -> RT。
 *   两个波轮取并集，所以哪只是左哪只是右都不影响：往左推就是 LT，往右推就是 RT。
 */
class AoaReceiverV12 {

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
    [DllImport("kernel32.dll", SetLastError = true, CharSet = CharSet.Auto)]
    static extern IntPtr CreateEvent(IntPtr lpEventAttributes, bool bManualReset, bool bInitialState, string lpName);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool ResetEvent(IntPtr hEvent);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern uint WaitForSingleObject(IntPtr hHandle, uint dwMilliseconds);
    [DllImport("kernel32.dll", SetLastError = true)]
    static extern bool GetOverlappedResult(IntPtr hFile, ref OVERLAPPED lpOverlapped, out int lpNumberOfBytesTransferred, bool bWait);

    [StructLayout(LayoutKind.Sequential)]
    struct OVERLAPPED {
        public IntPtr Internal;
        public IntPtr InternalHigh;
        public int Offset;
        public int OffsetHigh;
        public IntPtr hEvent;
    }

    [DllImport("winusb.dll", SetLastError = true)]
    static extern bool WinUsb_Initialize(IntPtr DeviceHandle, out IntPtr InterfaceHandle);
    [DllImport("winusb.dll", SetLastError = true)]
    static extern bool WinUsb_QueryInterfaceSettings(IntPtr InterfaceHandle, byte AlternateInterfaceNumber, out USB_INTERFACE_DESCRIPTOR UsbAltInterfaceDescriptor);
    [DllImport("winusb.dll", SetLastError = true)]
    static extern bool WinUsb_QueryPipe(IntPtr InterfaceHandle, byte AlternateInterfaceNumber, byte PipeIndex, out WINUSB_PIPE_INFORMATION PipeInformation);
    [DllImport("winusb.dll", SetLastError = true)]
    static extern bool WinUsb_ReadPipe(IntPtr InterfaceHandle, byte PipeID, byte[] Buffer, int BufferLength, out int LengthTransferred, ref OVERLAPPED Overlapped);
    [DllImport("winusb.dll", SetLastError = true)]
    static extern bool WinUsb_SetPipePolicy(IntPtr InterfaceHandle, byte PipeID, uint PolicyType, uint ValueLength, ref uint Value);
    [DllImport("winusb.dll", SetLastError = true)]
    static extern bool WinUsb_WritePipe(IntPtr InterfaceHandle, byte PipeID, byte[] Buffer, int BufferLength, out int LengthTransferred, ref OVERLAPPED Overlapped);
    [DllImport("winusb.dll", SetLastError = true)]
    static extern bool WinUsb_GetOverlappedResult(IntPtr InterfaceHandle, ref OVERLAPPED lpOverlapped, out int lpNumberOfBytesTransferred, bool bWait);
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
    static IntPtr hEvent = IntPtr.Zero;
    static IntPtr hEventW = IntPtr.Zero;
    static byte pipeIn = 0x81;
    static byte pipeOut = 0;

    // 震动：游戏通过 XInput 下发，ViGEm 会上抛 FeedbackReceived
    static volatile int rumbleLarge = 0;
    static volatile int rumbleSmall = 0;
    static volatile int rumbleSent = 0;
    // 最后一次收到手柄反馈的时刻：3 秒没人理就当作游戏已经不要震了
    static volatile int rumbleLastEvent = 0;
    static Thread rumbleThread;
    static volatile bool running = true;

    static ViGEmClient client;
    static IXbox360Controller pad;

    // 摇杆（来自 RC2A）
    static ushort s0 = 1024, s1 = 1024, s2 = 1024, s3 = 1024;
    // 波轮原始值（来自 RC2R payload[13..16]）
    static ushort w4 = 1024, w5 = 1024;
    static long lastWheelAt = 0;
    // 上一次真正提交给手柄的值，用来避免重复 Submit
    static short lastLX = short.MinValue, lastLY = 0, lastRX = 0, lastRY = 0;
    static byte lastLT = 0, lastRT = 0;

    static int axeFrames = 0, rawFrames = 0, wheelFrames = 0, badBytes = 0, reopens = 0;
    static StreamWriter log = null;
    static object wl = new object();

    /** 关键信息同时打到控制台和日志，方便事后核对 */
    static void LogLine(string s) {
        Console.WriteLine(s);
        try {
            if (log != null) { log.WriteLine(DateTime.Now.ToString("HH:mm:ss") + " " + s); log.Flush(); }
        } catch { }
    }

    static string Hex(byte[] b, int off, int n) {
        StringBuilder sb = new StringBuilder(n * 2 + 6);
        for (int i = 0; i < n; i++) sb.Append(b[off + i].ToString("X2"));
        if (n < 48) sb.Append("..");
        return sb.ToString();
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
        if (hWinUsb != IntPtr.Zero) { try { WinUsb_Free(hWinUsb); } catch { } hWinUsb = IntPtr.Zero; }
        if (hDev != IntPtr.Zero && hDev != (IntPtr)(-1)) { try { CloseHandle(hDev); } catch { } hDev = IntPtr.Zero; }
        if (hEvent != IntPtr.Zero) { try { CloseHandle(hEvent); } catch { } hEvent = IntPtr.Zero; }
    }

    static bool OpenDevice() {
        CloseDevice();
        if (!IsAoaPresent()) {
            Console.WriteLine("!! 设备不在配件模式（18D1:2D01）");
            return false;
        }

        IntPtr hInfo = SetupDiGetClassDevs(ref GUID_MI00, IntPtr.Zero, IntPtr.Zero, 0x12);
        if (hInfo == (IntPtr)(-1)) { Console.WriteLine("SetupDiGetClassDevs 失败: " + Marshal.GetLastWin32Error()); return false; }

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

        if (target == null) { Console.WriteLine("未发现 RC2 配件设备（18D1:2D01）。"); return false; }

        hDev = CreateFile(target, 0x80000000 | 0x40000000, 3, IntPtr.Zero, 3, 0x40000000, IntPtr.Zero);
        if (hDev == (IntPtr)(-1)) { Console.WriteLine("CreateFile 失败: " + Marshal.GetLastWin32Error()); return false; }

        if (!WinUsb_Initialize(hDev, out hWinUsb)) {
            Console.WriteLine("WinUsb_Initialize 失败: " + Marshal.GetLastWin32Error());
            CloseDevice(); return false;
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
        if (foundIn == 0) { Console.WriteLine("没找到 bulk IN 端点"); CloseDevice(); return false; }
        pipeIn = foundIn;
        pipeOut = foundOut;

        uint timeout = 500;
        WinUsb_SetPipePolicy(hWinUsb, pipeIn, PIPE_TRANSFER_TIMEOUT, 4, ref timeout);
        hEvent = CreateEvent(IntPtr.Zero, true, false, null);
        if (hEvent == IntPtr.Zero) { Console.WriteLine("CreateEvent 失败"); CloseDevice(); return false; }
        hEventW = CreateEvent(IntPtr.Zero, true, false, null);
        LogLine("WinUSB 已就绪，IN 端点 0x" + pipeIn.ToString("X2")
            + (pipeOut != 0 ? "，OUT 端点 0x" + pipeOut.ToString("X2") : "，无 OUT 端点（震动不可用）"));
        return true;
    }

    static bool ReadPacket(byte[] buf, out int read) {
        read = 0;
        OVERLAPPED ov = new OVERLAPPED();
        ov.hEvent = hEvent;
        ResetEvent(hEvent);
        int n = 0;
        bool ok = WinUsb_ReadPipe(hWinUsb, pipeIn, buf, buf.Length, out n, ref ov);
        if (ok) { read = n; return true; }
        int err = Marshal.GetLastWin32Error();
        if (err != 997) return false;
        uint w = WaitForSingleObject(hEvent, 500);
        if (w != 0) return false;
        int got = 0;
        if (GetOverlappedResult(hDev, ref ov, out got, false)) { read = got; return true; }
        return false;
    }

    /** 往 AOA 的 bulk OUT 写一帧（PC → 遥控器） */
    static bool WriteOut(byte[] b, int n) {
        if (hWinUsb == IntPtr.Zero || pipeOut == 0 || hEventW == IntPtr.Zero) return false;
        OVERLAPPED ov = new OVERLAPPED();
        ov.hEvent = hEventW;
        ResetEvent(hEventW);
        int sent = 0;
        if (WinUsb_WritePipe(hWinUsb, pipeOut, b, n, out sent, ref ov)) return true;
        int err = Marshal.GetLastWin32Error();
        if (err != 997) return false;
        if (WaitForSingleObject(hEventW, 100) != 0) return false;
        int got = 0;
        return WinUsb_GetOverlappedResult(hWinUsb, ref ov, out got, false);
    }

    /** 50 Hz 轮询震动值，变了才发；非零时每 300ms 补一帧防丢 */
    static void StartRumbleSender() {
        rumbleThread = new Thread(new ThreadStart(delegate {
            byte[] pkt = new byte[6];
            pkt[0] = (byte)'R'; pkt[1] = (byte)'M'; pkt[2] = (byte)'B'; pkt[3] = (byte)'L';
            int lastL = -1, lastS = -1;
            long lastAt = 0;
            while (running) {
                if ((rumbleLarge | rumbleSmall) != 0 && (Environment.TickCount - rumbleLastEvent) > 3000) { rumbleLarge = 0; rumbleSmall = 0; }
                int l = rumbleLarge, s = rumbleSmall;
                long now = Environment.TickCount;
                bool changed = (l != lastL || s != lastS);
                bool keepAlive = (l | s) != 0 && (now - lastAt > 300);
                bool idleBeat = (l | s) == 0 && (now - lastAt > 2000);
                if (changed || keepAlive || idleBeat) {
                    pkt[4] = (byte)l; pkt[5] = (byte)s;
                    // 停震连发 5 帧：AOA 的 bulk 写是异步的，单帧有可能被吞掉，
                    // 一丢就永远停在最后那个强度上（刚才就是这毛病）
                    int times = ((l | s) == 0) ? 5 : 1;
                    bool ok = false;
                    for (int k = 0; k < times; k++) {
                        if (WriteOut(pkt, 6)) ok = true;
                        if (times > 1) System.Threading.Thread.Sleep(15);
                    }
                    if (ok) {
                        lastL = l; lastS = s; lastAt = now; rumbleSent++;
                    }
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

    // 波轮 -> 扳机。dead 死区，全程 660。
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

        // 两个波轮取并集：往小拨 = LT，往大拨 = RT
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

        if (lt > 0 || rt > 0) {
            string line = DateTime.Now.ToString("HH:mm:ss.fff") + " PAD LT=" + lt + " RT=" + rt
                + "  (w4=" + w4 + " w5=" + w5 + ")";
            Console.WriteLine(line);
            if (log != null) { log.WriteLine(line); log.Flush(); }
        }
        axeFrames++;
    }

    static void HandleAxes(byte[] b, int off) {
        s0 = U16(b, off + 8); s1 = U16(b, off + 10);
        s2 = U16(b, off + 12); s3 = U16(b, off + 14);
        // RC2A 的 ch4/ch5 是旧版残留，v12 不再采用，波轮一律走 RC2R
        PushPad();
    }

    static void HandleRaw(byte[] b, int off) {
        byte cs = b[off + 4], ci = b[off + 5], fl = b[off + 6];
        int len = b[off + 8] | (b[off + 9] << 8);
        if (len < 0 || len > 246) len = 246;
        rawFrames++;

        if (cs == 6 && ci == 174 && len >= 17) {
            ushort a0 = U16(b, off + 15), a1 = U16(b, off + 17);
            ushort a2 = U16(b, off + 19), a3 = U16(b, off + 21);
            ushort a4 = U16(b, off + 23), a5 = U16(b, off + 25);

            // 摇杆以 DUML 为准（比 RC2A 新、快）
            s0 = a0; s1 = a1; s2 = a2; s3 = a3;
            w4 = a4; w5 = a5;
            lastWheelAt = Environment.TickCount;
            wheelFrames++;
            PushPad();
        }
    }

    static void Main() {
        Console.OutputEncoding = Encoding.UTF8;
        Console.WriteLine("=== RC2 AOA 接收器 v14（六轴 + 波轮→LT/RT + 震动转发）===");

        try { log = new StreamWriter(@"C:\rc2pad\pad_v16.txt", false, Encoding.UTF8); } catch { }

        if (!OpenDevice()) {
            // 不退出，进循环等设备回来
            Console.WriteLine("设备暂时不可用，每 3 秒重试…");
        }

        try {
            client = new ViGEmClient();
            pad = client.CreateXbox360Controller();
            pad.FeedbackReceived += delegate(object s2, Xbox360FeedbackReceivedEventArgs e) {
                rumbleLarge = e.LargeMotor;
                rumbleLastEvent = Environment.TickCount;
                rumbleSmall = e.SmallMotor;
            };
            pad.Connect();
            Console.WriteLine("虚拟 Xbox 360 手柄已连接");
            // 先做自检再起发送线程：两者共用同一个 OVERLAPPED 事件，
            // 并发写会互相抢事件句柄，自检会假失败
            if (pipeOut != 0) {
                byte[] probe = new byte[6] { (byte)'R', (byte)'M', (byte)'B', (byte)'L', 0, 0 };
                LogLine(WriteOut(probe, 6) ? "OUT 写入自检通过（震动通道可用）" : "OUT 写入自检失败（震动发不出去）");
            }
            StartRumbleSender();
            LogLine("震动转发已启动（RMBL 帧 → 遥控器扬声器）");
        } catch (Exception e) {
            Console.WriteLine("ViGEm 初始化失败: " + e.Message);
            return;
        }

        byte[] buf = new byte[1024];
        byte[] acc = new byte[16384];
        int accLen = 0;
        long lastStat = 0, lastRetry = 0;
        short lx = 0;

        while (running) {
            if (hWinUsb == IntPtr.Zero) {
                long t = Environment.TickCount;
                if (t - lastRetry > 3000) {
                    lastRetry = t;
                    if (OpenDevice()) {
                        reopens++;
                        accLen = 0;
                        Console.WriteLine("已重新接管设备（第 " + reopens + " 次）");
                    }
                }
                System.Threading.Thread.Sleep(500);
                continue;
            }

            int read = 0;
            if (ReadPacket(buf, out read) && read > 0) {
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
                // 读失败：可能是设备掉了，清句柄走重连
                if (!IsAoaPresent()) {
                    Console.WriteLine("设备已断开，等待重新插入/切模式…");
                    CloseDevice();
                }
            }

            long now = Environment.TickCount;
            if (now - lastStat > 10000) {
                lastStat = now;
                string st = DateTime.Now.ToString("HH:mm:ss") + " -- 摇杆 " + axeFrames + "  原包 " + rawFrames
                    + "  波轮包 " + wheelFrames + "  乱字节 " + badBytes
                    + "  LT=" + lastLT + " RT=" + lastRT + "  w4=" + w4 + " w5=" + w5
                    + "  设备=" + (hWinUsb != IntPtr.Zero ? "在线" : "断开");
                Console.WriteLine(st);
                Console.Out.Flush();
                try { if (log != null) { log.WriteLine(st); log.Flush(); } } catch { }
            }
        }
    }
}


