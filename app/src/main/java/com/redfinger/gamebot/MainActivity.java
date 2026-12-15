package com.redfinger.gamebot;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import rikka.shizuku.Shizuku;

public class MainActivity extends Activity {
    private static final int REQ_OVERLAY = 701;
    private static final int REQ_SHIZUKU = 702;
    private LinearLayout root;
    private TextView overlayValue;
    private View overlayDot;
    private TextView permissionStatus;
    private Button permissionButton;

    private final Shizuku.OnRequestPermissionResultListener shizukuPermListener =
            (requestCode, grantResult) -> {
                if (requestCode == REQ_SHIZUKU) {
                    runOnUiThread(this::updatePermissionStatus);
                }
            };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Ui.BG);
        getWindow().setNavigationBarColor(Ui.BG);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        buildHome();
        startAlbumEngineIfRequested();
    }

    private static boolean debugAlbumEngineStarted;

    /**
     * Debug-only hook: {@code adb shell am start -n com.redfinger.gamebot/.MainActivity
     * --ez start_album_engine true} starts the album engine without touching the UI.
     * Ignored in release builds (the app must be debuggable). Fires once per process
     * so an activity recreation cannot restart the engine.
     */
    private void startAlbumEngineIfRequested() {
        Intent intent = getIntent();
        boolean debuggable = (getApplicationInfo().flags
                & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        if (!debuggable || intent == null) return;
        if (intent.getBooleanExtra("debug_shell_test", false)) {
            new Thread(() -> {
                PrivilegedShell ps = new PrivilegedShell(this);
                try {
                    int mode = ps.connect(PrivilegedShell.MODE_SHIZUKU);
                    android.util.Log.i("RFG-ShellTest", "mode=" + mode);
                    android.util.Log.i("RFG-ShellTest", "uid=" + ps.exec("id"));
                    android.util.Log.i("RFG-ShellTest", "screencap=" + ps.exec(
                            "screencap -p /data/local/tmp/rfg_shizuku_test.png && echo OK"));
                    android.util.Log.i("RFG-ShellTest", "input=" + ps.exec("input keyevent 4"));
                } catch (Throwable t) {
                    android.util.Log.e("RFG-ShellTest", "FAIL", t);
                } finally {
                    ps.close();
                }
            }, "rfg-shelltest").start();
            return;
        }
        if (intent.getBooleanExtra("debug_touch_test", false)) {
            new Thread(() -> {
                PrivilegedShell ps = new PrivilegedShell(this);
                RootTouchController tc = null;
                try {
                    ps.connect(PrivilegedShell.MODE_SHIZUKU);
                    tc = new RootTouchController(ps, 1440, 3200);
                    String info = tc.initialize();
                    android.util.Log.i("RFG-TouchTest", "init=" + info);
                    int[] states = {1, 1, 0, 0, 0, 0};
                    int[] xs = {300, 700, 0, 0, 0, 0};
                    int[] ys = {2000, 2000, 0, 0, 0, 0};
                    long ms = tc.updateTouches(states, xs, ys);
                    android.util.Log.i("RFG-TouchTest", "down6 writeMs=" + ms);
                    Thread.sleep(300);
                    int[] off = {0, 0, 0, 0, 0, 0};
                    tc.updateTouches(off, xs, ys);
                    android.util.Log.i("RFG-TouchTest", "up6 OK");
                } catch (Throwable t) {
                    android.util.Log.e("RFG-TouchTest", "FAIL", t);
                } finally {
                    if (tc != null) tc.close();
                    ps.close();
                }
            }, "rfg-touchtest").start();
            return;
        }
        if (intent.getBooleanExtra("debug_stream_test", false)) {
            // Verify that closing a raw screen stream also kills screenrecord.
            new Thread(() -> {
                PrivilegedShell ps = new PrivilegedShell(this);
                RootScreenCapture capture = null;
                try {
                    ps.connect(PrivilegedShell.MODE_SHIZUKU);
                    capture = new RootScreenCapture(ps);
                    capture.captureRaw();
                    android.util.Log.i("RFG-StreamTest", "beforeClose=" + ps.exec("pidof screenrecord"));
                    capture.close();
                    capture = null;
                    Thread.sleep(800);
                    android.util.Log.i("RFG-StreamTest", "afterClose=" + ps.exec("pidof screenrecord"));
                } catch (Throwable t) {
                    android.util.Log.e("RFG-StreamTest", "FAIL", t);
                } finally {
                    if (capture != null) capture.close();
                    ps.close();
                }
            }, "rfg-streamtest").start();
            return;
        }
        if (intent.getBooleanExtra("debug_music_gesture", false)) {
            // Debug-only: exercise the real music engine through the ADB gesture path.
            RootTouchController.setForceGestureMode(true);
            Intent service = new Intent(this, BotService.class);
            service.setAction(BotService.ACTION_START_ENGINE);
            service.putExtra(BotService.EXTRA_MODE, BotService.MODE_MUSIC);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(service); else startService(service);
            moveTaskToBack(true);
            return;
        }
        if (intent.getBooleanExtra("debug_gesture_test", false)) {
            new Thread(() -> {
                PrivilegedShell ps = new PrivilegedShell(this);
                try {
                    int preferred = PrivilegedShell.rootAvailable(this)
                            ? PrivilegedShell.MODE_ROOT : PrivilegedShell.MODE_SHIZUKU;
                    ps.connect(preferred);
                    String component = "com.redfinger.gamebot/.VerificationAccessibilityService";
                    String script = "component=" + component + "; current=$(settings get secure enabled_accessibility_services 2>/dev/null); case \":$current:\" in *\":$component:\"*) ;; *) if [ -n \"$current\" ] && [ \"$current\" != \"null\" ]; then current=\"$current:$component\"; else current=\"$component\"; fi; settings put secure enabled_accessibility_services \"$current\";; esac; settings put secure accessibility_enabled 1";
                    ps.exec(script);
                    for (int i = 0; i < 24 && !VerificationAccessibilityService.isConnected(); i++) {
                        Thread.sleep(250);
                    }
                    int gx = intent.getIntExtra("gesture_x", 230);
                    int gy = intent.getIntExtra("gesture_y", 1200);
                    boolean multi = intent.getBooleanExtra("gesture_multi", false);
                    float[] xs = multi ? new float[]{230f, 1200f} : new float[]{gx};
                    float[] ys = multi ? new float[]{1200f, 2000f} : new float[]{gy};
                    boolean ok = VerificationAccessibilityService.dispatchMultiTouch(
                            xs, ys, 1440, 3200, 80);
                    android.util.Log.i("RFG-GestureTest", "connected="
                            + VerificationAccessibilityService.isConnected() + " dispatch=" + ok
                            + " at=" + gx + "," + gy + " multi=" + multi);
                } catch (Throwable t) {
                    android.util.Log.e("RFG-GestureTest", "FAIL", t);
                } finally {
                    ps.close();
                }
            }, "rfg-gesturetest").start();
            return;
        }
        if (intent.getBooleanExtra("debug_coord_test", false)) {
            new Thread(() -> {
                PrivilegedShell ps = new PrivilegedShell(this);
                RootTouchCapture capture = null;
                try {
                    int preferred = PrivilegedShell.rootAvailable(this)
                            ? PrivilegedShell.MODE_ROOT : PrivilegedShell.MODE_SHIZUKU;
                    ps.connect(preferred);
                    capture = new RootTouchCapture(ps);
                    capture.start(new RootTouchCapture.Callback() {
                        @Override public void onCaptured(int x, int y, int minX, int maxX, int minY, int maxY) {
                            android.util.Log.i("RFG-CoordTest", "captured=" + x + "," + y
                                    + " range=" + minX + ".." + maxX + "/" + minY + ".." + maxY);
                        }
                        @Override public void onError(String message) {
                            android.util.Log.e("RFG-CoordTest", "error=" + message);
                        }
                    });
                    Thread.sleep(12000);
                } catch (Throwable t) {
                    android.util.Log.e("RFG-CoordTest", "FAIL", t);
                } finally {
                    if (capture != null) capture.close();
                    ps.close();
                }
            }, "rfg-coordtest").start();
            return;
        }
        if (intent.hasExtra("debug_tap_x") && intent.hasExtra("debug_tap_y")) {
            final int x = intent.getIntExtra("debug_tap_x", 0);
            final int y = intent.getIntExtra("debug_tap_y", 0);
            // 先退出前台，让游戏重新获得焦点，再注入点击，否则点的是本页面。
            moveTaskToBack(true);
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                    () -> RootHost.tapWithRoot(this, x, y), 900);
            return;
        }
        if (!intent.getBooleanExtra("start_album_engine", false)) return;
        if (debugAlbumEngineStarted) return;
        debugAlbumEngineStarted = true;
        Intent service = new Intent(this, BotService.class);
        service.setAction(BotService.ACTION_START_ENGINE);
        service.putExtra(BotService.EXTRA_MODE, BotService.MODE_ALBUM);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(service); else startService(service);
        // Leave the foreground so the OCR sees the game, not this activity.
        moveTaskToBack(true);
    }

    @Override public boolean dispatchTouchEvent(android.view.MotionEvent event) {
        if (getIntent() != null && getIntent().getBooleanExtra("debug_gesture_test", false)) {
            android.util.Log.i("RFG-GestureTest", "touch action=" + event.getActionMasked()
                    + " pointers=" + event.getPointerCount());
        }
        return super.dispatchTouchEvent(event);
    }

    @Override protected void onResume() {
        super.onResume();
        try { Shizuku.addRequestPermissionResultListener(shizukuPermListener); } catch (Throwable ignored) {}
        if (overlayValue != null) updatePermissionStatus();
    }

    @Override protected void onPause() {
        super.onPause();
        try { Shizuku.removeRequestPermissionResultListener(shizukuPermListener); } catch (Throwable ignored) {}
    }

    private void buildHome() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setBackgroundColor(Ui.BG);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(44), dp(24), dp(32));
        root.setBackgroundColor(Ui.BG);
        scroll.addView(root);

        // ── Header ──────────────────────────────────────────────
        root.addView(Ui.label(this, "REDFINGER  ·  AUTOMATION", Ui.MUTED));
        root.addView(Ui.text(this, "自动化助手", 32, Ui.INK, true), Ui.lp(-2, -2, dp(10)));
        root.addView(Ui.text(this, "选择一个功能，开始你的自动化任务。", 14, Ui.SUBTLE, false),
                Ui.lp(-2, -2, dp(6)));

        // ── Environment ─────────────────────────────────────────
        root.addView(Ui.label(this, "运行环境", Ui.MUTED), Ui.lp(-2, -2, dp(40)));
        LinearLayout env = Ui.card(this);
        root.addView(env, Ui.lp(-1, -2, dp(12)));

        LinearLayout overlayRow = new LinearLayout(this);
        overlayRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams nameLp = Ui.lp(0, -2); nameLp.weight = 1f;
        overlayRow.addView(Ui.text(this, "悬浮窗权限", 14, Ui.INK, false), nameLp);
        overlayDot = Ui.dot(this, Ui.MUTED);
        LinearLayout.LayoutParams dotLp = Ui.lp(dp(7), dp(7)); dotLp.rightMargin = dp(8);
        overlayRow.addView(overlayDot, dotLp);
        overlayValue = Ui.text(this, "检查中", 14, Ui.SUBTLE, false);
        overlayRow.addView(overlayValue);
        env.addView(overlayRow);

        env.addView(Ui.divider(this), Ui.lp(-1, Ui.hairline(this), dp(14)));

        LinearLayout privilegedRow = new LinearLayout(this);
        privilegedRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams privilegedNameLp = Ui.lp(0, -2); privilegedNameLp.weight = 1f;
        privilegedRow.addView(Ui.text(this, "特权通道", 14, Ui.INK, false), privilegedNameLp);
        permissionStatus = Ui.text(this, "检查中", 12, Ui.MUTED, false);
        privilegedRow.addView(permissionStatus);
        env.addView(privilegedRow, Ui.lp(-1, -2, dp(14)));

        permissionButton = Ui.button(this, "授予悬浮窗权限", false);
        env.addView(permissionButton, Ui.lp(-1, dp(46), dp(18)));
        permissionButton.setOnClickListener(v -> requestOverlayPermission());

        Button shizukuButton = Ui.button(this, "授权 Shizuku（无 Root 用户）", false);
        env.addView(shizukuButton, Ui.lp(-1, dp(46), dp(8)));
        shizukuButton.setOnClickListener(v -> onShizukuButton());

        // ── Features ────────────────────────────────────────────
        root.addView(Ui.label(this, "功能", Ui.MUTED), Ui.lp(-2, -2, dp(36)));
        root.addView(featureCard("01", "游戏挂机", "自动识别场景 · 战斗 · 寻敌",
                "复用现有 OCR 游戏引擎", "启动游戏挂机", BotService.MODE_GAME), Ui.lp(-1, -2, dp(12)));
        root.addView(featureCard("02", "音游辅助", "六轨颜色识别 · 多点触控",
                "Root 直写；Shizuku ADB 模式自动用无障碍多点手势", "启动音游辅助", BotService.MODE_MUSIC), Ui.lp(-1, -2, dp(12)));
        root.addView(featureCard("03", "专辑补难度", "12 首 · 自动选难度 · 100% 判定",
                "复用六轨打歌模块 · 需先记录两个固定坐标", "启动专辑脚本", BotService.MODE_ALBUM), Ui.lp(-1, -2, dp(12)));

        // ── Footer ──────────────────────────────────────────────
        root.addView(Ui.text(this, "三个功能不能同时运行。无 Root 用户请先授权 Shizuku；ADB 模式下音游会自动使用无障碍多点手势，需允许小埋开启无障碍服务。",
                12, Ui.MUTED, false), Ui.lp(-1, -2, dp(24)));
        Button emailSettings = Ui.button(this, "邮箱提醒设置", false);
        root.addView(emailSettings, Ui.lp(-1, dp(48), dp(20)));
        emailSettings.setOnClickListener(v -> startActivity(new Intent(this, EmailSettingsActivity.class)));

        setContentView(scroll);
        updatePermissionStatus();
    }

    private View featureCard(String number, String name, String desc, String detail, String action, String mode) {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.label(this, number, Ui.ACCENT));
        card.addView(Ui.text(this, name, 19, Ui.INK, true), Ui.lp(-2, -2, dp(10)));
        card.addView(Ui.text(this, desc, 13, Ui.SUBTLE, false), Ui.lp(-2, -2, dp(4)));
        card.addView(Ui.divider(this), Ui.lp(-1, Ui.hairline(this), dp(16)));
        card.addView(Ui.text(this, detail, 12, Ui.MUTED, false), Ui.lp(-1, -2, dp(14)));
        Button launch = Ui.button(this, action, true);
        LinearLayout.LayoutParams blp = Ui.lp(-2, dp(42), dp(16));
        blp.gravity = Gravity.END;
        card.addView(launch, blp);
        launch.setOnClickListener(v -> launchModule(mode));
        return card;
    }

    private void launchModule(String mode) {
        if (!Settings.canDrawOverlays(this)) { requestOverlayPermission(); return; }
        Intent i = new Intent(this, BotService.class);
        // Main-screen feature buttons only open the floating controller.
        // The engine starts only after the user taps the floating ▶ button.
        i.setAction(BotService.ACTION_SHOW);
        i.putExtra(BotService.EXTRA_MODE, mode);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
    }

    private void updatePermissionStatus() {
        if (overlayValue == null) return;
        boolean overlay = Settings.canDrawOverlays(this);
        int color = overlay ? Ui.OK : Ui.WARN;
        overlayValue.setText(overlay ? "已授权" : "未授权");
        overlayValue.setTextColor(color);
        overlayDot.setBackground(Ui.oval(color));
        permissionButton.setVisibility(overlay ? View.GONE : View.VISIBLE);
        if (permissionStatus == null) return;

        boolean rooted = PrivilegedShell.rootAvailable(this);
        String shizuku;
        try {
            if (!PrivilegedShell.shizukuAvailable()) {
                shizuku = "未就绪";
            } else {
                int uid = Shizuku.getUid();
                shizuku = "已授权（" + (uid == 0 ? "Root 模式" : "ADB/Shell 模式") + "）";
            }
        } catch (Throwable ignored) {
            shizuku = "未就绪";
        }
        permissionStatus.setText("Root " + (rooted ? "可用" : "不可用") + " · Shizuku " + shizuku);
        permissionStatus.setTextColor(rooted || !shizuku.startsWith("未") ? Ui.OK : Ui.WARN);
    }

    private void onShizukuButton() {
        try {
            if (Shizuku.isPreV11() || !Shizuku.pingBinder()) {
                Intent intent = new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://shizuku.rikka.app/download/"));
                try { startActivity(intent); }
                catch (Throwable ignored) {
                    android.widget.Toast.makeText(this, "请先安装 Shizuku 并在开发者选项开启无线调试",
                            android.widget.Toast.LENGTH_LONG).show();
                }
                return;
            }
            if (!PrivilegedShell.ensureShizukuPermission(REQ_SHIZUKU)) {
                android.widget.Toast.makeText(this, "请在弹出的对话框中允许本应用的 Shizuku 授权",
                        android.widget.Toast.LENGTH_SHORT).show();
            }
            updatePermissionStatus();
        } catch (Throwable t) {
            android.widget.Toast.makeText(this, "Shizuku 授权失败：" + t.getMessage(),
                    android.widget.Toast.LENGTH_LONG).show();
        }
    }

    private void requestOverlayPermission() {
        if (!Settings.canDrawOverlays(this)) {
            Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivityForResult(intent, REQ_OVERLAY);
        } else updatePermissionStatus();
    }

    private int dp(float n) { return Ui.dp(this, n); }
}
