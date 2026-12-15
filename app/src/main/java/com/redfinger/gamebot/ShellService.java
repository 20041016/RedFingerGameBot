package com.redfinger.gamebot;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.util.SparseArray;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Shizuku UserService implementation. This object is instantiated inside the
 * Shizuku-hosted process, which runs as shell (uid 2000) or root (uid 0).
 * All ProcessBuilder calls here therefore inherit that elevated identity.
 */
public class ShellService extends IShellService.Stub {
    private static final String TAG = "RFG-ShellService";
    /** Kill a read stream if nobody drains its pipe for this long. */
    private static final long STALL_TIMEOUT_NS = 3_000_000_000L;
    private final List<Process> processes = new ArrayList<>();
    private final SparseArray<Process> streams = new SparseArray<>();
    private final SparseArray<AtomicLong> lastWrites = new SparseArray<>();
    private final AtomicInteger nextStreamId = new AtomicInteger(1);

    @Override public String exec(String command) {
        Process process = null;
        try {
            process = new ProcessBuilder("/system/bin/sh", "-c", command)
                    .redirectErrorStream(true).start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            InputStream in = process.getInputStream();
            int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            int code = process.waitFor();
            String result = out.toString("UTF-8");
            return "exit=" + code + "\n" + result;
        } catch (Throwable t) {
            return "error=" + t;
        } finally {
            if (process != null) {
                synchronized (processes) { processes.remove(process); }
                process.destroy();
            }
        }
    }

    @Override public int getUid() {
        return android.os.Process.myUid();
    }

    /**
     * Start a long-running command and return a tracked pipe to its stdin.
     * The app must call stopStream(id) when it closes the returned pipe.
     */
    @Override public Bundle openWriteStreamTracked(String command) {
        try {
            final Process process = new ProcessBuilder("/system/bin/sh", "-c", command).start();
            final int id = nextStreamId.getAndIncrement();
            synchronized (this) { streams.put(id, process); }
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            final ParcelFileDescriptor writeSide = pipe[1];
            final ParcelFileDescriptor readSide = pipe[0];
            final InputStream src = new ParcelFileDescriptor.AutoCloseInputStream(readSide);
            final OutputStream dst = process.getOutputStream();
            Thread pump = new Thread(() -> {
                byte[] buf = new byte[65536];
                int n;
                try {
                    while ((n = src.read(buf)) >= 0) { dst.write(buf, 0, n); dst.flush(); }
                } catch (IOException ignored) {
                } finally {
                    try { dst.close(); } catch (IOException ignored) {}
                    stopStream(id);
                }
            }, "rfg-shell-write-pump-" + id);
            pump.setDaemon(true);
            pump.start();
            Bundle result = new Bundle();
            result.putParcelable("pfd", writeSide);
            result.putInt("id", id);
            return result;
        } catch (Throwable t) {
            Log.e(TAG, "openWriteStreamTracked failed", t);
            return null;
        }
    }

    /**
     * Start a long-running command and return a tracked pipe to its stdout.
     * This is critical for screenrecord: closing the pipe without killing the
     * process leaves screenrecord blocked in pipe_write and freezes the screen.
     */
    @Override public Bundle openReadStreamTracked(String command) {
        try {
            final Process process = new ProcessBuilder("/system/bin/sh", "-c", command).start();
            final int id = nextStreamId.getAndIncrement();
            final AtomicLong lastWrite = new AtomicLong(System.nanoTime());
            synchronized (this) {
                streams.put(id, process);
                lastWrites.put(id, lastWrite);
            }
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            final ParcelFileDescriptor readSide = pipe[0];
            final ParcelFileDescriptor writeSide = pipe[1];
            final InputStream src = process.getInputStream();
            final OutputStream dst = new ParcelFileDescriptor.AutoCloseOutputStream(writeSide);
            Thread pump = new Thread(() -> {
                byte[] buf = new byte[65536];
                int n;
                try {
                    while ((n = src.read(buf)) >= 0) {
                        dst.write(buf, 0, n);
                        dst.flush();
                        lastWrite.set(System.nanoTime());
                    }
                } catch (IOException ignored) {
                } finally {
                    try { dst.close(); } catch (IOException ignored) {}
                    stopStream(id);
                }
            }, "rfg-shell-read-pump-" + id);
            pump.setDaemon(true);
            pump.start();
            // Only continuous producers need this. getevent is idle until a real touch.
            if (command.contains("screenrecord")) {
                Thread watchdog = new Thread(() -> {
                    while (true) {
                        try { Thread.sleep(1000); } catch (InterruptedException ignored) { return; }
                        synchronized (this) { if (streams.get(id) == null) return; }
                        if (System.nanoTime() - lastWrite.get() > STALL_TIMEOUT_NS) {
                            Log.w(TAG, "read stream " + id + " stalled; killing process: " + command);
                            stopStream(id);
                            return;
                        }
                    }
                }, "rfg-stream-watchdog-" + id);
                watchdog.setDaemon(true);
                watchdog.start();
            }
            Bundle result = new Bundle();
            result.putParcelable("pfd", readSide);
            result.putInt("id", id);
            return result;
        } catch (Throwable t) {
            Log.e(TAG, "openReadStreamTracked failed", t);
            return null;
        }
    }

    /** Legacy methods kept for old callers; prefer the tracked variants. */
    @Override public ParcelFileDescriptor openReadStream(String command) {
        Bundle bundle = openReadStreamTracked(command);
        return bundle == null ? null : bundle.getParcelable("pfd");
    }

    /** Legacy methods kept for old callers; prefer the tracked variants. */
    @Override public ParcelFileDescriptor openWriteStream(String command) {
        Bundle bundle = openWriteStreamTracked(command);
        return bundle == null ? null : bundle.getParcelable("pfd");
    }

    /**
     * Open /dev/input/eventX directly in this privileged process. Returns null
     * when SELinux/DAC rejects it so the caller can try its sendevent fallback.
     */
    @Override public ParcelFileDescriptor openWriteDevice(String path) {
        try {
            return ParcelFileDescriptor.open(new File(path), ParcelFileDescriptor.MODE_WRITE_ONLY);
        } catch (Throwable t) {
            Log.e(TAG, "openWriteDevice failed: " + path, t);
            return null;
        }
    }

    /** Kill the process belonging to one stream instead of all streams. */
    @Override public void stopStream(int id) {
        Process process;
        synchronized (this) {
            process = streams.get(id);
            streams.remove(id);
            lastWrites.remove(id);
        }
        if (process != null) {
            process.destroy();
            synchronized (processes) { processes.remove(process); }
            Log.i(TAG, "stopStream(" + id + ") destroyed process");
        }
    }

    @Override public void stopAll() {
        synchronized (this) {
            for (int i = 0; i < streams.size(); i++) {
                Process p = streams.valueAt(i);
                if (p != null) p.destroy();
            }
            streams.clear();
            lastWrites.clear();
        }
        synchronized (processes) {
            for (Process p : processes) p.destroy();
            processes.clear();
        }
    }
}
