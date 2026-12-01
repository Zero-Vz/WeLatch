package com.silentguard.welatch;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

/**
 * Low-risk "display style" for blocked recalls. Instead of hooking WeChat's message-view
 * rendering (high risk, breaks on UI refactors), the three-way style controls only how the
 * module notifies the user on the device after a recall is blocked:
 *
 *   dim  - silent, no UI action at all (default)
 *   icon - a short toast with a leading marker glyph
 *   text - a short toast explaining the recall was blocked
 *
 * Only the selected style runs: each branch is gated by Config.style(), so a style that is not
 * selected performs no work and registers no view hooks.
 */
final class RecallNotifier {
    private static volatile Context appContext = null;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    static void init(Context context) {
        if (appContext == null && context != null) {
            appContext = context.getApplicationContext();
        }
    }

    static void onBlocked() {
        final String style = Config.style();
        if ("dim".equals(style)) return; // silence: no notification path at all
        final Context ctx = appContext;
        if (ctx == null) return;
        MAIN.post(() -> {
            try {
                String text;
                switch (style) {
                    case "icon":
                        text = "\u26D4  \u5DF2\u62E6\u622A\u64A4\u56DE";
                        break;
                    case "text":
                        text = "WeLatch \u5DF2\u62E6\u622A\u4E00\u6761\u64A4\u56DE\uFF0C\u539F\u6D88\u606F\u5DF2\u4FDD\u7559";
                        break;
                    default:
                        return; // unknown style: do nothing
                }
                Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {
                // Never let a notification failure affect the recall block itself.
            }
        });
    }
}
