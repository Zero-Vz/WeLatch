package com.silentguard.welatch;

import android.app.Application;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** Entry point. bootstrap() is called by the Zygisk loader; handleLoadPackage() supports LSPosed. */
public final class HookEntry implements IXposedHookLoadPackage {
    private static final String TARGET = "com.tencent.mm";
    private static volatile boolean installed = false;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || !TARGET.equals(lpparam.packageName)) return;
        Status.markPayloadReached();
        install(lpparam.classLoader);
    }

    /** Called from native code before the app class loader exists. */
    public static void bootstrap(ClassLoader loader) {
        Status.markPayloadReached();
        try {
            XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object app = param.thisObject;
                    if (app == null) return;
                    if (app instanceof android.content.Context) {
                        RecallNotifier.init((android.content.Context) app);
                    }
                    install(app.getClass().getClassLoader());
                }
            });
        } catch (Throwable t) {
            Status.error("bootstrap hook failed: " + t);
        }
    }

    public static void install(ClassLoader classLoader) {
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
