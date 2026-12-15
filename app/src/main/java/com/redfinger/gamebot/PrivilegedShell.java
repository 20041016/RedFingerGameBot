package com.redfinger.gamebot;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Log;

import java.io.File;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

/**
 * Unified privileged command channel.
 *
 * Mode ROOT: executes via `su -c` directly in the app process (original behavior,
 *            zero regression for rooted users).
 * Mode SHIZUKU: binds an AIDL {@link IShellService} hosted by Shizuku, whose
 *            process runs as shell (uid 2000) or root (uid 0). Covers screencap,
 *            input tap/swipe, screenrecord and settings on non-root devices.
 *
 * Callers must call {@link #connect()} on a worker thread and {@link #close()}
 * when done. All execute methods are safe to call from the worker thread only.
 */
public final class PrivilegedShell {
    private static final String TAG = "RFG-Shell";

    public static final int MODE_ROOT = 1;
    public static final int MODE_SHIZUKU = 2;
    /** Bump when the AIDL interface changes so a stale service is not reused. */
    private static final int SERVICE_VERSION = 3;

    private final Context appContext;
    private final String suPath;
    private int mode = 0;                 // 0 = not connected
    private IShellService shellService;
    private ServiceConnection connection;
    private volatile boolean bound;

    public PrivilegedShell(Context context) {
        appContext = context.getApplicationContext();
        suPath = resolveSuPath();
    }

    private static String resolveSuPath() {
        String[] candidates = {"/data/.mci/su", "/system/xbin/su", "/system/bin/su"};
        for (String c : candidates) {
            File f = new File(c);
            if (f.exists() && f.canExecute()) return c;
        }
        return "su";
    }

    /** True when su grants uid 0 to this app. Does not throw. */
    public static boolean rootAvailable(Context context) {
        try {
            String[] candidates = {"/data/.mci/su", "/system/xbin/su", "/system/bin/su", "su"};
            String su = "su";
            for (String c : candidates) {
                if ("su".equals(c)) break;
                File f = new File(c);
                if (f.exists() && f.canExecute()) { su = c; break; }
            }
            Process p = new ProcessBuilder(su, "-c", "id").redirectErrorStream(true).start();
            byte[] buf = new byte[2048];
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            int n;
            while ((n = p.getInputStream().read(buf)) >= 0) out.write(buf, 0, n);
            p.waitFor();
            String s = out.toString("UTF-8");
            return s.contains("uid=0");
        } catch (Throwable t) {
            return false;
        }
    }

