using System;
using System.Runtime.InteropServices;
using System.Threading;

class RumbleProbe {
    [StructLayout(LayoutKind.Sequential)]
    struct XINPUT_VIBRATION { public ushort LeftMotorSpeed; public ushort RightMotorSpeed; }

    [StructLayout(LayoutKind.Sequential)]
    struct XINPUT_GAMEPAD {
        public ushort wButtons; public byte bLeftTrigger; public byte bRightTrigger;
        public short sThumbLX; public short sThumbLY; public short sThumbRX; public short sThumbRY;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct XINPUT_STATE { public uint dwPacketNumber; public XINPUT_GAMEPAD Gamepad; }

    [DllImport("xinput1_4.dll")]
    static extern int XInputSetState(int dwUserIndex, ref XINPUT_VIBRATION pVibration);
    [DllImport("xinput1_4.dll")]
    static extern int XInputGetState(int dwUserIndex, out XINPUT_STATE pState);

    static void Set(int l, int r, string tag) {
        ushort L = (ushort)(l * 65535 / 255);
        ushort R = (ushort)(r * 65535 / 255);
        for (int i = 0; i < 4; i++) {
            XINPUT_VIBRATION v = new XINPUT_VIBRATION();
            v.LeftMotorSpeed = L; v.RightMotorSpeed = R;
            int rc = XInputSetState(i, ref v);
            Console.WriteLine(tag + " slot" + i + " l=" + l + " r=" + r + " rc=" + rc);
        }
    }

    static void Main() {
        Console.OutputEncoding = System.Text.Encoding.UTF8;
        for (int i = 0; i < 4; i++) {
            XINPUT_STATE st; int rc = XInputGetState(i, out st);
            Console.WriteLine("slot" + i + " connected rc=" + rc + " pkt=" + st.dwPacketNumber);
        }
        // 先制造一次明显变化，确保 ViGEm 产生反馈事件
        Set(200, 200, "pulse");
        Thread.Sleep(400);
        Set(0, 0, "zero");
        Thread.Sleep(400);
        Set(0, 0, "zero2");
        Console.WriteLine("done");
    }
}
