package com.silentguard.welatch.xposed;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import de.robv.android.xposed.AndroidAppHelper;
import de.robv.android.xposed.XposedBridge;

/**
 * Short feedback shown when a revoke was stopped.
 *
 * The revoke handler runs on a worker thread and there is no Context of our own, so the toast is
 * posted to the main looper with the host Application. A toast failure must never undo a block,
 * hence the catch: the message is already kept by the time this is called.
 */
final class Notice {

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile long lastShownAt = 0L;

    private Notice() {}

    static void show(final String text) {
        // A revoke of several messages arrives as a burst; one toast is enough.
        long now = System.currentTimeMillis();
        if (now - lastShownAt < 500L) return;
        lastShownAt = now;

        final Context context = AndroidAppHelper.currentApplication();
        if (context == null) {
            XposedBridge.log("[WeLatch] no application context for toast");
            return;
        }
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(context, text, Toast.LENGTH_SHORT).show();
                } catch (Throwable t) {
                    XposedBridge.log("[WeLatch] toast failed: " + t);
                }
            }
        });
    }
}
