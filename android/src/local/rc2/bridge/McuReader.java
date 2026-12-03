package local.rc2.bridge;

import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;
import android.os.RemoteException;
import android.util.Log;

/**
 * 通过 DJI 私有 Binder 服务 "protocol" 读取 RC2 的摇杆与按键。
 * 协议完全按 RC2-Global-Gamepad v1.1-global 的 McuReader 复刻：
 *   subscribe : transact(2)  writeInterfaceToken, int 1, int 1, int[]{4,2,0,6,6,174}, binder
 *   poll      : transact(4)  writeInterfaceToken, int 1, int[20], binder
 *   stop      : transact(5)  writeInterfaceToken, binder
 * 轮询回包为 12 字节，按小端拆成 6 个 int（摇杆六通道）。
 */
public class McuReader {

    private static final String TAG = "RC2Bridge";
    private static final String IFACE = "com.dji.protocol.IProtocolManager";
    private static final String PACK_IFACE = "com.dji.protocol.IPackListener";

    public interface Listener {
        void onAxes(int[] v);
        void onButtons(byte[] raw);
        /** 任意推送包，用于诊断按钮到底走哪个 cmd_set/cmd_id */
        void onRaw(int cmdSet, int cmdId, int flags, byte[] payload);
        void onError(String msg);
        void onReady();
    }

    private final Listener listener;
    private final HandlerThread thread;
    private final Handler worker;
    private final IBinder pushesBinder;
    private final IBinder callbackBinder;

    private IBinder service;
    private volatile boolean running = true;
    private volatile boolean waiting = false;
    private volatile long sentAt = 0L;
    private volatile int errorCount = 0;

    public McuReader(Listener l) {
        this.listener = l;
        this.thread = new HandlerThread("rc2-bridge-reader");
        this.thread.start();
        this.worker = new Handler(thread.getLooper());
        this.pushesBinder = new PushListener();
        this.callbackBinder = new PollCallback();
        this.worker.post(new Runnable() {
            @Override public void run() { init(); }
        });
    }

