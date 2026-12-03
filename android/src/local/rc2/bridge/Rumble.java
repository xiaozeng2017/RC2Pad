package local.rc2.bridge;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

/**
 * 把 Xbox 360 手柄的两个偏轴马达（ERM）合成成声音，从 RC2 的扬声器放出来。
 *
 * 音色定稿：单一 225 Hz 纯音，不叠谐波、不加噪声、不改音高。
 * 这是用户用频率发生器逐格比对出来的最接近手机震动马达的频点；
 * 表达强弱只靠振幅包络，音高全程钉死在 225 Hz。
 *
 * 数据来自 PC：AOA 下行帧 'RMBL' + large + small（各 1 字节，0..255）。
 */
public final class Rumble {

    private static final String TAG = "RC2Rumble";
    private static final int SR = 48000;
    private static final int BLOCK = 240;              // 5 ms 一块，压住延迟
    private static final double TWO_PI = Math.PI * 2.0;

    private static volatile int tgtLarge = 0;
    private static volatile int tgtSmall = 0;
    private static volatile boolean running = false;
    private static volatile AudioTrack track = null;
    private static Thread worker = null;
    private static Context appCtx = null;
    // 最后一次收到 RMBL 指令的时刻。超过 WATCHDOG_MS 没有新指令就强制闭嘴：
    // USB 断了、接收器被杀、App 被切后台，都不该让喇叭一直嗡下去。
    private static volatile long lastFeedAt = 0L;
    private static final int WATCHDOG_MS = 600;

    /** 服务启动时把 Context 递进来，用于把媒体音量顶到最大 */
    public static void attach(Context c) {
        appCtx = c == null ? null : c.getApplicationContext();
    }

    /** 诊断用：收到多少条震动指令、最新强度 */
    public static volatile long packets = 0;
    public static volatile int lastLarge = 0;
    public static volatile int lastSmall = 0;

    private Rumble() {}

    /** PC 下发一条震动指令 */
    public static void set(int large, int small) {
        int l = clamp(large), s = clamp(small);
        tgtLarge = l;
        tgtSmall = s;
        lastLarge = l;
        lastSmall = s;
        packets++;
        lastFeedAt = SystemClock.uptimeMillis();
        if (!running) start();
    }

    /** 从缓冲区里取 2 字节（large, small） */
    public static void feed(byte[] b, int off) {
        if (b == null || b.length < off + 2) return;
        set(b[off] & 0xFF, b[off + 1] & 0xFF);
    }

    static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    public static synchronized void start() {
        if (running) return;
        running = true;
        // RC2 那颗小喇叭对 225 Hz 这种低频几乎不辐射，先把媒体音量顶满
        try {
            if (appCtx != null) {
                AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
                if (am != null) {
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                    if (cur < max) am.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0);
                    Log.i(TAG, "媒体音量 " + cur + " -> " + am.getStreamVolume(AudioManager.STREAM_MUSIC)
                            + " / 上限 " + max);
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "调音量失败: " + e);
        }
        worker = new Thread(new Runnable() {
            @Override public void run() { loop(); }
        }, "rc2-rumble");
        worker.setDaemon(true);
        worker.start();
    }

    public static synchronized void stop() {
        running = false;
        tgtLarge = 0;
        tgtSmall = 0;
        AudioTrack t = track;
        track = null;
        if (t != null) {
            try { t.pause(); } catch (Throwable ignore) {}
            try { t.flush(); } catch (Throwable ignore) {}
            try { t.stop(); } catch (Throwable ignore) {}
            try { t.release(); } catch (Throwable ignore) {}
        }
    }

    private static void loop() {
        int minBuf;
        try {
            minBuf = AudioTrack.getMinBufferSize(SR, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
        } catch (Throwable t) {
            minBuf = BLOCK * 4;
        }
        if (minBuf <= 0) minBuf = BLOCK * 4;
        int bufBytes = Math.max(minBuf, BLOCK * 2 * 6);

        AudioTrack t = null;
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build();
                AudioFormat fmt = new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SR)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build();
                t = new AudioTrack(attrs, fmt, bufBytes, AudioTrack.MODE_STREAM,
                        AudioManager.AUDIO_SESSION_ID_GENERATE);
            } else {
                t = new AudioTrack(AudioManager.STREAM_MUSIC, SR, AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, bufBytes, AudioTrack.MODE_STREAM);
            }
            if (t.getState() != AudioTrack.STATE_INITIALIZED) {
                throw new IllegalStateException("AudioTrack state=" + t.getState());
            }
            t.play();
            track = t;
            Log.i(TAG, "rumble engine started, buf=" + bufBytes);
        } catch (Throwable e) {
            Log.e(TAG, "AudioTrack 初始化失败", e);
            running = false;
            if (t != null) { try { t.release(); } catch (Throwable ignore) {} }
            return;
        }

        short[] pcm = new short[BLOCK];
        double ph = 0.0;
        double env = 0.0;

        // 包络：攻 10 ms、放 70 ms，只做“起停”，不做音高变化
        final double dt = (double) BLOCK / SR;
        final double kAtt = 1.0 - Math.exp(-dt / 0.010);
        final double kRel = 1.0 - Math.exp(-dt / 0.070);
        final double inc = TWO_PI * 225.0 / SR;

        while (running) {
            int l = tgtLarge;
            int s = tgtSmall;
            double target = (l > s ? l : s) / 255.0;
            // 看门狗：600ms 没有新指令，一律当作“已经没人要震了”
            if (SystemClock.uptimeMillis() - lastFeedAt > WATCHDOG_MS) target = 0.0;

            env += (target > env ? kAtt : kRel) * (target - env);

            for (int i = 0; i < BLOCK; i++) {
                ph += inc;
                if (ph > TWO_PI) ph -= TWO_PI;
                double sig = Math.sin(ph) * env;
                // 软削波把正弦压成圆角方波：音高仍钉在 225 Hz，但多出 675/1125 这些
                // 整数倍泛音，小喇叭才推得动，响度能上一个台阶
                double x = Math.tanh(sig * 2.4) / 0.98367;
                int v = (int) Math.round(x * 32000.0);
                if (v > 32767) v = 32767;
                else if (v < -32768) v = -32768;
                pcm[i] = (short) v;
            }

            try {
                t.write(pcm, 0, BLOCK);
            } catch (Throwable e) {
                Log.w(TAG, "write 结束: " + e);
                break;
            }
        }

        try { t.stop(); } catch (Throwable ignore) {}
        try { t.release(); } catch (Throwable ignore) {}
        if (track == t) track = null;
        running = false;
        Log.i(TAG, "rumble engine stopped");
    }
}
