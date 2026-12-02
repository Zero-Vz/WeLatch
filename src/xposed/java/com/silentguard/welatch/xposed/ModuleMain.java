package com.silentguard.welatch.xposed;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Entry point declared in assets/xposed_init.
 *
 * This module deliberately contains no native code. The previous Zygisk build carried its own
 * LSPlant + Dobby and had to resolve ART internals by symbol name; this ROM's libart.so is
 * LTO'd and stripped, so Init could never complete there and every Hook() call was undefined
 * behaviour (it segfaulted and took WeChat down). The Xposed framework already solved that
 * problem - it ships an ART layer built for stripped libart - so the module only has to call
 * the public hooking API and stay in Java.
 */
public final class ModuleMain implements IXposedHookLoadPackage {

    static final String TARGET_PACKAGE = "com.tencent.mm";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || !TARGET_PACKAGE.equals(lpparam.packageName)) {
            return;
        }
        try {
            RevokeHooks.install(lpparam.classLoader);
            XposedBridge.log("[WeLatch] hooks installed in " + lpparam.processName);
        } catch (Throwable t) {
            // Never let a failed install reach the host: a module that cannot hook must stay
            // invisible instead of preventing WeChat from starting.
            XposedBridge.log("[WeLatch] install failed: " + t);
        }
    }
}
