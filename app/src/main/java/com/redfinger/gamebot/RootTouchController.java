package com.redfinger.gamebot;

import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Type-B multitouch injector. Works with either privileged channel:
 *  - ROOT: persistent `su` shell drives sendevent / binary `cat > /dev/input/eventX`.
 *  - SHIZUKU: the same commands run in Shizuku's shell process; requires that the
 *    touch event node is writable by shell (some devices expose it as 0666).
 *
 * Fast path (default): a persistent `cat > /dev/input/eventX` process receives
 * ready-made binary input_event structs, so a whole press/release is ONE write()
 * the kernel applies at once (same idea as Auto.js RootAutomator). The text
 * `sendevent` path is the automatic fallback.
 */
public final class RootTouchController implements AutoCloseable {
    private static final String TAG = "RFG-Touch";
    private static final int EV_SYN = 0, EV_KEY = 1, EV_ABS = 3;
    private static final int SYN_REPORT = 0, BTN_TOOL_FINGER = 325, BTN_TOUCH = 330;
    private static final int ABS_MT_SLOT = 0x2f;
    private static final int ABS_MT_POSITION_X = 0x35, ABS_MT_POSITION_Y = 0x36;
    private static final int ABS_MT_TRACKING_ID = 0x39;
    private static final Pattern DEVICE = Pattern.compile("add device \\d+: (\\S+)");
    private static final Pattern ABS_LINE = Pattern.compile(
            "(0035|0036|002f|0039|ABS_MT_POSITION_X|ABS_MT_POSITION_Y|ABS_MT_SLOT|ABS_MT_TRACKING_ID)\\s*:\\s*value\\s+(-?\\d+),\\s*min\\s+(-?\\d+),\\s*max\\s+(-?\\d+)",
            Pattern.CASE_INSENSITIVE);

    private final PrivilegedShell shell;
    private final int logicalWidth, logicalHeight;
    private String eventPath;
    private int minX, maxX, minY, maxY, maxSlot = 9;
    private Process shellProcess;          // ROOT only: interactive su shell
    private OutputStream shellIn;
    private boolean shellUsable;
    private int nextTrackingId = 100;
    private final int[] trackingIds = new int[10];
    private final int[] pendingTrackingIds = new int[10];
    private OutputStream fastOut;
    private boolean fastAlive;
    private int eventSize = 24;
    private int writeLogCount;
    private boolean gestureMode;
    private long lastGestureAt;
    private static final long GESTURE_DURATION_MS = 70;
    private static final long GESTURE_INTERVAL_MS = 80;
    private static volatile boolean fastDisabled;
    /** Debug-only: force the ADB-mode Accessibility gesture path even on root. */
    private static volatile boolean forceGestureMode;
    public static void setForceGestureMode(boolean value) { forceGestureMode = value; }

    public RootTouchController(PrivilegedShell shell, int logicalWidth, int logicalHeight) {
        this.shell = shell;
        this.logicalWidth = logicalWidth;
        this.logicalHeight = logicalHeight;
        for (int i = 0; i < trackingIds.length; i++) trackingIds[i] = -1;
    }

