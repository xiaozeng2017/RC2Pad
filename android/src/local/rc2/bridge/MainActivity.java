package local.rc2.bridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * RC2 USB 网桥界面。
 * 摇杆：RC2 → USB bulk IN → 虚拟 Xbox 手柄。
 * 画面：PC ffmpeg → AOA bulk OUT → MediaCodec → SurfaceView。
 * 屏保：全屏 PNG（默认纯黑），底部可换图，选择结果持久化。
 */
public class MainActivity extends Activity {

    private static final int REQ_PICK = 1001;

    private Button toggle;
    private TextView status;
    private TextView axes;
    private TextView meta;
    private TextView vstat;
    private LinearLayout panel;
    private LinearLayout bottomBar;
    private Button btnPick;
    private Button btnSaver;
    private SurfaceView preview;
    private TextView hint;
    private ImageView saver;
    private SharedPreferences sp;
    private boolean saverOn = false;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean polling = false;

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (!polling) return;
            status.setText(GamepadService.getStatusText());
            int[] v = GamepadService.lastAxes;
            axes.setText(String.format("L   %5d   %5d\nR   %5d   %5d\nAUX %5d   %5d",
                    v[0], v[1], v[2], v[3], v[4], v[5]));
            long age = GamepadService.lastBeat == 0 ? -1
                    : System.currentTimeMillis() - GamepadService.lastBeat;
            meta.setText("轴 " + GamepadService.axisPackets + "   " + GamepadService.lastAxisDesc
                    + "\n键 " + GamepadService.keyPackets + "   " + GamepadService.lastKeyDesc
                    + "\nLT " + GamepadService.ltRaw + "   RT " + GamepadService.rtRaw
                    + "\n包 " + GamepadService.rawPackets + "   按钮 " + GamepadService.btnPackets
                    + "\n管道 " + GamepadService.rawSent + "/" + GamepadService.rawKeys
                    + "   订 " + McuReader.subDesc
                    + "\n" + GamepadService.lastRawDesc
                    + "\n帧 " + GamepadService.frames + "   帧龄 " + age + "ms"
                    + "\n" + GamepadService.inputDevices);

            VideoDecoder vd = GamepadService.video;
            String vt = "视频 " + vd.state + "   片 " + vd.pushed + "   解 " + vd.decoded
                    + "   丢 " + vd.dropped + "   IDR " + vd.idrSeen;
            if (vd.error != null) vt = vt + "\n" + vd.error;
            vstat.setText(vt);

            if (saverOn) {
                hint.setVisibility(View.GONE);
            } else if (vd.decoded > 0) {
                hint.setVisibility(View.GONE);
            } else {
                hint.setVisibility(View.VISIBLE);
                hint.setText("画面未出\n" + vd.state
                        + "\n片 " + vd.pushed + " · 解 " + vd.decoded + " · 丢 " + vd.dropped);
            }

