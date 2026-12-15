package com.redfinger.gamebot;

import android.os.Bundle;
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

    /**
     * Tracked variants return both the pipe and an id. The app MUST call
     * stopStream(id) when closing the stream, otherwise screenrecord keeps
     * writing into a pipe nobody reads and stalls the whole screen.
     */
    Bundle openWriteStreamTracked(String command);
    Bundle openReadStreamTracked(String command);
    void stopStream(int id);

    /**
     * Open an input device node for binary writes directly in the privileged
     * UserService process. Avoids spawning `cat` and surfaces SELinux errors.
     */
    ParcelFileDescriptor openWriteDevice(String path);

    /** Stop all processes started through this service. */
    void stopAll();
}
