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
 *   E3(talker, svrId)          load the row                       (0x05a)
 *   A1(row)                    clone it
 *   Z0 / setType               turn the clone into a tip
 *   ee(msgId, tip, false)      write the tip over the row         (0x53a)
 *   ...                        RevokeMsgEvent, quote plugin, ...
 *
 * f9.ee() is "update the row, then tell the UI": its body calls doNotify() and
 * c1(new op3.l0(talker, "update", msg, flag)). Blocking it keeps the message but also cancels
 * that notification, which is why a tip inserted later behind WeChat's back stayed invisible
 * until the conversation was reloaded.
 *
 * So the tip is produced where the block happens, through a path that notifies on its own:
 * f9.xc(tip) - WeChat's processAddMsg insert, compiled from zc(tip, false), which writes the row
 * and calls doNotify() + c1(l0(talker, "insert", tip, flag)). Same thread as the handler, same
 * calls WeChat makes for an incoming message, so the tip shows up immediately and the previous
 * message keeps its place (createTime untouched, tip stamped with the current time).
 *
 * Own recalls are left alone: they reach the same row update with the text "你撤回了一条消息".
 */
final class RevokeHooks {

    private static final String REVOKE_ENTRY_CLASS = "l51.u";
    private static final String REVOKE_ENTRY_METHOD = "c";
    private static final String REVOKE_ENTRY_REQ_CLASS = "com.tencent.mm.modelbase.p0";

    private static final String SELF_TIP_MARK = "你撤回";

    /** The row c() loaded through E3 - the only row this revoke is allowed to touch. */
    private static final ThreadLocal<Object> PENDING_ROW = new ThreadLocal<Object>();

    /** State for one l51.u.c() invocation. */
    private static volatile long blockedMsgId = 0L;
    private static volatile long publishedMsgId = 0L;
    private static volatile Object pendingTip = null;

    private RevokeHooks() {}

    static void install(ClassLoader cl) {
        MsgStore.bind(cl);
        if (!MsgStore.ready()) {
            XposedBridge.log("[WeLatch] MsgInfo not found, not installing hooks");
            return;
        }
        installStorageHooks(cl);
        installKeepMedia(cl);
        installReceive(cl);
    }

    /**
     * l51.u.c() posts a cleanup runnable (l51.r) that logs "[deleteLocalFile] id:%s type:%s" and
     * calls l51.ba.f(msg, flag), which publishes DeleteMsgEvent - the media plugins then drop the
     * voice file and the full-size image. Keeping the row but not the file is why a kept voice
     * message could not be played or transcribed, and a kept image showed "已清理" with only the
     * blurred thumbnail from the message XML.
     *
     * l51.r is instantiated in exactly one place, inside the received-revoke handler, so skipping
     * its run() only affects files belonging to a message this module just kept.
     */
    private static void installKeepMedia(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod("l51.r", cl, "run", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    param.setResult(null);
                    XposedBridge.log("[WeLatch] kept local media: revoke cleanup skipped");
                }
            });
            XposedBridge.log("[WeLatch] media keep hook ok");
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] media keep hook FAILED: " + t);
        }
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
    }

    /**
     * ee(): WeChat is about to overwrite the message with a tip. The write is cancelled - that is
     * the anti-revoke part - and the tip is published at once so the chat shows it right away.
     */
    private static void onUpdate(XC_MethodHook.MethodHookParam param) {
        try {
            long msgId = param.args[0] instanceof Long ? (Long) param.args[0] : 0L;
            Object msg = param.args[1];
            if (msgId == 0L || msg == null) return;

            // Own recall: leave WeChat's behaviour untouched, tip included.
            String text = MsgStore.contentOf(msg);
            if (text == null || text.contains(SELF_TIP_MARK)) return;

            if (!isRowOfThisRevoke(msgId)) return;
            if (!MsgStore.isRevokeTip(msg)) return;

            // Keep the message: this write is what replaces it.
            param.setResult(0);
            blockedMsgId = msgId;
            pendingTip = msg;
            XposedBridge.log("[WeLatch] update blocked, message kept (msgId=" + msgId + ")");

            if (publishedMsgId == 0L) {
                publishedMsgId = publish(MsgStore.store(), msg);
            }
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] update intercept failed: " + t);
        }
    }

    /** Only the row that l51.u.c() just loaded may be treated as the revoke target. */
    private static boolean isRowOfThisRevoke(long msgId) {
        Object row = PENDING_ROW.get();
        if (row != null && MsgStore.msgIdOf(row) == msgId) return true;
        // E3 was called on another thread or the ThreadLocal was cleared late; fall back to the
        // short-lived cache that the same E3 hook fills.
        return MsgStore.rowFor(msgId) != null;
    }

    /**
     * Inserts the tip as a fresh system message. xc() is preferred because it also notifies;
     * insert() walks the remaining paths when it is missing or refuses the row.
     */
    private static long publish(Object store, Object tipSource) {
        if (store == null) {
            XposedBridge.log("[WeLatch] no storage instance yet, deferring the tip");
            return 0L;
        }
        try {
            String text = MsgStore.contentOf(tipSource);
            String shown = MsgStore.hasSuffix(text) ? text : MsgStore.withSuffix(text);
            Object tip = MsgStore.buildTip(tipSource, shown);
            long id = MsgStore.insert(store, tip);
            XposedBridge.log("[WeLatch] tip published id=" + id
                    + " via " + MsgStore.lastInsertMethod() + " text=" + shown);
            return id;
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] tip publish failed: " + t);
            Notice.show("撤回了一条消息（已保留）");
            return 0L;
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
                            blockedMsgId = 0L;
                            publishedMsgId = 0L;
                            pendingTip = null;
                            PENDING_ROW.remove();
                            XposedBridge.log("[WeLatch] revoke start talker=" + param.args[0]
                                    + " svrId=" + param.args[1]);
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
     * After the handler returns: publish the tip if the update hook never ran (a branch that does
     * not call ee), and put the message back if some other part of the handler deleted the row.
     */
    private static void finish(String talker, long serverId) {
        Object store = MsgStore.store();
        Object row = PENDING_ROW.get();
        PENDING_ROW.remove();
        Object tip = pendingTip;
        pendingTip = null;

        if (blockedMsgId == 0L) {
            XposedBridge.log("[WeLatch] revoke end: handler never reached the row update");
            return;
        }
        XposedBridge.log("[WeLatch] revoke end blocked=" + blockedMsgId
                + " published=" + publishedMsgId);

        if (publishedMsgId == 0L && tip != null) {
            publishedMsgId = publish(store, tip);
        }

        if (store == null || talker == null || serverId == 0L || row == null) return;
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
