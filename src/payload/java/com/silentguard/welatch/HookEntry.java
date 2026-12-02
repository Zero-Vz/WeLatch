package com.silentguard.welatch;

import android.content.Context;

import com.silentguard.welatch.bridge.HookBridge;
import com.silentguard.welatch.bridge.HookLog;

/**
 * Payload entry called by the Zygisk loader after LSPlant is initialized and the HookBridge
 * natives are registered.
 *
 * This used to hook {@code Application.onCreate} to learn the app class loader. That hook lands
 * on a boot-image method, which LSPlant can only patch after a successful Init - and on this ROM
 * Init always fails (six ART symbols are missing), so the very first Hook() call segfaulted
 * inside LSPlant and WeChat died at startup with a white screen.
 *
 * Instead:
 *   1. a canary hook on a method declared in this DEX, which proves Hook() works at all without
 *      touching anything the app depends on;
 *   2. a daemon thread that polls ActivityThread.currentApplication() and installs the real
 *      hooks once the Application exists. No ART bookkeeping, no deoptimization.
 *
 * If the canary cannot be installed we stop: a module that cannot hook must stay invisible
 * rather than take the host process down.
 */
public final class HookEntry {
    private static volatile boolean installed = false;

    /** Called from native code before the app class loader exists. */
    public static void bootstrap(ClassLoader loader) {
        HookLog.setSink(new HookLog.Sink() {
            @Override
            public void onError(String message) {
                Status.error(message);
            }
        });
        Status.markPayloadReached();

        Status.setCanary("pending");
        try {
            HookBridge.hook(HookEntry.class.getDeclaredMethod("canary", int.class),
                    new HookBridge.Callback() {
                        @Override
                        public void before(HookBridge.Param param) {}
                        @Override
                        public void after(HookBridge.Param param) {}
                    });
        } catch (Throwable t) {
            // Thrown means LSPlant refused (returned null); a segfault instead leaves "pending"
            // on disk, which is just as diagnostic.
            Status.setCanary("failed: " + t);
            return;
        }
        Status.setCanary("ok");

        watchForApplication();
    }

    /** Never called; the hook engine just needs a harmless, never-executed target. */
    private static int canary(int value) {
        return value;
    }

    /** Polls for the Application instance instead of hooking Application.onCreate. */
    private static void watchForApplication() {
        Thread watcher = new Thread(() -> {
            for (int i = 0; i < 900; i++) {
                try {
                    Object app = currentApplication();
                    if (app instanceof Context) {
                        Context ctx = (Context) app;
                        RecallNotifier.init(ctx);
                        Status.setProcess(ctx.getApplicationInfo().processName);
                        install(app.getClass().getClassLoader());
                        return;
                    }
                } catch (Throwable ignored) {
                    // ActivityThread may not be ready yet; keep polling.
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    return;
                }
            }
            Status.error("bootstrap: application never appeared");
        }, "welatch-boot");
        watcher.setDaemon(true);
        watcher.start();
    }

    private static Object currentApplication() throws Exception {
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        java.lang.reflect.Method m = activityThread.getDeclaredMethod("currentApplication");
        m.setAccessible(true);
        return m.invoke(null);
    }

    private static void install(ClassLoader classLoader) {
        if (classLoader == null || installed) return;
        installed = true;
        try {
            RevokeHooks.install(classLoader);
        } catch (Throwable t) {
            Status.error("install failed: " + t);
        }
        Status.flush();
    }
}
