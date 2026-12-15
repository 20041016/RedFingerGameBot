package com.redfinger.gamebot;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.util.Log;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Reads visible UI text and clicks named diagnostic controls only. */
public class VerificationAccessibilityService extends AccessibilityService {
    private static final String TAG = "RFG-VerifyA11y";
    private static volatile VerificationAccessibilityService instance;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        Log.i(TAG, "验证页面无障碍服务已连接");
    }

    @Override public void onAccessibilityEvent(android.view.accessibility.AccessibilityEvent event) {
        // Passive listener: never pauses the game engine or completes identity verification.
    }

    @Override public void onInterrupt() { }

    @Override public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    public static String readVisibleText() {
        VerificationAccessibilityService svc = instance;
        if (svc == null) return "";
        AtomicReference<String> result = new AtomicReference<>("");
        CountDownLatch latch = new CountDownLatch(1);
        svc.main.post(() -> {
            AccessibilityNodeInfo root = null;
            try {
                root = svc.getRootInActiveWindow();
                StringBuilder out = new StringBuilder();
                collectVisible(root, out, 0);
                result.set(out.toString());
            } catch (Throwable t) {
                Log.w(TAG, "读取可见无障碍文本失败", t);
            } finally {
                if (root != null) root.recycle();
                latch.countDown();
            }
        });
        try {
            if (!latch.await(1500, TimeUnit.MILLISECONDS)) return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
        return result.get();
    }

    public static boolean clickVisibleText(String wanted) {
        VerificationAccessibilityService svc = instance;
        if (svc == null || wanted == null || wanted.trim().isEmpty()) return false;
        AtomicBoolean clicked = new AtomicBoolean(false);
        CountDownLatch latch = new CountDownLatch(1);
        svc.main.post(() -> {
            AccessibilityNodeInfo root = null;
            try {
                root = svc.getRootInActiveWindow();
                clicked.set(findAndClick(root, wanted.trim(), 0));
            } catch (Throwable t) {
                Log.w(TAG, "无障碍点击失败：" + wanted, t);
            } finally {
                if (root != null) root.recycle();
                latch.countDown();
            }
        });
        try {
            return latch.await(1800, TimeUnit.MILLISECONDS) && clicked.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public static boolean isConnected() {
        return instance != null;
    }

    /**
     * ADB-only Shizuku cannot write /dev/input/eventX (SELinux input_device).
     * Fall back to Accessibility multipoint gestures, which need no root and
     * support several simultaneous strokes in one gesture.
     *
     * Coordinates are the app's logical portrait touch space (1440x3200);
     * map them to the current display rotation.
     */
    public static boolean dispatchMultiTouch(float[] logicalXs, float[] logicalYs,
                                             int logicalWidth, int logicalHeight,
                                             long durationMs) {
        final VerificationAccessibilityService svc = instance;
        if (svc == null || logicalXs == null || logicalYs == null
                || logicalXs.length == 0 || logicalXs.length != logicalYs.length) return false;
        final int count = logicalXs.length;
        final float[] xs = logicalXs.clone();
        final float[] ys = logicalYs.clone();
        final AtomicBoolean dispatched = new AtomicBoolean(false);
        CountDownLatch latch = new CountDownLatch(1);
        svc.main.post(() -> {
            try {
                WindowManager wm = (WindowManager) svc.getSystemService(WINDOW_SERVICE);
                Display display = wm == null ? null : wm.getDefaultDisplay();
                DisplayMetrics dm = new DisplayMetrics();
                if (display != null) display.getRealMetrics(dm);
                else dm = svc.getResources().getDisplayMetrics();
                int rotation = display == null ? Surface.ROTATION_0 : display.getRotation();
                boolean landscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270;
                int longSide = Math.max(dm.widthPixels, dm.heightPixels);
                int shortSide = Math.min(dm.widthPixels, dm.heightPixels);
                int sw = landscape ? longSide : shortSide;
                int sh = landscape ? shortSide : longSide;
                if (sw <= 0 || sh <= 0) sw = 1440; sh = 3200;
                GestureDescription.Builder builder = new GestureDescription.Builder();
                int added = 0;
                for (int i = 0; i < count; i++) {
                    float lx = Math.max(0f, Math.min(logicalWidth - 1f, xs[i]));
                    float ly = Math.max(0f, Math.min(logicalHeight - 1f, ys[i]));
                    float sx, sy;
                    if (rotation == Surface.ROTATION_90) {
                        sx = ly / logicalHeight * sw;
                        sy = (logicalWidth - lx) / logicalWidth * sh;
                    } else if (rotation == Surface.ROTATION_270) {
                        sx = (logicalHeight - ly) / logicalHeight * sw;
                        sy = lx / logicalWidth * sh;
                    } else {
                        sx = lx / logicalWidth * sw;
                        sy = ly / logicalHeight * sh;
                    }
                    sx = Math.max(0f, Math.min(sw - 1f, sx));
                    sy = Math.max(0f, Math.min(sh - 1f, sy));
                    Path path = new Path();
                    path.moveTo(sx, sy);
                    path.lineTo(sx + 1f, sy);
                    builder.addStroke(new GestureDescription.StrokeDescription(
                            path, 0, Math.max(1L, durationMs)));
                    added++;
                }
                if (added > 0) {
                    boolean ok = svc.dispatchGesture(builder.build(), null, null);
                    dispatched.set(ok);
                    Log.i(TAG, "dispatchMultiTouch strokes=" + added
                            + " max=" + GestureDescription.getMaxStrokeCount() + " ok=" + ok);
                }
            } catch (Throwable t) {
                Log.w(TAG, "无障碍多点手势发送失败", t);
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(400, TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return dispatched.get();
    }

    private static void collectVisible(AccessibilityNodeInfo node, StringBuilder out, int depth) {
        if (node == null || depth > 24 || out.length() > 50000) return;
        if (node.isVisibleToUser()) {
            CharSequence text = node.getText();
            CharSequence desc = node.getContentDescription();
            if (text != null && text.length() > 0) out.append(text).append('\n');
            if (desc != null && desc.length() > 0) out.append(desc).append('\n');
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collectVisible(child, out, depth + 1);
                child.recycle();
            }
        }
    }

    private static boolean findAndClick(AccessibilityNodeInfo node, String wanted, int depth) {
        if (node == null || depth > 24) return false;
        if (node.isVisibleToUser()) {
            CharSequence text = node.getText();
            CharSequence desc = node.getContentDescription();
            String value = (text == null ? "" : text.toString()) + " " +
                    (desc == null ? "" : desc.toString());
            if (value.contains(wanted)) {
                AccessibilityNodeInfo target = AccessibilityNodeInfo.obtain(node);
                for (int up = 0; target != null && up < 8; up++) {
                    if (target.isClickable() &&
                            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        target.recycle();
                        return true;
                    }
                    AccessibilityNodeInfo parent = target.getParent();
                    target.recycle();
                    target = parent;
                }
                if (target != null) target.recycle();
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                boolean ok = findAndClick(child, wanted, depth + 1);
                child.recycle();
                if (ok) return true;
            }
        }
        return false;
    }
}