    private void init() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            service = (IBinder) sm.getMethod("getService", String.class).invoke(null, "protocol");
            if (service == null) {
                listener.onError("protocol service unavailable");
                running = false;
                return;
            }
            subscribe();
            listener.onReady();
            poll();
        } catch (Throwable t) {
            listener.onError("MCU 接口不可用：" + t);
            running = false;
        }
    }

    private void subscribe() {
        // 先试「6 号命令集全量」，拿不到再退回只订 6/174
        if (subscribeWith(new int[]{4, 2, 0, 6, 6, -1})) {
            subDesc = "6/-1(全量)";
            Log.i(TAG, "subscribed cmd_set 6 all");
            return;
        }
        boolean ok = subscribeWith(new int[]{4, 2, 0, 6, 6, 174});
        subDesc = ok ? "6/174" : "失败";
        Log.i(TAG, "fallback subscribe 6/174 = " + ok);
    }

    /** 当前订阅参数，界面用 */
    public static volatile String subDesc = "-";

    private boolean subscribeWith(int[] args) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IFACE);
            data.writeInt(1);
            data.writeInt(1);
            for (int i = 0; i < args.length; i++) data.writeInt(args[i]);
            data.writeStrongBinder(pushesBinder);
            if (!service.transact(2, data, reply, 0)) return false;
            reply.readException();
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Subscribe", t);
            return false;
        } finally {
            try { reply.recycle(); } catch (Throwable ignore) {}
            try { data.recycle(); } catch (Throwable ignore) {}
        }
    }

    private void poll() {
        if (!running) return;
        // 上一次还没回包，等最多 700ms
        if (waiting && (SystemClock.uptimeMillis() - sentAt) < 700L) {
            worker.postDelayed(new Runnable() {
                @Override public void run() { poll(); }
            }, 40);
            return;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        boolean sent = false;
        try {
            data.writeInterfaceToken(IFACE);
            data.writeInt(1);
            int[] args = new int[]{0x55, 1, 0, 0, 4, 2, 0, 6, -1, 0, 2, 0, 0, 6, 4, 0, 0, 0, 0x12C, 0};
            for (int i = 0; i < args.length; i++) data.writeInt(args[i]);
            data.writeStrongBinder(callbackBinder);
            waiting = true;
            sentAt = SystemClock.uptimeMillis();
            if (!service.transact(4, data, reply, 0)) {
                waiting = false;
                throw new IllegalStateException("query transaction rejected");
            }
            reply.readException();
            sent = true;
        } catch (SecurityException se) {
            waiting = false;
            running = false;
            listener.onError("SEC:" + se);
            return;
        } catch (Throwable t) {
            waiting = false;
            errorCount++;
            // 前几次详细报，之后每 50 次报一次，避免刷屏
            if (errorCount <= 3 || errorCount % 50 == 0) {
                listener.onError("poll#" + errorCount + ": " + t);
            }
        } finally {
            try { reply.recycle(); } catch (Throwable ignore) {}
            try { data.recycle(); } catch (Throwable ignore) {}
        }
        if (running) {
            worker.postDelayed(new Runnable() {
                @Override public void run() { poll(); }
            }, 40);
        }
        if (!sent) { /* 失败也继续循环，靠 errorCount 限流 */ }
    }

    public void stop() {
        running = false;
        try { worker.removeCallbacksAndMessages(null); } catch (Throwable ignore) {}
        if (service != null) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(IFACE);
                data.writeStrongBinder(pushesBinder);
                service.transact(5, data, reply, 0);
                reply.readException();
            } catch (Throwable ignore) {
            } finally {
                try { reply.recycle(); } catch (Throwable ignore) {}
                try { data.recycle(); } catch (Throwable ignore) {}
            }
        }
        try { thread.quitSafely(); } catch (Throwable ignore) {}
    }

    public boolean isRunning() { return running; }

    /** 订阅推送：按钮事件（byte[]，字段含义与 GamepadBridgeMain.report 一致） */
    private final class PushListener extends Binder {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                if (reply != null) reply.writeString(PACK_IFACE);
                return true;
            }
            if (code != 1) return super.onTransact(code, data, reply, flags);
            try {
                data.enforceInterface(PACK_IFACE);
                data.readInt();
                int[] head = new int[15];
                for (int i = 0; i < 15; i++) head[i] = data.readInt();
                int n = data.readInt();
                byte[] payload = n > 0 ? data.createByteArray() : null;
                if (running && payload != null
                        && head[13] == 6 && head[5] == 2) {
                    listener.onButtons(payload);
                }
                if (running) {
                    listener.onRaw(head[13], head[14], head[5], payload);
                }
            } catch (Throwable t) {
                Log.e(TAG, "Push decode", t);
            }
            return true;
        }
    }

    /** 轮询回包：12 字节 → 6 个 16 位小端整数 */
    private final class PollCallback extends Binder {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == INTERFACE_TRANSACTION) {
                if (reply != null) reply.writeString(PACK_IFACE);
                return true;
            }
            if (code != 1 && code != 2) return super.onTransact(code, data, reply, flags);
            try {
                data.enforceInterface(PACK_IFACE);
                waiting = false;
                if (code == 1) {
                    data.readInt();
                    int[] head = new int[15];
                    for (int i = 0; i < 15; i++) head[i] = data.readInt();
                    int n = data.readInt();
                    byte[] payload = n > 0 ? data.createByteArray() : null;
                    if (payload != null && payload.length >= 12) {
                        int[] v = new int[6];
                        for (int i = 0; i < 6; i++) {
                            int lo = payload[i * 2] & 0xFF;
                            int hi = payload[i * 2 + 1] & 0xFF;
                            v[i] = (hi << 8) | lo;
                        }
                        listener.onAxes(v);
                    } else {
                        listener.onError("MCU 查询失败");
                    }
                }
            } catch (Throwable t) {
                try { listener.onError(t.toString()); } catch (Throwable ignore) {}
            }
            return true;
        }
    }
}