            toggle.setText(GamepadService.isRunning() ? "停止" : "开始");
            ui.postDelayed(this, 200);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sp = getSharedPreferences("rc2pad", MODE_PRIVATE);
        dumpInputDevices();

        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Color.BLACK);

        preview = new SurfaceView(this);
        preview.setZOrderMediaOverlay(false);
        frame.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        preview.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) {
                GamepadService.video.setSurface(h.getSurface());
            }
            @Override public void surfaceChanged(SurfaceHolder h, int format, int w, int hh) {
                GamepadService.video.setSurface(h.getSurface());
            }
            @Override public void surfaceDestroyed(SurfaceHolder h) {
                GamepadService.video.setSurface(null);
            }
        });
        preview.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean show = panel.getVisibility() != View.VISIBLE;
                panel.setVisibility(show ? View.VISIBLE : View.GONE);
                bottomBar.setVisibility(show ? View.VISIBLE : View.GONE);
            }
        });

        hint = new TextView(this);
        hint.setTextSize(24);
        hint.setTextColor(Color.rgb(255, 210, 120));
        hint.setGravity(Gravity.CENTER);
        hint.setText("画面未出");
        frame.addView(hint, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));

        panel = buildPanel();
        panel.setBackgroundColor(Color.argb(228, 18, 18, 20));
        frame.addView(panel, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        bottomBar = buildBottomBar();
        frame.addView(bottomBar, new FrameLayout.LayoutParams(-1, dp(58), Gravity.BOTTOM));

        saver = new ImageView(this);
        saver.setBackgroundColor(Color.BLACK);
        saver.setScaleType(ImageView.ScaleType.FIT_CENTER);
        saver.setVisibility(View.GONE);
        saver.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { hideSaver(); }
        });
        frame.addView(saver, new FrameLayout.LayoutParams(-1, -1));

        setContentView(frame);

        restoreSaver();
        askStorage();
    }

    // ---------- 底部工具条 ----------

    /** 枚举系统输入设备，确认 RC2 的物理键挂在哪个设备上 */
    private void dumpInputDevices() {
        try {
            StringBuilder sb = new StringBuilder("设备 ");
            int n = 0;
            for (int id : InputDevice.getDeviceIds()) {
                InputDevice d = InputDevice.getDevice(id);
                if (d == null) continue;
                if (n > 0) sb.append(" | ");
                sb.append(d.getName()).append("(#").append(id).append(")");
                n++;
            }
            GamepadService.inputDevices = n == 0 ? "无输入设备" : sb.toString();
        } catch (Throwable t) {
            GamepadService.inputDevices = "枚举失败 " + t;
        }
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            GamepadService.keyPackets++;
            GamepadService.lastKeyDesc = e.getKeyCode() + " "
                    + KeyEvent.keyCodeToString(e.getKeyCode())
                    + " scan=" + e.getScanCode();
        }
        if (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP) {
            GamepadService.onUiKey(e.getKeyCode(), e.getAction() == KeyEvent.ACTION_DOWN);
        }
        return super.dispatchKeyEvent(e);
    }

    @Override public boolean onGenericMotionEvent(MotionEvent e) {
        try {
            InputDevice dev = e.getDevice();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 64; i++) {
                if (dev != null && dev.getMotionRange(i) == null) continue;
                float v = e.getAxisValue(i);
                if (v != 0f) sb.append("a").append(i).append("=")
                        .append(String.format("%.2f", v)).append(" ");
                InputDevice.MotionRange r = dev == null ? null : dev.getMotionRange(i);
                if (r != null) {
                    GamepadService.onUiAxis(i, Math.round(v),
                            Math.round(r.getMin()), Math.round(r.getMax()));
                }
            }
            if (e.getAction() == MotionEvent.ACTION_SCROLL) {
                sb.append("scroll=").append(e.getAxisValue(MotionEvent.AXIS_SCROLL));
            }
            if (sb.length() > 0) {
                GamepadService.axisPackets++;
                GamepadService.lastAxisDesc = sb.toString().trim();
            }
        } catch (Throwable ignore) {}
        return super.onGenericMotionEvent(e);
    }

    private LinearLayout buildBottomBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.argb(210, 14, 14, 16));
        bar.setPadding(dp(10), dp(6), dp(10), dp(6));

        btnPick = new Button(this);
        btnPick.setText("换 PNG 屏保");
        btnPick.setTextSize(14);
        btnPick.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { pickImage(); }
        });
        LinearLayout.LayoutParams p1 = new LinearLayout.LayoutParams(0, -2, 1f);
        p1.rightMargin = dp(8);
        bar.addView(btnPick, p1);

        btnSaver = new Button(this);
        btnSaver.setText("显示屏保");
        btnSaver.setTextSize(14);
        btnSaver.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showSaver(); }
        });
        bar.addView(btnSaver, new LinearLayout.LayoutParams(0, -2, 1f));

        return bar;
    }

    // ---------- 屏保 ----------

    private void showSaver() {
        saverOn = true;
        saver.setVisibility(View.VISIBLE);
        panel.setVisibility(View.GONE);
        bottomBar.setVisibility(View.GONE);
        hint.setVisibility(View.GONE);
    }

    private void hideSaver() {
        saverOn = false;
        saver.setVisibility(View.GONE);
        panel.setVisibility(View.VISIBLE);
        bottomBar.setVisibility(View.VISIBLE);
        toast("屏保已退出，底下可以换图");
    }

    private void restoreSaver() {
        String s = sp.getString("saver_uri", null);
        if (s == null || s.length() == 0) return;
        Bitmap bm = decodeUri(Uri.parse(s));
        if (bm != null) saver.setImageBitmap(bm);
    }

    // ---------- 选图 ----------

    private void pickImage() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("image/*");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_PICK);
            return;
        } catch (Throwable t) { /* 没有文件管理器，往下退 */ }

        try {
            Intent g = new Intent(Intent.ACTION_GET_CONTENT);
            g.addCategory(Intent.CATEGORY_OPENABLE);
            g.setType("image/*");
            startActivityForResult(g, REQ_PICK);
            return;
        } catch (Throwable t) { /* 继续往下退 */ }

        File fixed = new File("/sdcard/rc2saver.png");
        if (fixed.exists()) { applyFile(fixed.getAbsolutePath()); return; }
        showFallbackPicker();
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK) return;
        if (res != RESULT_OK || data == null || data.getData() == null) {
            toast("没选图");
            return;
        }
        Uri u = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Throwable t) { /* GET_CONTENT 不支持持久授权，忽略 */ }
        sp.edit().putString("saver_uri", u.toString()).apply();
        Bitmap bm = decodeUri(u);
        if (bm == null) { toast("这张图读不出来，换一张试试"); return; }
        saver.setImageBitmap(bm);
        showSaver();
        toast("屏保已换成这张图");
    }

    private void applyFile(String path) {
        Uri u = Uri.fromFile(new File(path));
        sp.edit().putString("saver_uri", u.toString()).apply();
        Bitmap bm = decodeUri(u);
        if (bm == null) { toast("这张图读不出来"); return; }
        saver.setImageBitmap(bm);
        showSaver();
        toast("屏保已换成这张图");
    }

    private void showFallbackPicker() {
        final List<String> paths = new ArrayList<String>();
        String[] roots = {"/sdcard/Pictures", "/sdcard/Download", "/sdcard/DCIM",
                "/sdcard/Documents", "/sdcard"};
        for (int k = 0; k < roots.length; k++) {
            File d = new File(roots[k]);
            File[] fs = d.listFiles();
            if (fs == null) continue;
            for (int j = 0; j < fs.length; j++) {
                File f = fs[j];
                if (!f.isFile()) continue;
                String n = f.getName().toLowerCase();
                if (n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg")) {
                    String ap = f.getAbsolutePath();
                    if (!paths.contains(ap)) paths.add(ap);
                }
            }
            if (paths.size() >= 40) break;
        }
        if (paths.isEmpty()) {
            toast("没找到图片。把 PNG 放到 /sdcard/rc2saver.png 再点「换 PNG 屏保」");
            return;
        }
        final String[] arr = paths.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle("选一张图当屏保")
                .setItems(arr, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        applyFile(arr[which]);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void askStorage() {
        if (Build.VERSION.SDK_INT < 23) return;
        if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED) return;
        try {
            requestPermissions(new String[]{android.Manifest.permission.READ_EXTERNAL_STORAGE}, 2001);
        } catch (Throwable t) { /* 定制机能不给就算了 */ }
    }

    private Bitmap decodeUri(Uri u) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            InputStream is = getContentResolver().openInputStream(u);
            BitmapFactory.decodeStream(is, null, o);
            if (is != null) is.close();
            int w = o.outWidth, h = o.outHeight;
            if (w <= 0 || h <= 0) {
                if (u.getScheme() != null && u.getScheme().equals("file")) {
                    BitmapFactory.decodeFile(u.getPath(), o);
                    w = o.outWidth; h = o.outHeight;
                }
            }
            int sample = 1;
            while (w / sample > 2048 || h / sample > 2048) sample *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            InputStream is2 = getContentResolver().openInputStream(u);
            Bitmap bm = BitmapFactory.decodeStream(is2, null, o2);
            if (is2 != null) is2.close();
            return bm;
        } catch (Throwable t) {
            try {
                if (u.getPath() != null) return BitmapFactory.decodeFile(u.getPath());
            } catch (Throwable t2) { }
            return null;
        }
    }

    // ---------- 面板 ----------

    private LinearLayout buildPanel() {
        int pad = dp(14);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("RC2 USB 网桥");
        title.setTextSize(20);
        title.setTextColor(Color.WHITE);
        title.setGravity(Gravity.START);
        root.addView(title, lp(-1, -2, 0, dp(2)));

        TextView sub = new TextView(this);
        sub.setText("摇杆 → USB → 虚拟手柄　|　电脑画面 → USB → 这里");
        sub.setTextSize(11);
        sub.setTextColor(Color.rgb(150, 150, 160));
        root.addView(sub, lp(-1, -2, 0, dp(10)));

        toggle = new Button(this);
        toggle.setText("开始");
        toggle.setTextSize(15);
        toggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Intent i = new Intent(MainActivity.this, GamepadService.class);
                if (GamepadService.isRunning()) {
                    i.setAction(GamepadService.ACTION_STOP);
                    startService(i);
                } else {
                    i.setAction(GamepadService.ACTION_START);
                    if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
                    else startService(i);
                }
                ui.postDelayed(new Runnable() {
                    @Override public void run() { toggle.setText(GamepadService.isRunning() ? "停止" : "开始"); }
                }, 400);
            }
        });
        root.addView(toggle, lp(-1, dp(44), 0, dp(10)));

        status = new TextView(this);
        status.setText("未启动");
        status.setTextSize(13);
        status.setTextColor(Color.rgb(120, 220, 160));
        root.addView(status, lp(-1, -2, 0, dp(8)));

        axes = new TextView(this);
        axes.setText("L      -      -\nR      -      -\nAUX    -      -");
        axes.setTextSize(16);
        axes.setTypeface(Typeface.MONOSPACE);
        axes.setTextColor(Color.WHITE);
        axes.setBackgroundColor(Color.rgb(30, 30, 34));
        axes.setPadding(dp(12), dp(10), dp(12), dp(10));
        root.addView(axes, lp(-1, -2, 0, dp(6)));

        meta = new TextView(this);
        meta.setText("轴 0");
        meta.setTextSize(14);
        meta.setTypeface(Typeface.MONOSPACE);
        meta.setTextColor(Color.rgb(200, 200, 210));
        root.addView(meta, lp(-1, -2, 0, dp(4)));

        vstat = new TextView(this);
        vstat.setText("视频 空闲");
        vstat.setTextSize(11);
        vstat.setTextColor(Color.rgb(110, 170, 240));
        root.addView(vstat, lp(-1, -2, 0, dp(4)));

        TextView tip = new TextView(this);
        tip.setText("点画面：收起/展开面板。屏保中点一下屏幕即可退出。");
        tip.setTextSize(11);
        tip.setTextColor(Color.rgb(110, 110, 120));
        root.addView(tip, lp(-1, -2, 0, 0));

        return root;
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private LinearLayout.LayoutParams lp(int w, int h, int top, int bottom) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.topMargin = top;
        p.bottomMargin = bottom;
        return p;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    @Override protected void onResume() {
        super.onResume();
        polling = true;
        ui.post(refresh);
    }

    @Override protected void onPause() {
        super.onPause();
        polling = false;
        ui.removeCallbacks(refresh);
    }
}
