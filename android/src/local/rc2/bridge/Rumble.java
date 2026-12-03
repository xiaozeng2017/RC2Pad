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
 * 表达强弱只靠振幅包络，音高全程钉死在 225 Hz。
 *
 * v25 修的东西（都是“没人发指令它自己响”这一类）：
 *   1) arm()：接管 accessory 的瞬间置一个 300ms 的丢弃窗口。
 *      AOA 管道里可能还躺着上一轮没读完的 RMBL，重连后一读就播，
 *      表现就是“重启遥控器它自己嗡”。窗口内的指令一律丢掉。
 *   2) 起播先灌 100ms 静音，AudioTrack 里不会漏出上一轮的残留波形。
 *   3) stop() 之后把 armedAt 也清掉，避免下次启动被旧时间戳挡住。
 *   4) 看门狗从 600ms 收到 400ms：PC 那边一旦停发，这里更快闭嘴。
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

    /** 最后一次收到 RMBL 指令的时刻。超时没新指令就强制闭嘴。 */
    private static volatile long lastFeedAt = 0L;
    private static final int WATCHDOG_MS = 400;

    /** 接管瞬间的丢弃窗口：这个时刻之前（含）收到的指令一律忽略 */
    private static volatile long armedAt = 0L;

    /** 诊断：被丢弃的残留指令条数 */
    public static volatile long dropped = 0;

    public static void attach(Context c) {
        appCtx = c == null ? null : c.getApplicationContext();
    }

    /**
     * 刚拿到 USB accessory 时调用。settleMs 内收到的震动指令全部丢弃，
     * 目的就是把管道里上一轮的残留帧吃掉，而不是当成本次指令播出来。
     */
    public static void arm(int settleMs) {
        armedAt = SystemClock.uptimeMillis() + (settleMs < 0 ? 0 : settleMs);
        tgtLarge = 0;
        tgtSmall = 0;
        lastLarge = 0;
        lastSmall = 0;
        lastFeedAt = 0L;
        Log.i(TAG, "arm: " + settleMs + "ms 内丢弃残留震动指令");
    }

    /** 诊断用 */
    public static volatile long packets = 0;
    public static volatile int lastLarge = 0;
    public static volatile int lastSmall = 0;

    private Rumble() {}

    public static void set(int large, int small) {
        if (SystemClock.uptimeMillis() <= armedAt) {
            dropped++;
            return;   // 接管瞬间的残留，直接扔
        }
        int l = clamp(large), s = clamp(small);
        tgtLarge = l;
        tgtSmall = s;
        lastLarge = l;
        lastSmall = s;
        packets++;
        lastFeedAt = SystemClock.uptimeMillis();
        if (!running) start();
    }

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
        lastLarge = 0;
        lastSmall = 0;
        armedAt = 0L;
        lastFeedAt = 0L;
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
        short[] silence = new short[BLOCK];

        // 起播先灌 100ms 静音：把缓冲里可能残留的上一轮波形顶出去
        try {
            for (int i = 0; i < 20; i++) t.write(silence, 0, BLOCK);
        } catch (Throwable e) {
            Log.w(TAG, "预灌静音失败: " + e);
        }

        double ph = 0.0;
        double env = 0.0;

        final double dt = (double) BLOCK / SR;
        final double kAtt = 1.0 - Math.exp(-dt / 0.010);
        final double kRel = 1.0 - Math.exp(-dt / 0.070);
        final double inc = TWO_PI * 225.0 / SR;

        while (running) {
            int l = tgtLarge;
            int s = tgtSmall;
            double target = (l > s ? l : s) / 255.0;
            // 看门狗：没有新指令就当作“已经没人要震了”
            if (lastFeedAt == 0L || SystemClock.uptimeMillis() - lastFeedAt > WATCHDOG_MS) target = 0.0;

            env += (target > env ? kAtt : kRel) * (target - env);

            for (int i = 0; i < BLOCK; i++) {
                ph += inc;
                if (ph > TWO_PI) ph -= TWO_PI;
                double sig = Math.sin(ph) * env;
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
