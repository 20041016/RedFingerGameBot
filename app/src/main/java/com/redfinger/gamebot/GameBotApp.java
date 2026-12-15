package com.redfinger.gamebot;

import android.app.Application;
import android.util.Log;

import rikka.shizuku.ShizukuProvider;

/**
 * Application entry point. Initializes Shizuku support so the app can use a
 * shell/root command channel on devices where su is not directly available.
 */
public class GameBotApp extends Application {
    private static final String TAG = "RFG-App";

    @Override public void onCreate() {
        super.onCreate();
        try {
            // Sui (Magisk) is initialized automatically by ShizukuProvider v12.1+.
            // Multi-process support is only needed if the app itself spawns processes
            // that use the Shizuku API; our UserService is hosted by Shizuku, so we
            // keep the default single-process setup.
            ShizukuProvider.enableMultiProcessSupport(false);
            Log.i(TAG, "Shizuku provider initialized");
        } catch (Throwable t) {
            Log.w(TAG, "Shizuku init failed (root mode will still work)", t);
        }
    }
}
