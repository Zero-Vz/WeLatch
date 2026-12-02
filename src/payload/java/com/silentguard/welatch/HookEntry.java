package com.silentguard.welatch;

import android.app.Application;

import com.silentguard.welatch.bridge.HookBridge;
import com.silentguard.welatch.bridge.HookLog;

/**
 * Payload entry called by the Zygisk loader after LSPlant is initialized and the HookBridge
 * natives are registered. Hooks Application.onCreate, then installs the recall hooks once the
 * app class loader is available.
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
        try {
            HookBridge.hook(Application.class.getDeclaredMethod("onCreate"),
                    new HookBridge.Callback() {
                        @Override
                        public void before(HookBridge.Param param) {
                            Object app = param.thisObject;
                            if (app instanceof android.content.Context) {
                                RecallNotifier.init((android.content.Context) app);
                                Status.setProcess(((android.content.Context) app)
                                        .getApplicationInfo().processName);
                            }
                            install(app != null ? app.getClass().getClassLoader() : null);
                        }
                        @Override
                        public void after(HookBridge.Param param) {}
                    });
        } catch (Throwable t) {
            Status.error("bootstrap hook failed: " + t);
        }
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
