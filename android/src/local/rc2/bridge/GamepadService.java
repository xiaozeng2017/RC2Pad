package local.rc2.bridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbAccessory;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.view.KeyEvent;

import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 前台服务：Binder 读 RC2 摇杆 → AOA(Android Open Accessory) bulk 输出给电脑。
 *
 * AOA 由 PC 端发起（ACCESSORY_START），RC2 重新枚举为 18D1:2D01，
 * 本 App 监听 USB_ACCESSORY_ATTACHED 广播后打开 accessory 的 fd，
 * 把摇杆帧写进 bulk IN 端点。
 *
 * 帧格式（20 字节，小端）：
 *   0..3   magic "RC2A"
 *   4..7   seq (uint32)
 *   8..19  axes[6] (uint16 x6: lx ly rx ry lt rt)
 */
public class GamepadService extends Service {

    private static final String TAG = "RC2Bridge";
    private static final String CHANNEL = "rc2bridge";
    private static final int NOTIFY_ID = 4201;
    private static final String ACTION_USB_PERMISSION = "local.rc2.bridge.USB_PERMISSION";
    public static final int FRAME_LEN = 20;
    public static final String ACTION_START = "local.rc2.bridge.START";
    public static final String ACTION_STOP = "local.rc2.bridge.STOP";

    private static volatile boolean running = false;
    private static volatile String statusText = "未启动";
    public static volatile int[] lastAxes = new int[6];
    public static volatile int frames = 0;
    public static volatile long lastBeat = 0L;

    /** 诊断：任意推送包计数与最近一条描述 */
    public static volatile int rawPackets = 0;
    public static volatile String lastRawDesc = "-";
    /** 诊断：6/174 按钮包计数与最近一条内容 */
    public static volatile int btnPackets = 0;
    public static volatile String lastBtnHex = "-";
    /** 诊断：6/174 最近一次 payload 原样副本 */
    public static volatile byte[] btnRaw = null;
    public static volatile long lastBtnAt = 0L;

    /** 诊断：系统输入层（KeyEvent / MotionEvent） */
    public static volatile int keyPackets = 0;
    public static volatile String lastKeyDesc = "-";
    public static volatile int axisPackets = 0;
    public static volatile String lastAxisDesc = "-";
    public static volatile String inputDevices = "-";

    /** 按钮位图（Xbox 序）与两个波轮量，0..65535 */
    public static volatile int btnBits = 0;
    public static volatile int ltRaw = 0;
    public static volatile int rtRaw = 0;
    /** 最近一次按键原始码，用于界面回显与后续重映射 */
    public static volatile int lastKeyCode = -1;

    /** 所有写 USB 的地方共用这把锁，避免 RC2A / RC2R 帧交错 */
    static final Object WRITE_LOCK = new Object();
    /** 透明管道：所有 DUML 包原样转发的输出流与计数 */
    static volatile FileOutputStream dumpOut = null;
    public static volatile int rawSent = 0;
    public static volatile int rawKeys = 0;
    private static volatile long rawSecStamp = 0L;
    private static volatile int rawSecCount = 0;
    static final java.util.HashSet<Integer> rawKeySet = new java.util.HashSet<Integer>();

    /** 视频解码器（由 MainActivity 绑定 Surface 后启动） */
    public static final VideoDecoder video = new VideoDecoder();

    private McuReader reader;
    private UsbManager usbManager;
    private ParcelFileDescriptor accFd;
    private FileOutputStream accOut;
    private FileInputStream accIn;
    private Thread readThread;
    private Thread watchThread;

