package com.silentguard.welatch.xposed;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Anti-revoke for WeChat 8.0.79_3182 Play, received messages only.
 *
 *   Ll51/u;->c(String talker, long msgSvrId, modelbase.p0, String, String, String)V
 *       loads the row with f9.E3(talker, svrId), rebuilds it as a type-10000 tip (Z0 / setType)
 *       and persists that through f9.ee(msgId, tip, true).
 *
 * The revoke tip is not a separate message: WeChat overwrites the row in place. So the single
 * row-update call is blocked - the row keeps its content - and a copy of the tip WeChat itself
 * composed (display name included) is inserted as a new system message with "（已保留）" appended.
 *
 * Own recalls are deliberately untouched: WeChat's normal behaviour is what is wanted there, so
 * the d1 scene hooks are gone.
 */
final class RevokeHooks {

    private static final String REVOKE_ENTRY_CLASS = "l51.u";
    private static final String REVOKE_ENTRY_METHOD = "c";
    private static final String REVOKE_ENTRY_REQ_CLASS = "com.tencent.mm.modelbase.p0";

    private static final String FALLBACK_TIP = "撤回了一条消息（已保留）";

    /** The row c() is about to replace, captured between E3 and the update call. */
    private static final ThreadLocal<Object> PENDING_ROW = new ThreadLocal<Object>();

    private static volatile long blockedMsgId = 0L;

    private RevokeHooks() {}

    static void install(ClassLoader cl) {
        MsgStore.bind(cl);
        installStorageHooks(cl);
        installReceive(cl);
    }

    /** E3 hands us the storage instance and the untouched row; ee is what rewrites the row. */
    private static void installStorageHooks(ClassLoader cl) {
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
            Class<?> msgClass = XposedHelpers.findClass(MsgStore.MSG_CLASS, cl);
            XposedHelpers.findAndHookMethod(
                    MsgStore.STORE_CLASS, cl, "ee",
                    long.class, msgClass, boolean.class,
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
    }

    /**
     * Intercepts the write that turns a kept message into a revoke tip. The row is left alone and
     * a copy of WeChat's own tip text is inserted instead, so the conversation shows the original
     * message followed by "…撤回了一条消息（已保留）".
     */
    private static void onUpdate(XC_MethodHook.MethodHookParam param) {
        try {
            long msgId = param.args[0] instanceof Long ? (Long) param.args[0] : 0L;
            Object msg = param.args[1];
            if (msgId == 0L || msg == null) return;

            // Only rows the revoke handler just loaded through E3 are candidate targets, so a user
            // typing "撤回" in a normal message can never reach this branch.
            if (MsgStore.rowFor(msgId) == null) return;
            if (!MsgStore.isRevokeTip(msg)) return;

            String tipText = MsgStore.contentOf(msg);
            if (tipText == null) return;

            boolean inserted = false;
            try {
                inserted = insertTip(msg, MsgStore.withSuffix(tipText));
            } catch (Throwable t) {
                XposedBridge.log("[WeLatch] tip insert failed: " + t);
            }

            // Block the update either way: losing the message is worse than missing the tip.
            param.setResult(0);
            blockedMsgId = msgId;
            if (!inserted) Notice.show(FALLBACK_TIP);
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] update intercept failed: " + t);
        }
    }

    private static boolean insertTip(Object source, String text) {
        Object store = MsgStore.store();
        if (store == null) throw new IllegalStateException("storage not captured");
        Object tip = MsgStore.buildTip(source, text);
        long id = MsgStore.insert(store, tip);
        XposedBridge.log("[WeLatch] tip inserted id=" + id + " type=" + MsgStore.typeOf(tip)
                + " talker=" + MsgStore.talkerOf(tip) + " text=" + text);
        return true;
    }

    /** Received revoke: the handler itself runs, only its write is stopped. */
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
                            // Reset per revoke: verifyKept() must only restore a row this very
                            // call blocked, never one left over from an earlier event.
                            blockedMsgId = 0L;
                            PENDING_ROW.remove();
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            verifyKept((String) param.args[0],
                                    param.args[1] instanceof Long ? (Long) param.args[1] : 0L);
                        }
                    });
            XposedBridge.log("[WeLatch] receive hook ok");
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] receive hook FAILED: " + t);
        }
    }

    /**
     * If the row is gone after c() returns, another branch deleted it instead of updating it;
     * put a copy back. Only runs when this module really did block an update, so a transient
     * lookup failure cannot create duplicates.
     */
    private static void verifyKept(String talker, long serverId) {
        Object store = MsgStore.store();
        Object row = PENDING_ROW.get();
        PENDING_ROW.remove();
        if (store == null || row == null || talker == null || serverId == 0L) return;
        if (blockedMsgId == 0L) return;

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