    public synchronized String initialize() throws Exception {
        if (shell.getMode() == PrivilegedShell.MODE_SHIZUKU) {
            int uid = shell.getRemoteUid();
            if (uid != 0) {
                // ADB-only Shizuku (uid 2000) cannot write /dev/input/eventX.
                // Do not even depend on getevent permissions: go straight to
                // Accessibility gestures, which work with no root at all.
                Log.i(TAG, "ADB-only Shizuku uid=" + uid + "，启用无障碍多点手势");
                if (enableGestureMode()) {
                    shellUsable = true;
                    return "无障碍多点触控(ADB模式)";
                }
                Log.w(TAG, "无障碍手势不可用，继续尝试设备节点直写");
            }
        }
        String listing = run("getevent -lp");
        parseDevice(listing);
        // Open an interactive privileged shell for the sendevent fallback.
        if (shell.getMode() == PrivilegedShell.MODE_ROOT) {
            shellProcess = shell.newShellProcess();
            shellIn = shellProcess.getOutputStream();
            Thread drain = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(shellProcess.getInputStream()))) {
                    while (r.readLine() != null) { /* drain */ }
                } catch (Exception ignored) {}
            }, "rfg-root-touch-output");
            drain.setDaemon(true);
            drain.start();
        } else {
            shellIn = shell.openWriteStream("exec sh");
        }
        shellUsable = true;
        String mode = startFastWriter();
        if (!mode.startsWith("直写") && shell.getMode() == PrivilegedShell.MODE_SHIZUKU) {
            if (enableGestureMode()) mode = "无障碍多点触控(ADB模式)";
        }
        if (!mode.startsWith("直写") && !mode.startsWith("无障碍")
                && shell.getMode() == PrivilegedShell.MODE_SHIZUKU) {
            throw new IllegalStateException(
                    "ADB 模式触控不可用：请到系统设置→无障碍中手动开启“小埋”");
        }
        return eventPath + " X[" + minX + "," + maxX + "] Y[" + minY + "," + maxY + "] slots=" + (maxSlot + 1)
                + " 模式=" + mode;
    }

    /** Open the direct binary writer and self-test it with a harmless all-zero SYN event. */
    private String startFastWriter() {
        if (forceGestureMode) return "sendevent(强制测试手势回退)";
        if (fastDisabled) return "sendevent(直写曾失败，已回退)";
        // Probe with a real sendevent: on ADB-only Shizuku the node may look
        // writable by mode bits but SELinux still denies opening input_device.
        try {
            String probe = shell.exec("sendevent " + eventPath + " 0 0 0");
            if (!probe.startsWith("exit=0")) return "sendevent(设备节点不可写)";
        } catch (Exception e) {
            return "sendevent(设备节点不可写)";
        }
        boolean first64 = false;
        try { first64 = run("getprop ro.product.cpu.abilist64").trim().length() > 0; }
        catch (Exception ignored) {}
        int[] sizes = first64 ? new int[]{24, 16} : new int[]{16, 24};
        for (int size : sizes) {
            try {
                OutputStream out = shell.openWriteStream("exec cat > " + eventPath);
                if (out == null) throw new IllegalStateException("无法打开触摸写入流");
                out.write(new byte[size]);          // zero struct == EV_SYN / SYN_REPORT / 0
                out.flush();
                fastOut = out;
                fastAlive = true;
                eventSize = size;
                Log.i(TAG, "Direct event writer ready: " + eventPath + " size=" + size
                        + " mode=" + shell.getMode());
                return "直写" + size + "B";
            } catch (Exception e) {
                Log.w(TAG, "直写触控自检失败(size=" + size + ")", e);
            }
        }
        return "sendevent(直写不可用)";
    }

    /**
     * ADB-only fallback: enable our AccessibilityService via Shizuku shell and
     * use multipoint gestures. No root and no /dev/input write permission needed.
     */
    private boolean enableGestureMode() {
        try {
            String component = "com.redfinger.gamebot/.VerificationAccessibilityService";
            String script = "component=" + component + "; " +
                    "current=$(settings get secure enabled_accessibility_services 2>/dev/null); " +
                    "case \":$current:\" in *\":$component:\"*) ;; " +
                    "*) if [ -n \"$current\" ] && [ \"$current\" != \"null\" ]; then current=\"$current:$component\"; else current=\"$component\"; fi; " +
                    "settings put secure enabled_accessibility_services \"$current\" || exit 21;; esac; " +
                    "settings put secure accessibility_enabled 1";
            String result = shell.exec(script);
            if (!result.startsWith("exit=0")) {
                Log.w(TAG, "启用无障碍手势失败：" + result);
                return false;
            }
            for (int i = 0; i < 24; i++) {
                if (VerificationAccessibilityService.isConnected()) {
                    gestureMode = true;
                    Log.i(TAG, "ADB 模式：改用无障碍多点手势");
                    return true;
                }
                Thread.sleep(250);
            }
            Log.w(TAG, "已写入无障碍服务，但服务未在 6 秒内连接");
            return false;
        } catch (Exception e) {
            Log.w(TAG, "启用无障碍多点手势异常", e);
            return false;
        }
    }

    /** One SYN-terminated group of events, encoded for whichever writer is active. */
    private final class Batch {
        final ByteBuffer bin = fastOut != null
                ? ByteBuffer.allocate(eventSize * 48).order(ByteOrder.nativeOrder()) : null;
        final StringBuilder text = fastOut == null ? new StringBuilder(192) : null;

        void add(int type, int code, int value) {
            if (bin != null) {
                bin.position(bin.position() + eventSize - 8);
                bin.putShort((short) type);
                bin.putShort((short) code);
                bin.putInt(value);
            } else {
                text.append("sendevent ").append(eventPath).append(' ').append(type).append(' ')
                        .append(code).append(' ').append(value).append('\n');
            }
        }

        int size() { return bin != null ? bin.position() : text.length(); }
    }

    private void parseDevice(String listing) {
        String current = null;
        boolean hasX = false, hasY = false, hasSlot = false, hasTracking = false;
        int lx = 0, hx = 0, ly = 0, hy = 0, slots = 9;
        String[] lines = listing.split("\\r?\\n");
        for (String line : lines) {
            Matcher dm = DEVICE.matcher(line.trim());
            if (dm.find()) {
                if (current != null && hasX && hasY && hasSlot && hasTracking && slots >= 5) {
                    eventPath = current; minX = lx; maxX = hx; minY = ly; maxY = hy; maxSlot = slots;
                    return;
                }
                current = dm.group(1);
                hasX = hasY = hasSlot = hasTracking = false;
                continue;
            }
            Matcher am = ABS_LINE.matcher(line.trim());
            if (!am.find()) continue;
            String code = am.group(1).toUpperCase(Locale.ROOT);
            int min = Integer.parseInt(am.group(3)), max = Integer.parseInt(am.group(4));
            if ("0035".equals(code) || "ABS_MT_POSITION_X".equals(code)) { hasX = true; lx = min; hx = max; }
            else if ("0036".equals(code) || "ABS_MT_POSITION_Y".equals(code)) { hasY = true; ly = min; hy = max; }
            else if ("002F".equals(code) || "ABS_MT_SLOT".equals(code)) { hasSlot = true; slots = Math.max(0, max); }
            else if ("0039".equals(code) || "ABS_MT_TRACKING_ID".equals(code)) hasTracking = true;
        }
        if (current != null && hasX && hasY && hasSlot && hasTracking && slots >= 5) {
            eventPath = current; minX = lx; maxX = hx; minY = ly; maxY = hy; maxSlot = slots; return;
        }
        String preview = listing == null ? "(getevent 无输出)" : listing.trim();
        if (preview.length() > 1800) preview = preview.substring(0, 1800) + "\n...(已截断)";
        throw new IllegalStateException("未找到支持 Type-B 多点触控的设备节点。\n输出片段：\n" + preview);
    }

    public synchronized void down(int x, int y, int pointerId) throws Exception {
        ensureReady(pointerId);
        int rawX = scale(x, logicalWidth, minX, maxX);
        int rawY = scale(y, logicalHeight, minY, maxY);
        boolean firstFinger = activeCount() == 0 && trackingIds[pointerId] < 0;
        if (trackingIds[pointerId] < 0) {
            trackingIds[pointerId] = nextTrackingId;
            nextTrackingId = nextTrackingId >= 65535 ? 1 : nextTrackingId + 1;
        }
        Batch batch = new Batch();
        appendAbs(batch, ABS_MT_SLOT, pointerId);
        appendAbs(batch, ABS_MT_TRACKING_ID, trackingIds[pointerId]);
        appendAbs(batch, ABS_MT_POSITION_X, rawX);
        appendAbs(batch, ABS_MT_POSITION_Y, rawY);
        if (firstFinger) {
            appendKey(batch, BTN_TOUCH, 1);
            appendKey(batch, BTN_TOOL_FINGER, 1);
        }
        appendSync(batch);
        writeBatch(batch);
    }

    public synchronized void up(int pointerId) throws Exception {
        ensureReady(pointerId);
        if (trackingIds[pointerId] < 0) return;
        Batch batch = new Batch();
        appendAbs(batch, ABS_MT_SLOT, pointerId);
        appendAbs(batch, ABS_MT_TRACKING_ID, -1);
        if (activeCount() == 1) {
            appendKey(batch, BTN_TOUCH, 0);
            appendKey(batch, BTN_TOOL_FINGER, 0);
        }
        appendSync(batch);
        writeBatch(batch);
        trackingIds[pointerId] = -1;
    }

    public synchronized long updateTouches(int[] states, int[] xs, int[] ys) throws Exception {
        if (states == null || xs == null || ys == null ||
                states.length != xs.length || states.length != ys.length || states.length > 6) {
            throw new IllegalArgumentException("批量触控参数长度无效");
        }
        for (int i = 0; i < states.length; i++) {
            ensureReady(i);
            if (states[i] != 0 && states[i] != 1)
                throw new IllegalArgumentException("触点状态必须为 0 或 1");
        }
        if (gestureMode) return dispatchGestureTouches(states, xs, ys);

        long started = android.os.SystemClock.elapsedRealtimeNanos();
        int before = activeCount();
        int after = 0;
        for (int i = 0; i < states.length; i++) {
            boolean active = trackingIds[i] >= 0;
            if (states[i] == 1) after++;
            if (states[i] == 1 && !active) {
                int id = nextTrackingId;
                nextTrackingId = nextTrackingId >= 65535 ? 1 : nextTrackingId + 1;
                pendingTrackingIds[i] = id;
            } else {
                pendingTrackingIds[i] = active ? trackingIds[i] : -1;
            }
        }

        Batch batch = new Batch();
        if (before == 0 && after > 0) {
            appendKey(batch, BTN_TOUCH, 1);
            appendKey(batch, BTN_TOOL_FINGER, 1);
        }
        for (int i = 0; i < states.length; i++) {
            boolean wasDown = trackingIds[i] >= 0;
            boolean wantDown = states[i] == 1;
            if (wantDown && !wasDown) {
                appendAbs(batch, ABS_MT_SLOT, i);
                appendAbs(batch, ABS_MT_TRACKING_ID, pendingTrackingIds[i]);
                appendAbs(batch, ABS_MT_POSITION_X, scale(xs[i], logicalWidth, minX, maxX));
                appendAbs(batch, ABS_MT_POSITION_Y, scale(ys[i], logicalHeight, minY, maxY));
            } else if (!wantDown && wasDown) {
                appendAbs(batch, ABS_MT_SLOT, i);
                appendAbs(batch, ABS_MT_TRACKING_ID, -1);
            }
        }
        if (before > 0 && after == 0) {
            appendKey(batch, BTN_TOUCH, 0);
            appendKey(batch, BTN_TOOL_FINGER, 0);
        }
        if (batch.size() > 0) {
            appendSync(batch);
            writeBatch(batch);
            for (int i = 0; i < states.length; i++) {
                trackingIds[i] = states[i] == 1 ? pendingTrackingIds[i] : -1;
            }
        }
        return (android.os.SystemClock.elapsedRealtimeNanos() - started) / 1_000_000L;
    }

    private long dispatchGestureTouches(int[] states, int[] xs, int[] ys) {
        long started = android.os.SystemClock.elapsedRealtimeNanos();
        long now = android.os.SystemClock.elapsedRealtime();
        int count = 0;
        for (int state : states) if (state == 1) count++;
        if (count > 0 && now - lastGestureAt >= GESTURE_INTERVAL_MS) {
            float[] activeXs = new float[count];
            float[] activeYs = new float[count];
            int at = 0;
            for (int i = 0; i < states.length; i++) {
                if (states[i] != 1) continue;
                activeXs[at] = xs[i];
                activeYs[at] = ys[i];
                at++;
            }
            if (VerificationAccessibilityService.dispatchMultiTouch(
                    activeXs, activeYs, logicalWidth, logicalHeight, GESTURE_DURATION_MS)) {
                lastGestureAt = now;
                if (writeLogCount < 8) {
                    writeLogCount++;
                    Log.i(TAG, "gestureBatch #" + writeLogCount + " fingers=" + count);
                }
            }
        }
        return (android.os.SystemClock.elapsedRealtimeNanos() - started) / 1_000_000L;
    }

    public synchronized void releaseAll() {
        if (shellIn == null) return;
        boolean hadTouches = activeCount() > 0;
        try {
            Batch batch = new Batch();
            for (int i = 0; i < trackingIds.length; i++) {
                if (trackingIds[i] >= 0) {
                    appendAbs(batch, ABS_MT_SLOT, i);
                    appendAbs(batch, ABS_MT_TRACKING_ID, -1);
                    trackingIds[i] = -1;
                }
            }
            if (hadTouches) {
                appendKey(batch, BTN_TOUCH, 0);
                appendKey(batch, BTN_TOOL_FINGER, 0);
                appendSync(batch);
            }
            if (batch.size() > 0) writeBatch(batch);
        } catch (Exception e) {
            Log.w(TAG, "释放触点失败", e);
        }
    }

    private int activeCount() {
        int count = 0;
        for (int trackingId : trackingIds) if (trackingId >= 0) count++;
        return count;
    }

    private int scale(int value, int logicalSize, int min, int max) {
        int clamped = Math.max(0, Math.min(logicalSize - 1, value));
        return min + Math.round((max - min) * (clamped / (float) Math.max(1, logicalSize - 1)));
    }

    private void ensureReady(int pointerId) {
        if (pointerId < 0 || pointerId > maxSlot || pointerId >= trackingIds.length)
            throw new IllegalArgumentException("触点 ID 超出设备支持范围：" + pointerId);
        if (gestureMode) return;
        if (!shellUsable || shellIn == null) throw new IllegalStateException("多点触控会话未初始化或已退出");
        if (fastOut != null && !fastAlive) {
            fastDisabled = true;
            throw new IllegalStateException("直写触控进程已退出，下次启动将回退到 sendevent");
        }
        if (pointerId < 0 || pointerId > maxSlot || pointerId >= trackingIds.length)
            throw new IllegalArgumentException("触点 ID 超出设备支持范围：" + pointerId);
    }

    private void appendAbs(Batch batch, int code, int value) { batch.add(EV_ABS, code, value); }
    private void appendKey(Batch batch, int code, int value) { batch.add(EV_KEY, code, value); }
    private void appendSync(Batch batch) { batch.add(EV_SYN, SYN_REPORT, 0); }

    private void writeBatch(Batch batch) throws Exception {
        if (batch.bin != null) {
            try {
                int bytes = batch.bin.position();
                fastOut.write(batch.bin.array(), 0, bytes);
                fastOut.flush();
                if (writeLogCount < 5) {
                    writeLogCount++;
                    Log.i(TAG, "writeBatch #" + writeLogCount + " bytes=" + bytes
                            + " eventSize=" + eventSize + " path=" + eventPath);
                }
            } catch (java.io.IOException e) {
                fastDisabled = true;
                fastAlive = false;
                throw new IllegalStateException("直写触控失败，下次启动将回退到 sendevent：" + e.getMessage(), e);
            }
            return;
        }
        shellIn.write(batch.text.toString().getBytes("UTF-8"));
        shellIn.flush();
    }

    private void write(String command) throws Exception {
        shellIn.write((command + "\n").getBytes("UTF-8"));
        shellIn.flush();
    }

    /** Execute a command through the unified privileged shell; strip the exit= prefix. */
    private String run(String command) throws Exception {
        String out = shell.exec(command);
        int nl = out.indexOf('\n');
        String body = nl >= 0 ? out.substring(nl + 1) : "";
        if (out.startsWith("exit=0")) return body;
        throw new IllegalStateException("命令失败: " + command + " -> " + out);
    }

    @Override public synchronized void close() {
        releaseAll();
        if (shellIn != null) try { shellIn.write("exit\n".getBytes("UTF-8")); shellIn.flush(); } catch (Exception ignored) {}
        if (fastOut != null) try { fastOut.close(); } catch (Exception ignored) {}
        if (shellProcess != null) shellProcess.destroy();
        fastOut = null;
        fastAlive = false;
        shellProcess = null;
        shellIn = null;
        shellUsable = false;
    }
}