    private final AtomicInteger seq = new AtomicInteger();
    private volatile int frameCount = 0;
    private volatile long lastAxesAt = 0;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context ctx, Intent intent) {
            String action = intent.getAction();
            if (UsbManager.ACTION_USB_ACCESSORY_ATTACHED.equals(action)) {
                UsbAccessory acc = intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY);
                Log.i(TAG, "accessory attached: " + (acc == null ? "null" : acc.getModel()));
                openAccessory(acc);
            } else if (UsbManager.ACTION_USB_ACCESSORY_DETACHED.equals(action)) {
                Log.i(TAG, "accessory detached");
                closeAccessory();
            } else if (ACTION_USB_PERMISSION.equals(action)) {
                UsbAccessory acc = intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY);
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                Log.i(TAG, "permission result granted=" + granted);
                if (granted && acc != null) {
                    openAccessory(acc);
                } else {
                    statusText = "USB 授权被拒绝";
                }
            }
        }
    };

    public static boolean isRunning() { return running; }
    public static String getStatusText() { return statusText; }

    private static String hex(byte[] b) {
        if (b == null) return "-";
        StringBuilder sb = new StringBuilder();
        int n = Math.min(b.length, 16);
        for (int i = 0; i < n; i++) sb.append(String.format("%02X", b[i] & 0xFF));
        if (b.length > 16) sb.append("..（").append(b.length).append("字节）");
        return sb.toString();
    }

    /** 完整十六进制，最多 limit 字节，尾部标注总长 */
    private static final char[] HEXC = "0123456789ABCDEF".toCharArray();
    private static String hexN(byte[] b, int limit) {
        if (b == null) return "-";
        int n = Math.min(b.length, limit);
        StringBuilder sb = new StringBuilder(n * 2 + 8);
        for (int i = 0; i < n; i++) {
            int v = b[i] & 0xFF;
            sb.append(HEXC[v >> 4]).append(HEXC[v & 0x0F]);
        }
        if (b.length > limit) sb.append('~').append(b.length);
        return sb.toString();
    }

    /**
     * 透明管道：把 RC2 推上来的每一个 DUML 包原样转给电脑端。
     * RC2R 帧定长 256：magic(4) + cs(1) + ci(1) + flags(1) + 保留(1)
     *                  + len(uint16 LE) + payload(最多 246)
     * 每秒最多发 120 帧，超了直接丢，保证摇杆帧不被拖累。
     */
    static void feedRaw(int cs, int ci, int flags, byte[] p) {
        FileOutputStream o = dumpOut;
        if (o == null) return;
        long now = System.currentTimeMillis();
        if (now - rawSecStamp > 1000L) {
            rawSecStamp = now;
            rawSecCount = 0;
        }
        if (rawSecCount >= 120) return;
        rawSecCount++;
        int n = p == null ? 0 : p.length;
        if (n > 246) n = 246;
        byte[] f = new byte[256];
        f[0] = 'R'; f[1] = 'C'; f[2] = '2'; f[3] = 'R';
        f[4] = (byte) (cs & 0xFF);
        f[5] = (byte) (ci & 0xFF);
        f[6] = (byte) (flags & 0xFF);
        f[7] = 0;
        f[8] = (byte) (n & 0xFF);
        f[9] = (byte) ((n >> 8) & 0xFF);
        if (n > 0) System.arraycopy(p, 0, f, 10, n);
        rawSent++;
        rawKeySet.add(Integer.valueOf(((cs & 0xFF) << 16) | ((ci & 0xFF) << 8) | (flags & 0x03)));
        rawKeys = rawKeySet.size();
        synchronized (WRITE_LOCK) {
            try { o.write(f); } catch (Throwable ignore) {}
        }
    }

    /** 界面层按键：映射到 Xbox 位图 */
    public static void onUiKey(int keyCode, boolean down) {
        lastKeyCode = keyCode;
        int bit = keyBit(keyCode);
        if (bit < 0) return;
        if (down) btnBits |= (1 << bit);
        else btnBits &= ~(1 << bit);
    }

    private static int keyBit(int kc) {
        switch (kc) {
            case KeyEvent.KEYCODE_BUTTON_A: return 0;
            case KeyEvent.KEYCODE_BUTTON_B: return 1;
            case KeyEvent.KEYCODE_BUTTON_X: return 2;
            case KeyEvent.KEYCODE_BUTTON_Y: return 3;
            case KeyEvent.KEYCODE_BUTTON_L1: return 4;
            case KeyEvent.KEYCODE_BUTTON_R1: return 5;
            case KeyEvent.KEYCODE_BACK: return 6;
            case KeyEvent.KEYCODE_MENU: return 7;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: return 8;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: return 9;
            case KeyEvent.KEYCODE_DPAD_UP: return 10;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 11;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 12;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 13;
            case KeyEvent.KEYCODE_CAMERA:
            case KeyEvent.KEYCODE_BUTTON_R2: return 5;
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_BUTTON_L2: return 4;
            case KeyEvent.KEYCODE_VOLUME_DOWN: return 4;
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_BUTTON_START: return 0;
            default: return -1;
        }
    }

    /** 界面层轴：波轮写进 LT/RT 两个槽 */
    public static void onUiAxis(int axis, int value, int min, int max) {
        float span = (max - min) <= 0 ? 1f : (max - min);
        float v = (value - min) / span;          // 0..1
        float c = (v - 0.5f) * 2f;               // -1..1，中位为 0
        if (axis == 11 || axis == 17 || axis == 23) {
            ltRaw = (int) (Math.max(0f, c) * 65535f);
        } else if (axis == 14 || axis == 18 || axis == 22) {
            rtRaw = (int) (Math.max(0f, c) * 65535f);
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        Rumble.attach(this);
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        IntentFilter f = new IntentFilter();
        f.addAction(UsbManager.ACTION_USB_ACCESSORY_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED);
        f.addAction(ACTION_USB_PERMISSION);
        registerReceiver(receiver, f);
        Log.i(TAG, "service created, receiver registered");
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (running) return START_STICKY;
        startForeground(NOTIFY_ID, buildNotification());
        running = true;
        statusText = "已启动，等待电脑连接…";

        // 先看看是不是已经处于 accessory 模式（服务后启动的情况）
        UsbAccessory existing = findAttachedAccessory();
        if (existing != null) {
            Log.i(TAG, "already in accessory mode: " + existing.getModel());
            openAccessory(existing);
        }

        // 没抓到就开个看门狗，每 1.5 秒再看一次（广播在部分固件上不派发）
        if (accOut == null) {
            watchThread = new Thread(new Runnable() {
                @Override public void run() {
                    int tick = 0;
                    while (running && accOut == null) {
                        try {
                            Thread.sleep(1500);
                        } catch (InterruptedException ie) {
                            return;
                        }
                        tick++;
                        UsbAccessory acc = findAttachedAccessory();
                        if (acc != null) {
                            Log.i(TAG, "watchdog found accessory: " + acc.getModel());
                            openAccessory(acc);
                            if (accOut != null) return;
                        } else if (tick == 2) {
                            // 第二次探测仍空，把状态暴露到界面方便诊断
                            statusText = statusText + " · 未枚举到配件";
                        }
                    }
                }
            }, "rc2-acc-watch");
            watchThread.setDaemon(true);
            watchThread.start();
        }

        reader = new McuReader(new McuReader.Listener() {
            @Override public void onAxes(int[] v) {
                lastAxesAt = System.currentTimeMillis();
                sendAxes(v);
            }
            @Override public void onButtons(byte[] raw) {
                btnPackets++;
                lastBtnHex = hex(raw);
                btnRaw = (raw == null) ? null : raw.clone();
                lastBtnAt = System.currentTimeMillis();
                Log.i(TAG, "btn pkt#" + btnPackets + " " + lastBtnHex);
            }
            @Override public void onRaw(int cs, int ci, int flags, byte[] payload) {
                rawPackets++;
                lastRawDesc = cs + "/" + ci + " f" + flags + " "
                        + (payload == null ? "-" : hex(payload));
                feedRaw(cs, ci, flags, payload);
            }
            @Override public void onError(String msg) {
                Log.w(TAG, "mcu: " + msg);
                statusText = "MCU: " + msg;
            }
            @Override public void onReady() {
                Log.i(TAG, "mcu ready");
                statusText = "摇杆通道就绪";
            }
        });
        return START_STICKY;
    }

    private UsbAccessory findAttachedAccessory() {
        try {
            UsbAccessory[] list = usbManager.getAccessoryList();
            if (list != null && list.length > 0) return list[0];
        } catch (Throwable t) {
            Log.w(TAG, "getAccessoryList: " + t);
        }
        return null;
    }

    private void requestAccessoryPermission(UsbAccessory acc) {
        try {
            Intent perm = new Intent(ACTION_USB_PERMISSION);
            perm.setPackage(getPackageName());
            int flags = Build.VERSION.SDK_INT >= 23
                    ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                    : PendingIntent.FLAG_UPDATE_CURRENT;
            PendingIntent pi = PendingIntent.getBroadcast(this, 0, perm, flags);
            statusText = "等待 USB 授权，请点“允许”";
            Log.i(TAG, "requesting accessory permission");
            usbManager.requestPermission(acc, pi);
        } catch (Throwable t) {
            Log.e(TAG, "requestPermission", t);
            statusText = "申请 USB 授权失败: " + t;
        }
    }

    private void openAccessory(UsbAccessory acc) {
        if (acc == null) return;
        if (!usbManager.hasPermission(acc)) {
            requestAccessoryPermission(acc);
            return;
        }
        closeAccessory();
        try {
            accFd = usbManager.openAccessory(acc);
            if (accFd == null) {
                Log.w(TAG, "openAccessory returned null");
                statusText = "accessory 打开失败";
                return;
            }
            FileDescriptor fd = accFd.getFileDescriptor();
            accOut = new FileOutputStream(fd);
            accIn = new FileInputStream(fd);
            dumpOut = accOut;
            statusText = "USB 已连接，正在转发摇杆";

            // 读线程：解析 PC 发来的 VID0 视频帧，交给解码器
            readThread = new Thread(new Runnable() {
                @Override public void run() {
                    readLoop();
                }
            }, "rc2-acc-read");
            readThread.setDaemon(true);
            readThread.start();
            Log.i(TAG, "accessory opened, fd=" + fd);
        } catch (Throwable t) {
            Log.e(TAG, "openAccessory", t);
            statusText = "accessory 异常: " + t;
        }
    }

    private final byte[] lenBuf = new byte[4];
    private byte[] vidBuf = new byte[256 * 1024];

    private static boolean readFully(FileInputStream in, byte[] b, int off, int len) throws IOException {
        while (len > 0) {
            int n = in.read(b, off, len);
            if (n < 0) return false;
            off += n;
            len -= n;
        }
        return true;
    }

    private static boolean isVid(byte[] w) {
        return w[0] == 'V' && w[1] == 'I' && w[2] == 'D' && w[3] == '0';
    }

    /** PC 下发的震动指令：'RMBL' + large(1) + small(1)，对应 Xbox 360 两个马达 */
    private static boolean isRmb(byte[] w) {
        return w[0] == 'R' && w[1] == 'M' && w[2] == 'B' && w[3] == 'L';
    }

    private final byte[] rmBuf = new byte[2];

    /** 流式解析：'VID0' + uint32 长度 + NAL，或 'RMBL' + 2 字节马达强度 */
    private void readLoop() {
        FileInputStream in = accIn;
        if (in == null) return;
        byte[] win = new byte[4];
        long resync = 0, frames = 0, rumbleFrames = 0;
        try {
            if (!readFully(in, win, 0, 4)) return;
            while (running) {
                if (isVid(win)) {
                    if (!readFully(in, lenBuf, 0, 4)) return;
                    int len = (lenBuf[0] & 0xFF) | ((lenBuf[1] & 0xFF) << 8)
                            | ((lenBuf[2] & 0xFF) << 16) | ((lenBuf[3] & 0xFF) << 24);
                    if (len <= 0 || len > 4 * 1024 * 1024) {
                        Log.w(TAG, "非法长度 " + len + "，重新对齐");
                        if (!readFully(in, win, 0, 4)) return;
                        continue;
                    }
                    if (vidBuf.length < len) vidBuf = new byte[len];
                    if (!readFully(in, vidBuf, 0, len)) return;
                    video.push(vidBuf, len);
                    frames++;
                    if (frames % 60 == 0) {
                        statusText = "视频 " + frames + " 片 · 解码 " + video.decoded;
                    }
                } else if (isRmb(win)) {
                    if (!readFully(in, rmBuf, 0, 2)) return;
                    Rumble.feed(rmBuf, 0);
                    rumbleFrames++;
                    if (rumbleFrames % 60 == 1) {
                        statusText = "震动 " + Rumble.lastLarge + "/" + Rumble.lastSmall
                                + " · 指令 " + Rumble.packets;
                    }
                } else {
                    // 非帧头：左移一字节继续找
                    win[0] = win[1]; win[1] = win[2]; win[2] = win[3];
                    if (!readFully(in, win, 3, 1)) return;
                    if (++resync > 2000000L) { Log.w(TAG, "错位太多，放弃"); return; }
                    continue;
                }
                if (!readFully(in, win, 0, 4)) return;
            }
        } catch (IOException e) {
            Log.w(TAG, "acc read end: " + e);
        } catch (Throwable t) {
            Log.e(TAG, "readLoop", t);
        }
    }

    private void closeAccessory() {
        dumpOut = null;
        try { Rumble.stop(); } catch (Throwable ignore) {}
        try { if (accIn != null) accIn.close(); } catch (Throwable ignore) {}
        try { if (accOut != null) accOut.close(); } catch (Throwable ignore) {}
        try { if (accFd != null) accFd.close(); } catch (Throwable ignore) {}
        accIn = null; accOut = null; accFd = null;
        try { video.stop(); } catch (Throwable ignore) {}
    }

    private final byte[] frame = new byte[FRAME_LEN];
    private final byte[] extra = new byte[FRAME_LEN];

    private void sendAxes(int[] v) {
        FileOutputStream out = accOut;
        if (v == null || v.length < 6) return;
        // 无论有没有 accessory，都把最近值暴露给界面
        lastAxes = v.clone();
        lastBeat = System.currentTimeMillis();
        if (out == null) return;
        frame[0] = 'R'; frame[1] = 'C'; frame[2] = '2'; frame[3] = 'A';
        int s = seq.incrementAndGet();
        frame[4] = (byte) (s & 0xFF);
        frame[5] = (byte) ((s >> 8) & 0xFF);
        frame[6] = (byte) ((s >> 16) & 0xFF);
        frame[7] = (byte) ((s >> 24) & 0xFF);
        for (int i = 0; i < 6; i++) {
            int val;
            if (i < 4) val = v[i] & 0xFFFF;
            else if (i == 4) val = ltRaw & 0xFFFF;
            else val = rtRaw & 0xFFFF;
            frame[8 + i * 2] = (byte) (val & 0xFF);
            frame[9 + i * 2] = (byte) ((val >> 8) & 0xFF);
        }
        try {
            synchronized (WRITE_LOCK) {
                out.write(frame);
            }
            frameCount++;
            if (frameCount % 100 == 1) {
                statusText = "转发中 · 帧 " + frameCount;
            }
        } catch (IOException e) {
            // 写失败通常意味着 PC 端断开
            Log.w(TAG, "write failed: " + e);
            closeAccessory();
            statusText = "USB 断开，等待重连";
        }
    }

    /**
     * 按钮帧，同样 20 字节，magic 换成 RC2K，PC 端按 magic 分流。
     * 0..3 "RC2K" 4..7 seq 8..11 buttons 12..13 lt 14..15 rt 16..19 保留
     */
    private void sendButtons(FileOutputStream out) {
        extra[0] = 'R'; extra[1] = 'C'; extra[2] = '2'; extra[3] = 'K';
        int s = seq.incrementAndGet();
        extra[4] = (byte) (s & 0xFF);
        extra[5] = (byte) ((s >> 8) & 0xFF);
        extra[6] = (byte) ((s >> 16) & 0xFF);
        extra[7] = (byte) ((s >> 24) & 0xFF);
        int b = btnBits;
        extra[8] = (byte) (b & 0xFF);
        extra[9] = (byte) ((b >> 8) & 0xFF);
        extra[10] = (byte) ((b >> 16) & 0xFF);
        extra[11] = (byte) ((b >> 24) & 0xFF);
        extra[12] = (byte) (ltRaw & 0xFF);
        extra[13] = (byte) ((ltRaw >> 8) & 0xFF);
        extra[14] = (byte) (rtRaw & 0xFF);
        extra[15] = (byte) ((rtRaw >> 8) & 0xFF);
        try {
            out.write(extra);
        } catch (IOException e) {
            Log.w(TAG, "btn write failed: " + e);
            closeAccessory();
        }
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "RC2 网桥", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Intent i = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, i,
                Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return b.setContentTitle("RC2 USB 网桥")
                .setContentText("正在把摇杆转发到 USB")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    @Override public void onDestroy() {
        running = false;
        try { unregisterReceiver(receiver); } catch (Throwable ignore) {}
        if (reader != null) reader.stop();
        closeAccessory();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
