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
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 前台服务：Binder 读 RC2 摇杆 → AOA bulk 输出给电脑。
 *
 * v25 修的几处结构性问题：
 *   1) 所有 USB 写改走独立的发送队列 + 发送线程。
 *      以前是在 Binder 回调线程里直接 out.write()，PC 那边一不读、管道一满，
 *      write 就永久阻塞，回调线程跟着卡死，表现就是“摇杆计数冻住不动”。
 *      现在回调只入队，队列满了丢最旧的，绝不阻塞回调。
 *   2) 健康看门狗：发送 4 秒写不出去 → 重开 accessory；
 *      摇杆 5 秒没有回调 → 重建 McuReader（Binder 侧卡死的自救）。
 *   3) 接管 accessory 时调 Rumble.arm()，把管道里残留的旧震动帧丢掉，
 *      避免“重连之后它自己嗡”。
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
    public static volatile byte[] btnRaw = null;
    public static volatile long lastBtnAt = 0L;

    /** 诊断：系统输入层 */
    public static volatile int keyPackets = 0;
    public static volatile String lastKeyDesc = "-";
    public static volatile int axisPackets = 0;
    public static volatile String lastAxisDesc = "-";
    public static volatile String inputDevices = "-";

    /** 按钮位图（Xbox 序）与两个波轮量，0..65535 */
    public static volatile int btnBits = 0;
    public static volatile int ltRaw = 0;
    public static volatile int rtRaw = 0;
    public static volatile int lastKeyCode = -1;

    /** 所有写 USB 的地方共用这把锁 */
    static final Object WRITE_LOCK = new Object();

    /** 发送队列：Binder 回调只入队，真正的 write 在 tx 线程里做 */
    private static final ArrayBlockingQueue<byte[]> TXQ = new ArrayBlockingQueue<byte[]>(128);

    /** 透明管道：所有 DUML 包原样转发的输出流与计数 */
    static volatile FileOutputStream dumpOut = null;
    public static volatile int rawSent = 0;
    public static volatile int rawKeys = 0;
    private static volatile long rawSecStamp = 0L;
    private static volatile int rawSecCount = 0;
    private static volatile long axisSecStamp = 0L;
    private static volatile int axisSecCount = 0;
    static final java.util.HashSet<Integer> rawKeySet = new java.util.HashSet<Integer>();

    /** 视频解码器 */
    public static final VideoDecoder video = new VideoDecoder();

    private McuReader reader;
    private UsbManager usbManager;
    private ParcelFileDescriptor accFd;
    private volatile FileOutputStream accOut;
    private FileInputStream accIn;
    private Thread readThread;
    private Thread watchThread;
    private Thread txThread;
    private Thread healthThread;

    private volatile boolean txRunning = false;
    private volatile boolean healthRunning = false;
    private volatile long lastTxOk = 0L;
    private volatile int txDropped = 0;
    private volatile int readerRestarts = 0;
    /** 每次开 accessory 递增，用来踢掉上一代读线程 */
    private volatile int readGen = 0;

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

    /** 入队一帧，队列满就丢最旧的，绝不阻塞调用者 */
    private static void enqueue(byte[] f) {
        if (f == null) return;
        if (!TXQ.offer(f)) {
            TXQ.poll();
            TXQ.offer(f);
        }
    }

    /**
     * 透明管道：把 RC2 推上来的每一个 DUML 包原样转给电脑端。
     * RC2R 帧定长 256：magic(4) + cs(1) + ci(1) + flags(1) + 保留(1)
     *                    + len(uint16 LE) + payload(最多 246)
     */
    static void feedRaw(int cs, int ci, int flags, byte[] p) {
        if (dumpOut == null) return;
        long now = System.currentTimeMillis();
        boolean axis = (cs == 6 && ci == 174);
        // 6/174 是摇杆+波轮的唯一来源，绝对不能和一堆诊断包抢配额。
        // v25 之前是全局 120 帧/秒先到先得，包一多就把轴包淹了，
        // PC 那边表现就是“原包 0、波轮不动”。
        if (axis) {
            if (now - axisSecStamp > 1000L) { axisSecStamp = now; axisSecCount = 0; }
            if (axisSecCount >= 400) return;
            axisSecCount++;
        } else {
            if (now - rawSecStamp > 1000L) { rawSecStamp = now; rawSecCount = 0; }
            if (rawSecCount >= 120) return;
            rawSecCount++;
        }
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
        enqueue(f);
    }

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

    public static void onUiAxis(int axis, int value, int min, int max) {
        float span = (max - min) <= 0 ? 1f : (max - min);
        float v = (value - min) / span;
        float c = (v - 0.5f) * 2f;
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
        // 注意：健康看门狗不能在这里起。onCreate 时 running 还是 false，
        // 线程一进 while(running) 就退出——v25 就是这么变成摆设的。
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

        UsbAccessory existing = findAttachedAccessory();
        if (existing != null) {
            Log.i(TAG, "already in accessory mode: " + existing.getModel());
            openAccessory(existing);
        }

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
                            statusText = statusText + " · 未枚举到配件";
                        }
                    }
                }
            }, "rc2-acc-watch");
            watchThread.setDaemon(true);
            watchThread.start();
        }

        reader = buildReader();
        startTx();
        startHealth();      // 必须在 running=true 之后，否则线程秒退
        return START_STICKY;
    }

    private McuReader buildReader() {
        return new McuReader(new McuReader.Listener() {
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
    }

    /** 发送线程：唯一真正往 USB 写数据的地方 */
    private void startTx() {
        if (txRunning) return;
        txRunning = true;
        lastTxOk = System.currentTimeMillis();
        txThread = new Thread(new Runnable() {
            @Override public void run() { txLoop(); }
        }, "rc2-acc-tx");
        txThread.setDaemon(true);
        txThread.start();
    }

    private void txLoop() {
        while (running && txRunning) {
            byte[] f;
            try {
                f = TXQ.poll(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                break;
            }
            if (f == null) continue;
            FileOutputStream out = accOut;
            if (out == null) continue;
            try {
                synchronized (WRITE_LOCK) {
                    out.write(f);
                }
                lastTxOk = System.currentTimeMillis();
                frameCount++;
                if (frameCount % 100 == 1) {
                    statusText = "转发中 · 帧 " + frameCount
                            + (txDropped > 0 ? " · 丢 " + txDropped : "");
                }
            } catch (IOException e) {
                Log.w(TAG, "tx write failed: " + e);
                closeAccessory();
                statusText = "USB 断开，等待重连";
                break;
            } catch (Throwable t) {
                Log.e(TAG, "txLoop", t);
            }
        }
        txRunning = false;
    }

    /** 健康看门狗：USB 写不动 → 重开；摇杆没回调 → 重建 McuReader */
    private void startHealth() {
        if (healthRunning) return;
        healthRunning = true;
        healthThread = new Thread(new Runnable() {
            @Override public void run() {
                // 用 while(true) + 内部判断，不能写成 while(running)：
                // 服务被叫停再起来时 running 会重新变 true，而线程已经退出了
                while (true) {
                    try { Thread.sleep(2000); } catch (InterruptedException ie) { break; }
                    if (!running) continue;
                    long now = System.currentTimeMillis();

                    // 1) USB 有句柄但 4 秒一个字节都写不出去
                    if (accOut != null && lastTxOk > 0 && now - lastTxOk > 4000) {
                        Log.w(TAG, "发送通道 4 秒无成功写入，重开 accessory");
                        statusText = "发送卡住，正在重连";
                        closeAccessory();
                        UsbAccessory acc = findAttachedAccessory();
                        if (acc != null) openAccessory(acc);
                        continue;
                    }

                    // 2) 摇杆 5 秒没有回调：Binder 侧卡死，重建读取器
                    if (lastBeat > 0 && now - lastBeat > 5000) {
                        if (readerRestarts < 40) {
                            readerRestarts++;
                            Log.w(TAG, "摇杆 5 秒无数据，重建 McuReader #" + readerRestarts);
                            statusText = "摇杆通道重建 #" + readerRestarts;
                            try { if (reader != null) reader.stop(); } catch (Throwable ignore) {}
                            try { reader = buildReader(); } catch (Throwable t) {
                                Log.e(TAG, "重建 McuReader 失败", t);
                            }
                            lastBeat = now;   // 给新一轮一个宽限期
                        }
                    }
                }
                healthRunning = false;
            }
        }, "rc2-health");
        healthThread.setDaemon(true);
        healthThread.start();
        Log.i(TAG, "健康看门狗已启动");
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

    private synchronized void openAccessory(UsbAccessory acc) {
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

            // 每一代读线程一个编号，老线程发现编号变了就自己退出，
            // 否则重连几次就有几个线程同时读同一个 fd，帧会被撕开
            final int gen = ++readGen;

            // 接管瞬间：管道里可能残留上一轮的 RMBL，先划一段丢弃窗口
            Rumble.arm(300);
            TXQ.clear();
            lastTxOk = System.currentTimeMillis();
            startTx();
            statusText = "USB 已连接，正在转发摇杆";

            readThread = new Thread(new Runnable() {
                @Override public void run() { readLoop(gen); }
            }, "rc2-acc-read");
            readThread.setDaemon(true);
            readThread.start();
            Log.i(TAG, "accessory opened, fd=" + fd + "，已设置 300ms 震动丢弃窗口");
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

    private static boolean isRmb(byte[] w) {
        return w[0] == 'R' && w[1] == 'M' && w[2] == 'B' && w[3] == 'L';
    }

    private final byte[] rmBuf = new byte[2];

    private void readLoop(int gen) {
        FileInputStream in = accIn;
        if (in == null) return;
        byte[] win = new byte[4];
        byte[] myVid = new byte[256 * 1024];
        long resync = 0, frames = 0, rumbleFrames = 0;
        try {
            if (!readFully(in, win, 0, 4)) return;
            while (running && gen == readGen) {
                if (isVid(win)) {
                    if (!readFully(in, lenBuf, 0, 4)) return;
                    int len = (lenBuf[0] & 0xFF) | ((lenBuf[1] & 0xFF) << 8)
                            | ((lenBuf[2] & 0xFF) << 16) | ((lenBuf[3] & 0xFF) << 24);
                    if (len <= 0 || len > 4 * 1024 * 1024) {
                        Log.w(TAG, "非法长度 " + len + "，重新对齐");
                        if (!readFully(in, win, 0, 4)) return;
                        continue;
                    }
                    if (myVid.length < len) myVid = new byte[len];
                    if (!readFully(in, myVid, 0, len)) return;
                    video.push(myVid, len);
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

    private synchronized void closeAccessory() {
        dumpOut = null;
        txRunning = false;
        readGen++;          // 让上一代读线程立刻失效，别和新的抢同一个 fd
        TXQ.clear();
        try { Rumble.stop(); } catch (Throwable ignore) {}
        try { if (accIn != null) accIn.close(); } catch (Throwable ignore) {}
        try { if (accOut != null) accOut.close(); } catch (Throwable ignore) {}
        try { if (accFd != null) accFd.close(); } catch (Throwable ignore) {}
        accIn = null; accOut = null; accFd = null;
        try { video.stop(); } catch (Throwable ignore) {}
    }

    private final byte[] frame = new byte[FRAME_LEN];
    private final byte[] extra = new byte[FRAME_LEN];

    /** 只入队，不写盘——写盘交给 tx 线程，回调线程绝不被 USB 拖住 */
    private void sendAxes(int[] v) {
        if (v == null || v.length < 6) return;
        lastAxes = v.clone();
        lastBeat = System.currentTimeMillis();
        if (accOut == null) return;
        byte[] f = new byte[FRAME_LEN];
        f[0] = 'R'; f[1] = 'C'; f[2] = '2'; f[3] = 'A';
        int s = seq.incrementAndGet();
        f[4] = (byte) (s & 0xFF);
        f[5] = (byte) ((s >> 8) & 0xFF);
        f[6] = (byte) ((s >> 16) & 0xFF);
        f[7] = (byte) ((s >> 24) & 0xFF);
        for (int i = 0; i < 6; i++) {
            int val;
            if (i < 4) val = v[i] & 0xFFFF;
            else if (i == 4) val = ltRaw & 0xFFFF;
            else val = rtRaw & 0xFFFF;
            f[8 + i * 2] = (byte) (val & 0xFF);
            f[9 + i * 2] = (byte) ((val >> 8) & 0xFF);
        }
        enqueue(f);
    }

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
        enqueue(extra.clone());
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
