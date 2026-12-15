package com.redfinger.gamebot;

import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Shizuku UserService implementation. This object is instantiated inside the
 * Shizuku-hosted process, which runs as shell (uid 2000) or root (uid 0).
 * All ProcessBuilder calls here therefore inherit that elevated identity.
 */
public class ShellService extends IShellService.Stub {
    private static final String TAG = "RFG-ShellService";
    private final List<Process> processes = new ArrayList<>();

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
     * Start a long-running command and pipe its stdout to the app via a ParcelFileDescriptor.
     * A pump thread copies the process stdout into the pipe's write end.
     */
    @Override public ParcelFileDescriptor openReadStream(String command) {
        try {
            final Process process = new ProcessBuilder("/system/bin/sh", "-c", command).start();
            synchronized (processes) { processes.add(process); }
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            final ParcelFileDescriptor readSide = pipe[0];
            final ParcelFileDescriptor writeSide = pipe[1];
            final InputStream src = process.getInputStream();
            final OutputStream dst = new ParcelFileDescriptor.AutoCloseOutputStream(writeSide);
            Thread pump = new Thread(() -> {
                byte[] buf = new byte[65536];
                int n;
                try {
                    while ((n = src.read(buf)) >= 0) { dst.write(buf, 0, n); dst.flush(); }
                } catch (IOException ignored) {
                } finally {
                    try { dst.close(); } catch (IOException ignored) {}
                }
            }, "rfg-shell-read-pump");
            pump.setDaemon(true);
            pump.start();
            return readSide;
        } catch (Throwable t) {
            Log.e(TAG, "openReadStream failed", t);
            return null;
        }
    }

    /**
     * Start a long-running command and pipe app-written data into its stdin.
     * A pump thread copies from the pipe's read end into the process stdin.
     */
    @Override public ParcelFileDescriptor openWriteStream(String command) {
        try {
            final Process process = new ProcessBuilder("/system/bin/sh", "-c", command).start();
            synchronized (processes) { processes.add(process); }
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
                }
            }, "rfg-shell-write-pump");
            pump.setDaemon(true);
            pump.start();
            return writeSide;
        } catch (Throwable t) {
            Log.e(TAG, "openWriteStream failed", t);
            return null;
        }
    }

    @Override public void stopAll() {
        synchronized (processes) {
            for (Process p : processes) p.destroy();
            processes.clear();
        }
    }
}