    /** True when the Shizuku binder is alive and this app has been granted access. */
    public static boolean shizukuAvailable() {
        try {
            if (Shizuku.isPreV11()) return false;
            if (!Shizuku.pingBinder()) return false;
            return Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Request Shizuku permission if needed. Returns true if already granted. */
    public static boolean ensureShizukuPermission(int requestCode) {
        try {
            if (Shizuku.isPreV11() || !Shizuku.pingBinder()) return false;
            if (Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED)
                return true;
            Shizuku.requestPermission(requestCode);
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Connect to the best available channel. Prefers root. Blocks up to 6s waiting
     * for the Shizuku service binding. Returns the active mode constant.
     */
    public int connect(int preferredMode) throws Exception {
        if (preferredMode == MODE_ROOT && rootAvailable(appContext)) {
            mode = MODE_ROOT;
            Log.i(TAG, "Using ROOT channel");
            return mode;
        }
        if (!shizukuAvailable())
            throw new IllegalStateException("既没有可用的 Root，也没有已授权的 Shizuku");
        mode = MODE_SHIZUKU;
        bindShellService();
        Log.i(TAG, "Using SHIZUKU channel");
        return mode;
    }

    private void bindShellService() throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        ComponentName cn = new ComponentName(appContext, ShellService.class);
        Shizuku.UserServiceArgs args = new Shizuku.UserServiceArgs(cn)
                .daemon(false)
                .processNameSuffix("shell")
                .version(SERVICE_VERSION);
        connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder service) {
                shellService = IShellService.Stub.asInterface(service);
                bound = true;
                latch.countDown();
            }
            @Override public void onServiceDisconnected(ComponentName name) {
                bound = false;
                shellService = null;
            }
        };
        Shizuku.bindUserService(args, connection);
        if (!latch.await(6, TimeUnit.SECONDS) || shellService == null)
            throw new IllegalStateException("Shizuku UserService 绑定超时");
    }

    public int getMode() { return mode; }

    /** UID of the Shizuku UserService (0 = root, 2000 = ADB shell). */
    public int getRemoteUid() {
        if (mode == MODE_ROOT) return 0;
        if (mode == MODE_SHIZUKU && shellService != null) {
            try { return shellService.getUid(); }
            catch (Exception ignored) { return -1; }
        }
        return -1;
    }

    /** Runs a command, returns combined output. Includes "exit=<code>" prefix. */
    public String exec(String command) throws Exception {
        if (mode == MODE_ROOT) {
            Process process = new ProcessBuilder(suPath, "-c", command)
                    .redirectErrorStream(true).start();
            byte[] buf = new byte[4096];
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            int n;
            while ((n = process.getInputStream().read(buf)) >= 0) out.write(buf, 0, n);
            int code = process.waitFor();
            return "exit=" + code + "\n" + out.toString("UTF-8");
        }
        if (mode == MODE_SHIZUKU && shellService != null)
            return shellService.exec(command);
        throw new IllegalStateException("特权通道未连接");
    }

    /** Require success (exit 0); throws with output on failure. */
    public String execChecked(String command) throws Exception {
        String out = exec(command);
        if (!out.startsWith("exit=0"))
            throw new IllegalStateException("命令失败: " + command + " -> " + out);
        return out;
    }

    /**
     * Start an interactive shell process (no -c) whose stdin/stdout are wired to
     * the privileged identity. Used by RootTouchController for its persistent
     * sendevent shell. In Shizuku mode this opens a bidirectional stream via the
     * UserService; the returned Process-like wrapper is abstracted as streams.
     */
    public Process newShellProcess() throws Exception {
        if (mode == MODE_ROOT) {
            return new ProcessBuilder(suPath).redirectErrorStream(true).start();
        }
        throw new IllegalStateException("newShellProcess 仅支持 ROOT 模式；触控流请用 openWriteStream");
    }

    /** Start a process, return a stream to write input into its stdin. */
    public OutputStream openWriteStream(String command) throws Exception {
        if (mode == MODE_ROOT) {
            Process p = new ProcessBuilder(suPath, "-c", command).start();
            return p.getOutputStream();
        }
        if (mode == MODE_SHIZUKU && shellService != null) {
            Bundle bundle = shellService.openWriteStreamTracked(command);
            if (bundle == null) throw new IllegalStateException("无法打开 shell 写入流");
            ParcelFileDescriptor pfd = bundle.getParcelable("pfd");
            if (pfd == null) throw new IllegalStateException("无法打开 shell 写入流（无管道）");
            return new TrackedOutputStream(
                    new android.os.ParcelFileDescriptor.AutoCloseOutputStream(pfd),
                    bundle.getInt("id"));
        }
        throw new IllegalStateException("特权通道未连接");
    }

    /**
     * Open an input device node for direct binary writes. In Shizuku mode the
     * node is opened inside the UserService process, so failures are reported
     * immediately instead of silently vanishing behind a `cat` pipe.
     */
    public OutputStream openEventWriter(String path) throws Exception {
        if (mode == MODE_ROOT) {
            return openWriteStream("exec cat > " + path);
        }
        if (mode == MODE_SHIZUKU && shellService != null) {
            ParcelFileDescriptor pfd = shellService.openWriteDevice(path);
            if (pfd == null) throw new IllegalStateException(
                    "Shizuku 进程无权打开触摸设备：" + path);
            return new android.os.ParcelFileDescriptor.AutoCloseOutputStream(pfd);
        }
        throw new IllegalStateException("特权通道未连接");
    }

    /** Start a process, return a stream to read its stdout. */
    public InputStream openReadStream(String command) throws Exception {
        if (mode == MODE_ROOT) {
            Process p = new ProcessBuilder(suPath, "-c", command).start();
            return p.getInputStream();
        }
        if (mode == MODE_SHIZUKU && shellService != null) {
            Bundle bundle = shellService.openReadStreamTracked(command);
            if (bundle == null) throw new IllegalStateException("无法打开 shell 读取流");
            ParcelFileDescriptor pfd = bundle.getParcelable("pfd");
            if (pfd == null) throw new IllegalStateException("无法打开 shell 读取流（无管道）");
            return new TrackedInputStream(
                    new android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd),
                    bundle.getInt("id"));
        }
        throw new IllegalStateException("特权通道未连接");
    }

    /**
     * Closing the pipe is not enough in Shizuku mode: screenrecord would stay
     * blocked writing to a pipe nobody reads and freeze the whole screen.
     * These wrappers also tell the UserService to destroy the owner process.
     */
    private final class TrackedInputStream extends FilterInputStream {
        private final int streamId;
        TrackedInputStream(InputStream in, int streamId) { super(in); this.streamId = streamId; }
        @Override public void close() throws IOException {
            try { super.close(); } finally { stopStreamQuietly(streamId); }
        }
    }

    private final class TrackedOutputStream extends FilterOutputStream {
        private final int streamId;
        TrackedOutputStream(OutputStream out, int streamId) { super(out); this.streamId = streamId; }
        @Override public void close() throws IOException {
            try { super.close(); } finally { stopStreamQuietly(streamId); }
        }
    }

    private void stopStreamQuietly(int id) {
        if (shellService == null) return;
        try { shellService.stopStream(id); }
        catch (RemoteException ignored) {}
    }

    public void close() {
        try {
            if (shellService != null) shellService.stopAll();
        } catch (RemoteException ignored) {}
        try {
            if (connection != null) Shizuku.unbindUserService(
                    new Shizuku.UserServiceArgs(new ComponentName(appContext, ShellService.class))
                            .processNameSuffix("shell").version(SERVICE_VERSION),
                    connection, true);
        } catch (Throwable ignored) {}
        shellService = null;
        bound = false;
        connection = null;
    }
}
