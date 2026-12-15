package com.redfinger.gamebot;

import android.os.ParcelFileDescriptor;

/**
 * Runs inside Shizuku's user service process (shell or root identity).
 * The app process binds this service and uses it to execute privileged
 * commands and to obtain binary streams without paying a binder round-trip
 * per touch event.
 */
interface IShellService {
    /** Execute a command via /system/bin/sh -c; returns combined stdout+stderr. */
    String exec(String command);

    /** Return the uid the service process runs as (0 = root, 2000 = shell). */
    int getUid();

    /**
     * Start a long-running command and return a pipe to its stdin. Used for the
     * persistent "cat > /dev/input/eventX" writer and uinput helpers. The app
     * writes ready-made input_event structs directly to this stream.
     */
    ParcelFileDescriptor openWriteStream(String command);

    /**
     * Start a long-running command and return a pipe to its stdout. Used for
     * screenrecord raw-frames. The app reads packed RGB frames directly.
     */
    ParcelFileDescriptor openReadStream(String command);

    /** Stop all processes started through this service. */
    void stopAll();
}
