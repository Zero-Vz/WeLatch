package com.silentguard.welatch.xposed;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Anti-revoke for WeChat Play builds, received messages only. Supports 8.0.79 (l51.u.c) and
 * 8.0.80 (c61.t.c) through the profile in MsgStore.
 *
 * The revoke tip is not a separate message: WeChat rewrites the original row in place. Inside the
 * handler the order is
 *
 *   fetch(talker, svrId)        load the row
 *   clone(row)                  copy it
 *   set content / setType       turn the copy into a tip
 *   update(msgId, tip, flag)    write the tip over the row, then notify the UI
 *   post cleanup runnable       delete the local voice/image files
 *
 * Blocking the row update keeps the message. The tip is then published at once through WeChat's
 * own insert-and-notify path (8.0.79 xc, 8.0.80 Yb), at the position of the revoked message
 * (createTime copied from it) and with a preview of the original content.
 *
 * Own recalls are left alone: they reach the same row update with the text "你撤回了一条消息".
 */
final class RevokeHooks {

    private static final String REVOKE_ENTRY_METHOD = "c";
    private static final String REVOKE_ENTRY_REQ_CLASS = "com.tencent.mm.modelbase.p0";

    private static final String SELF_TIP_MARK = "你撤回";

    /** The row the handler loaded through fetch(): the only row this revoke may touch. */
    private static final ThreadLocal<Object> PENDING_ROW = new ThreadLocal<Object>();

    private static volatile long blockedMsgId = 0L;
    private static volatile long publishedMsgId = 0L;
    private static volatile Object pendingTip = null;
    private static volatile Object pendingRow = null;
    private static volatile MsgStore.Snapshot pendingOriginal = null;
    private static volatile String pendingText = null;

    private RevokeHooks() {}

    static void install(ClassLoader cl) {
        MsgStore.bind(cl);
        if (!MsgStore.ready()) {
            XposedBridge.log("[WeLatch] unsupported WeChat build, not installing hooks");
            return;
        }
        installStorageHooks(cl);
        installKeepMedia(cl);
        installReceive(cl);
    }

