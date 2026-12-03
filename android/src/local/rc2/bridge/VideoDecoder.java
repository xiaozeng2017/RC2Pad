package local.rc2.bridge;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;

/**
 * H.264 Annex-B 硬件解码，直接渲染到 Surface。
 *
 * 参考 RustDesk 那套思路做了三件事：
 *  1. 参数集（SPS/PPS）只存 RBSP，去掉 Annex-B 起始码，喂 csd-0/csd-1；
 *  2. 解码器只在「Surface 就绪 + 参数集齐全」时才 configure，缺一样就等；
 *  3. 只从 IDR 关键帧起步，中途出错自动释放重建，等下一个关键帧自愈。
 */
public class VideoDecoder {

    private static final String TAG = "RC2Video";

    private MediaCodec codec;
    private Surface surface;
    private boolean started;

    private byte[] sps;      // 纯 RBSP
    private byte[] pps;

    private int width = 1280;
    private int height = 720;

    public volatile long decoded = 0;
    public volatile long pushed = 0;
    public volatile long dropped = 0;
    public volatile long idrSeen = 0;
    public volatile String state = "空闲";
    public volatile String error = null;

    public synchronized void setSurface(Surface s) {
        surface = s;
        if (s == null) {
            stop();
            state = "画面未就绪";
        } else {
            state = "画面就绪，等关键帧";
            tryStart();
        }
    }

    public synchronized void reset() {
        stop();
        sps = null;
        pps = null;
        error = null;
        state = "空闲";
        decoded = 0;
        pushed = 0;
        dropped = 0;
        idrSeen = 0;
    }

    public synchronized boolean isStarted() {
        return started;
    }

    public synchronized boolean hasSurface() {
        return surface != null && surface.isValid();
    }

    public synchronized boolean hasSps() { return sps != null; }

    public synchronized boolean hasPps() { return pps != null; }

    /** 返回起始码长度，非 Annex-B 起始返回 -1 */
    private static int scLen(byte[] b, int len) {
        if (len >= 4 && b[0] == 0 && b[1] == 0 && b[2] == 0 && b[3] == 1) return 4;
        if (len >= 3 && b[0] == 0 && b[1] == 0 && b[2] == 1) return 3;
        return -1;
    }

    private static int nalType(byte[] b, int len) {
        int i = scLen(b, len);
        if (i < 0 || i >= len) return -1;
        return b[i] & 0x1F;
    }

    /** 去掉起始码，只留 RBSP */
    private static byte[] rbsp(byte[] b, int len) {
        int i = scLen(b, len);
        if (i < 0 || i >= len) return null;
        byte[] out = new byte[len - i];
        System.arraycopy(b, i, out, 0, out.length);
        return out;
    }

    /** 收到一个 NAL（含起始码） */
    public synchronized void push(byte[] b, int len) {
        if (b == null || len < 4) return;
        int type = nalType(b, len);
        if (type < 0) return;

        try {
            if (type == 7) {                 // SPS
                byte[] r = rbsp(b, len);
                if (r != null) sps = r;
                if (state.startsWith("空闲")) state = "收到 SPS";
                tryStart();
                return;
            }
            if (type == 8) {                 // PPS
                pps = rbsp(b, len);
                tryStart();
                return;
            }

            boolean idr = (type == 5);
            if (idr) idrSeen++;

            if (codec == null) {
                if (idr) tryStart();         // 关键帧来了就试着把解码器拉起来
                if (codec == null) { dropped++; return; }
            }

            int idx = codec.dequeueInputBuffer(10000);
            if (idx < 0) { dropped++; return; }
            ByteBuffer ib = codec.getInputBuffer(idx);
            if (ib == null) { dropped++; return; }
            ib.clear();
            ib.put(b, 0, len);
            codec.queueInputBuffer(idx, 0, len, pushed * 33333L, 0);
            pushed++;

            drain();
            if (decoded > 0) state = "画面输出中";
        } catch (Throwable t) {
            error = t.toString();
            Log.e(TAG, "push failed", t);
            recover();
        }
    }

    private void drain() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int out = codec.dequeueOutputBuffer(info, 0);
            if (out >= 0) {
                codec.releaseOutputBuffer(out, true);
                decoded++;
            } else if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                break;
            } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // 继续取
            } else {
                break;
            }
        }
    }

    private void tryStart() {
        if (started || codec != null) return;
        if (!hasSurface()) { state = "等画面就绪"; return; }
        if (sps == null || pps == null) { state = "等 SPS/PPS"; return; }
        try {
            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", width, height);
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
            fmt.setByteBuffer("csd-1", ByteBuffer.wrap(pps));

            codec = MediaCodec.createDecoderByType("video/avc");
            codec.configure(fmt, surface, null, 0);
            codec.start();
            started = true;
            error = null;
            state = "解码器已启动";
            Log.i(TAG, "decoder started " + width + "x" + height
                    + " sps=" + sps.length + " pps=" + pps.length);
        } catch (Throwable t) {
            error = t.toString();
            state = "启动失败: " + t;
            Log.e(TAG, "start failed", t);
            try { if (codec != null) codec.release(); } catch (Throwable ignore) {}
            codec = null;
            started = false;
        }
    }

    /** 链路出问题：释放解码器，参数集留着，等下一个关键帧重建 */
    private synchronized void recover() {
        try {
            if (codec != null) {
                codec.stop();
                codec.release();
            }
        } catch (Throwable ignore) {}
        codec = null;
        started = false;
        state = "解码异常，等关键帧重试";
    }

    public synchronized void stop() {
        started = false;
        try {
            if (codec != null) {
                codec.stop();
                codec.release();
            }
        } catch (Throwable ignore) {}
        codec = null;
    }
}
