package com.silentguard.welatch.xposed;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Anti-revoke for WeChat 8.0.79_3182 Play, received messages only.
 *
 * The revoke tip is not a separate message: WeChat rewrites the original row in place. Inside
 * l51.u.c() the order is
 *
 *   E3(talker, svrId)      load the row
 *   A1(...)                clone it
 *   Z0 / setType           turn the clone into a tip
 *   ee(msgId, tip, flag)   write the tip over the row   (invoke #115)
 *   hb(tip)                insert a message + notify    (invoke #138)
 *
 * Blocking ee() keeps the row (the anti-revoke part). hb() is the second half: it is WeChat's own
 * "insert message and tell the UI" path, so the tip hb() is about to insert gets its text
 * rewritten instead of a row being inserted behind the UI's back. That is why the previous
 * version only showed the tip after the conversation was reloaded - the row existed, but nothing
 * had published it.
 *
 * Own recalls are left alone. They reach the same row update with the text "你撤回了一条消息",
 * so anything whose tip starts with "你撤回" is skipped here and keeps WeChat's stock behaviour
 * (row replaced, normal tip, no "（已保留）").
 */
final class RevokeHooks {

    private static final String REVOKE_ENTRY_CLASS = "l51.u";
    private static final String REVOKE_ENTRY_METHOD = "c";
    private static final String REVOKE_ENTRY_REQ_CLASS = "com.tencent.mm.modelbase.p0";

    private static final String SELF_TIP_MARK = "你撤回";

    /** The row c() is about to replace, captured between E3 and the update call. */
    private static final ThreadLocal<Object> PENDING_ROW = new ThreadLocal<Object>();

    private static volatile long blockedMsgId = 0L;
    private static volatile Object pendingTip = null;
    private static volatile boolean tipPublished = false;

    private RevokeHooks() {}

    static void install(ClassLoader cl) {
        MsgStore.bind(cl);
        installStorageHooks(cl);
        installReceive(cl);
    }

    private static void installStorageHooks(ClassLoader cl) {
        final Class<?> msgClass = MsgStore.msgClass();

        try {
            XposedHelpers.findAndHookMethod(
                    MsgStore.STORE_CLASS, cl, "E3", String.class, long.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object msg = param.getResult();
                            if (msg == null) return;
                            MsgStore.onFetched(param.thisObject, msg);
                            PENDING_ROW.set(msg);
                        }
                    });
            XposedBridge.log("[WeLatch] storage fetch hook ok");
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] storage fetch hook FAILED: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(
                    MsgStore.STORE_CLASS, cl, "ee", long.class, msgClass, boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            onUpdate(param);
                        }
                    });
            XposedBridge.log("[WeLatch] update hook ok");
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] update hook FAILED: " + t);
        }

        // WeChat's own tip insert: keep the row, rewrite the text, let it publish.
        try {
            XposedHelpers.findAndHookMethod(
                    MsgStore.STORE_CLASS, cl, "hb", msgClass,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            onNativeInsert(param);
                        }
                    });
            XposedBridge.log("[WeLatch] publish hook ok");
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] publish hook FAILED: " + t);
        }
    }

    /**
     * Blocks the write that turns the kept message into a tip. The message itself is left alone;
     * the tip WeChat composed is remembered so the publish step can reuse its text.
     */
    private static void onUpdate(XC_MethodHook.MethodHookParam param) {
        try {
            long msgId = param.args[0] instanceof Long ? (Long) param.args[0] : 0L;
            Object msg = param.args[1];
            if (msgId == 0L || msg == null) return;

            // Own recall: leave WeChat's behaviour untouched, including its own tip.
            String text = MsgStore.contentOf(msg);
            if (text == null || text.contains(SELF_TIP_MARK)) return;

            // Only rows the revoke handler just loaded through E3 are candidate targets, so a user
            // typing "撤回" in a normal message can never reach this branch.
            if (MsgStore.rowFor(msgId) == null) return;
            if (!MsgStore.isRevokeTip(msg)) return;

            // Keep the row: this write is what destroys the message.
            param.setResult(0);
            blockedMsgId = msgId;
            pendingTip = msg;
            XposedBridge.log("[WeLatch] update blocked, message kept");
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] update intercept failed: " + t);
        }
    }

    /** hb(): WeChat is inserting the tip and notifying the conversation itself. */
    private static void onNativeInsert(XC_MethodHook.MethodHookParam param) {
        try {
            Object msg = param.args[0];
            String text = MsgStore.contentOf(msg);
            if (text == null || text.contains(SELF_TIP_MARK)) return;
            if (!MsgStore.isRevokeTip(msg)) return;

            if (!MsgStore.hasSuffix(text)) {
                MsgStore.setContent(msg, MsgStore.withSuffix(text));
                text = MsgStore.contentOf(msg);
            }
            pendingTip = msg;
            tipPublished = true;
            XposedBridge.log("[WeLatch] WeChat publishes the tip: " + text);
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] publish intercept failed: " + t);
        }
    }

    /** Received revoke: the handler runs, only its row write is stopped. */
    private static void installReceive(ClassLoader cl) {
        try {
            final Class<?> request = XposedHelpers.findClass(REVOKE_ENTRY_REQ_CLASS, cl);
            XposedHelpers.findAndHookMethod(
                    REVOKE_ENTRY_CLASS, cl, REVOKE_ENTRY_METHOD,
                    String.class, long.class, request,
                    String.class, String.class, String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            // Reset per revoke: the checks below must only act on this event.
                            blockedMsgId = 0L;
                            pendingTip = null;
                            tipPublished = false;
                            PENDING_ROW.remove();
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            finish((String) param.args[0],
                                    param.args[1] instanceof Long ? (Long) param.args[1] : 0L);
                        }
                    });
            XposedBridge.log("[WeLatch] receive hook ok");
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] receive hook FAILED: " + t);
        }
    }

    /**
     * After the handler returns: if WeChat already published the tip, nothing to do. If it did
     * not (a branch this build does not take), insert the copy ourselves so the text at least
     * exists, and make sure the row is still there.
     */
    private static void finish(String talker, long serverId) {
        Object store = MsgStore.store();
        Object row = PENDING_ROW.get();
        PENDING_ROW.remove();
        Object tip = pendingTip;
        pendingTip = null;
        if (store == null || talker == null || serverId == 0L || blockedMsgId == 0L) return;

        if (!tipPublished && tip != null) {
            String text = MsgStore.contentOf(tip);
            try {
                long id = MsgStore.insert(store, MsgStore.buildTip(
                        tip, MsgStore.hasSuffix(text) ? text : MsgStore.withSuffix(text)));
                XposedBridge.log("[WeLatch] fallback tip inserted id=" + id
                        + " (no publish path, needs a chat reload)");
            } catch (Throwable t) {
                XposedBridge.log("[WeLatch] fallback tip failed: " + t);
                Notice.show("撤回了一条消息（已保留）");
            }
        }

        if (row == null) return;
        try {
            Method find = XposedHelpers.findMethodExact(store.getClass(), "E3",
                    String.class, long.class);
            Object still = find.invoke(store, talker, serverId);
            if (still != null) return;
            long id = MsgStore.insert(store, MsgStore.duplicate(row));
            XposedBridge.log("[WeLatch] row had been deleted, restored as id=" + id);
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] keep-check failed: " + t);
        }
    }
}