    private static void installStorageHooks(ClassLoader cl) {
        final Class<?> msgClass = MsgStore.msgClass();

        try {
            XposedHelpers.findAndHookMethod(
                    MsgStore.storageClass(), cl, MsgStore.fetchMethod(), String.class, long.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object msg = param.getResult();
                            if (msg == null) return;
                            MsgStore.onFetched(param.thisObject, msg);
                            PENDING_ROW.set(msg);
                        }
                    });
            XposedBridge.log("[WeLatch] storage fetch hook ok (" + MsgStore.fetchMethod() + ")");
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] storage fetch hook FAILED: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(
                    MsgStore.storageClass(), cl, MsgStore.updateMethod(),
                    long.class, msgClass, boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            onUpdate(param);
                        }
                    });
            XposedBridge.log("[WeLatch] update hook ok (" + MsgStore.updateMethod() + ")");
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] update hook FAILED: " + t);
        }
    }

    /**
     * The handler posts a cleanup runnable (8.0.79 l51.r, 8.0.80 c61.q) that deletes the local
     * voice/image files through a DeleteMsgEvent. It is created only inside the received-revoke
     * handler, so skipping its run() only affects a message this module just kept.
     */
    private static void installKeepMedia(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(MsgStore.cleanupClass(), cl, "run",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            param.setResult(null);
                            XposedBridge.log("[WeLatch] kept local media: revoke cleanup skipped");
                        }
                    });
            XposedBridge.log("[WeLatch] media keep hook ok (" + MsgStore.cleanupClass() + ")");
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] media keep hook FAILED: " + t);
        }
    }

    /**
     * The row update: WeChat is about to replace the message with a tip. The write is cancelled
     * and the tip is published at once, with a preview of the original message.
     */
    private static void onUpdate(XC_MethodHook.MethodHookParam param) {
        try {
            long msgId = param.args[0] instanceof Long ? (Long) param.args[0] : 0L;
            Object tip = param.args[1];
            if (msgId == 0L || tip == null) return;

            String tipText = MsgStore.contentOf(tip);
            // Own recall: leave WeChat's behaviour untouched, tip included.
            if (tipText == null || tipText.contains(SELF_TIP_MARK)) return;

            if (!isRowOfThisRevoke(msgId)) return;
            if (!MsgStore.isRevokeTip(tip)) return;

            // Keep the message: this write is what replaces it.
            param.setResult(0);
            blockedMsgId = msgId;
            pendingTip = tip;

            Object original = PENDING_ROW.get();
            if (original == null) original = MsgStore.rowFor(msgId);
            MsgStore.Snapshot snapshot = MsgStore.snapshotOf(MsgStore.talkerOf(tip), msgId);
            String text = buildText(tipText, snapshot, original);
            pendingRow = original;
            pendingOriginal = snapshot;
            pendingText = text;
            XposedBridge.log("[WeLatch] update blocked, message kept (msgId=" + msgId
                    + " originalType=" + (snapshot == null ? "?" : snapshot.type) + ")");

            if (publishedMsgId == 0L) {
                publishedMsgId = publish(MsgStore.store(), tip, original, snapshot, text);
            }
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] update intercept failed: " + t);
        }
    }

    private static String buildText(String tipText, MsgStore.Snapshot original, Object row) {
        String text = MsgStore.hasSuffix(tipText) ? tipText : MsgStore.withSuffix(tipText);
        String preview = original != null ? MsgStore.previewOf(original) : MsgStore.previewOf(row);
        return preview == null ? text : text + "：" + preview;
    }

    /** Only the row that the handler just loaded may be treated as the revoke target. */
    private static boolean isRowOfThisRevoke(long msgId) {
        Object row = PENDING_ROW.get();
        if (row != null && MsgStore.msgIdOf(row) == msgId) return true;
        return MsgStore.rowFor(msgId) != null;
    }

    private static long publish(Object store, Object tipSource, Object originalRow,
                                MsgStore.Snapshot original, String text) {
        if (store == null) {
            XposedBridge.log("[WeLatch] no storage instance yet, deferring the tip");
            return 0L;
        }
        try {
            Object tip = MsgStore.buildTip(tipSource, originalRow, original, text);
            long id = MsgStore.insert(store, tip);
            XposedBridge.log("[WeLatch] tip published id=" + id
                    + " via " + MsgStore.lastInsertMethod() + " text=" + text);
            return id;
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] tip publish failed: " + t);
            Notice.show("撤回了一条消息（已保留）");
            return 0L;
        }
    }

    private static void installReceive(ClassLoader cl) {
        try {
            final Class<?> request = XposedHelpers.findClass(REVOKE_ENTRY_REQ_CLASS, cl);
            XposedHelpers.findAndHookMethod(
                    MsgStore.revokeClass(), cl, REVOKE_ENTRY_METHOD,
                    String.class, long.class, request,
                    String.class, String.class, String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            blockedMsgId = 0L;
                            publishedMsgId = 0L;
                            pendingTip = null;
                            pendingRow = null;
                            pendingOriginal = null;
                            pendingText = null;
                            PENDING_ROW.remove();
                            MsgStore.clearLastFetch();
                            XposedBridge.log("[WeLatch] revoke start talker=" + param.args[0]
                                    + " svrId=" + param.args[1]);
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            finish((String) param.args[0],
                                    param.args[1] instanceof Long ? (Long) param.args[1] : 0L);
                        }
                    });
            XposedBridge.log("[WeLatch] receive hook ok (" + MsgStore.revokeClass() + ")");
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] receive hook FAILED: " + t);
        }
    }

    private static void finish(String talker, long serverId) {
        Object store = MsgStore.store();
        Object row = PENDING_ROW.get();
        PENDING_ROW.remove();

        if (blockedMsgId == 0L) {
            XposedBridge.log("[WeLatch] revoke end: handler never reached the row update");
            return;
        }
        XposedBridge.log("[WeLatch] revoke end blocked=" + blockedMsgId
                + " published=" + publishedMsgId);

        MsgStore.Snapshot original = pendingOriginal;
        if (publishedMsgId == 0L && pendingTip != null) {
            publishedMsgId = publish(store, pendingTip, pendingRow, original,
                    pendingText != null ? pendingText : MsgStore.contentOf(pendingTip));
        }
        pendingTip = null;
        pendingRow = null;
        pendingOriginal = null;
        pendingText = null;

        if (store == null || talker == null || serverId == 0L || row == null) return;
        try {
            Method find = XposedHelpers.findMethodExact(store.getClass(),
                    MsgStore.fetchMethod(), String.class, long.class);
            Object still = find.invoke(store, talker, serverId);
            if (still != null) return;
            Object restore = original != null ? MsgStore.restoreCopy(row, original) : MsgStore.cloneMsg(row);
            long id = MsgStore.insert(store, restore);
            XposedBridge.log("[WeLatch] row had been deleted, restored as id=" + id);
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] keep-check failed: " + t);
        }
    }
}
