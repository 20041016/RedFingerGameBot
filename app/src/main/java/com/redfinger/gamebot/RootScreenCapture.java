package com.redfinger.gamebot;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.InputStream;

/**
 * Fast path: AOSP screenrecord raw-frames pipe.
 * Fallback: repeated screencap -> Bitmap, used when this device's screenrecord
 * produces no frames (which previously froze the whole screen).
 */
final class RootScreenCapture implements AutoCloseable {
    private static final String TAG = "RFG-ScreenCapture";
    static final int STREAM_WIDTH = 960;
    static final int STREAM_HEIGHT = 432;
    static final float STREAM_SCALE = STREAM_WIDTH / 3200f;
    private static final int BYTES_PER_PIXEL = 3;
    private static final long MAX_FRAME_BYTES = 16L * 1024L * 1024L;
    private static final String FALLBACK_PNG = "/data/local/tmp/rfg_music_frame.png";

    private final PrivilegedShell shell;
    private InputStream rawStream;
    private BufferedInputStream stdout;
    private volatile String stderrTail = "";
    private byte[] frameBuffer;
    private int[] argbBuffer;
    private RawFrame frameHolder;
    private boolean screencapFallback;

    RootScreenCapture(PrivilegedShell shell) { this.shell = shell; }

    synchronized RawFrame captureRaw() throws Exception {
        ensureFrameBuffer();
        if (screencapFallback) return captureViaScreencap();
        ensureStream();
        try {
            readFully(stdout, frameBuffer);
            return frameHolder;
        } catch (Exception rawError) {
            Log.w(TAG, "raw frame stream failed, switching to screencap fallback: "
                    + rawError.getMessage());
            screencapFallback = true;
            close();
            return captureViaScreencap();
        }
    }

    private void ensureFrameBuffer() {
        long byteCount = (long) STREAM_WIDTH * STREAM_HEIGHT * BYTES_PER_PIXEL;
        if (byteCount > MAX_FRAME_BYTES) throw new IllegalStateException("原始视频帧尺寸超出安全限制");
        if (frameBuffer == null || frameBuffer.length != (int) byteCount) {
            frameBuffer = new byte[(int) byteCount];
            argbBuffer = new int[STREAM_WIDTH * STREAM_HEIGHT];
            frameHolder = new RawFrame(STREAM_WIDTH, STREAM_HEIGHT, frameBuffer);
        }
    }

    private void ensureStream() throws Exception {
        if (stdout != null) return;
        // Discard screenrecord stderr: an undrained stderr pipe can stall the process.
        String command = "exec screenrecord --output-format=raw-frames --size "
                + STREAM_WIDTH + "x" + STREAM_HEIGHT + " --time-limit 0 - 2>/dev/null";
        rawStream = shell.openReadStream(command);
        if (rawStream == null)
            throw new IllegalStateException("无法启动 screenrecord 原始帧流");
        stdout = new BufferedInputStream(rawStream, 512 * 1024);
        Log.i(TAG, "Started persistent raw RGB screen stream: " + STREAM_WIDTH + "x" + STREAM_HEIGHT);
    }

    private synchronized RawFrame captureViaScreencap() throws Exception {
        ensureFrameBuffer();
        shell.execChecked("screencap -p " + FALLBACK_PNG + " && chmod 644 " + FALLBACK_PNG);
        Bitmap source = BitmapFactory.decodeFile(FALLBACK_PNG);
        if (source == null) throw new IllegalStateException("screencap 回退截图解码失败");
        Bitmap scaled = source;
        try {
            if (source.getWidth() != STREAM_WIDTH || source.getHeight() != STREAM_HEIGHT) {
                scaled = Bitmap.createScaledBitmap(source, STREAM_WIDTH, STREAM_HEIGHT, true);
            }
            scaled.getPixels(argbBuffer, 0, STREAM_WIDTH, 0, 0, STREAM_WIDTH, STREAM_HEIGHT);
            for (int i = 0; i < argbBuffer.length; i++) {
                int color = argbBuffer[i];
                int out = i * 3;
                frameBuffer[out] = (byte) ((color >> 16) & 0xFF);
                frameBuffer[out + 1] = (byte) ((color >> 8) & 0xFF);
                frameBuffer[out + 2] = (byte) (color & 0xFF);
            }
            return frameHolder;
        } finally {
            if (scaled != source) scaled.recycle();
            source.recycle();
        }
    }

    private void readFully(InputStream in, byte[] data) throws Exception {
        int offset = 0;
        while (offset < data.length) {
            int n = in.read(data, offset, data.length - offset);
            if (n < 0) throw new IllegalStateException("Root 原始视频帧流中断："
                    + offset + "/" + data.length + " bytes；screenrecord 输出：" + stderrTail);
            offset += n;
        }
    }

    @Override public synchronized void close() {
        try { if (stdout != null) stdout.close(); } catch (Exception ignored) { }
        try { if (rawStream != null) rawStream.close(); } catch (Exception ignored) { }
        stdout = null;
        rawStream = null;
    }

    static final class RawFrame {
        final int width, height;
        final byte[] rgb;
        RawFrame(int width, int height, byte[] rgb) {
            this.width = width; this.height = height; this.rgb = rgb;
        }
    }
}
