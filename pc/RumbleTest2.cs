using System;
using System.Runtime.InteropServices;
using System.Threading;

class RumbleTest2 {
    [StructLayout(LayoutKind.Sequential)]
    struct XINPUT_VIBRATION { public ushort LeftMotorSpeed; public ushort RightMotorSpeed; }

    [DllImport("xinput1_4.dll")]
    static extern int XInputSetState(int dwUserIndex, ref XINPUT_VIBRATION pVibration);

    static int lv = 82, rv = 77, ms = 1600;

    static void Apply(int l, int r) {
        ushort L = (ushort)(l * 65535 / 255);
        ushort R = (ushort)(r * 65535 / 255);
        for (int i = 0; i < 4; i++) {
            XINPUT_VIBRATION v = new XINPUT_VIBRATION();
            v.LeftMotorSpeed = L; v.RightMotorSpeed = R;
            XInputSetState(i, ref v);
        }
    }

    static void Main(string[] args) {
        Console.OutputEncoding = System.Text.Encoding.UTF8;
        if (args.Length >= 1) int.TryParse(args[0], out lv);
        if (args.Length >= 2) int.TryParse(args[1], out rv);
        if (args.Length >= 3) int.TryParse(args[2], out ms);
        Apply(0, 0);
        Thread.Sleep(300);
        Console.WriteLine("大马达 " + lv + " / 小马达 " + rv + "，持续 " + ms + " ms");
        Apply(lv, rv);
        Thread.Sleep(ms);
        for (int k = 0; k < 6; k++) { Apply(0, 0); Thread.Sleep(60); }
        Console.WriteLine("已停");
    }
}
