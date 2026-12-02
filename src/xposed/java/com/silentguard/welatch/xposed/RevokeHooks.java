package com.silentguard.welatch.xposed;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Revoke targets for WeChat 8.0.79_3182 Play, verified against the shipped DEX:
 *
 *   Ll51/u;->c(String talker, long msgSvrId, modelbase.p0, String, String, String)V
 *       received revoke. It loads the row with f9.E3(talker, svrId), rebuilds it as a type-10000
 *       tip (Z0 / setType) and persists that through f9.ee(msgId, tip, true).
 *
 *   Lcom/tencent/mm/modelsimple/d1;-><init>(storage.e9, String, String)V
 *   Lcom/tencent/mm/modelsimple/d1;->onGYNetEnd(IIILjava/lang/String;network.y0;[B)V
 *       own revoke.
 *
 * Strategy: instead of suppressing c() entirely (which kept the message but had no way to
 * produce a tip), the single row-update call is blocked, so the row keeps its content, and a
 * copy of the tip WeChat itself composed - name included - is inserted as a new system message
 * with the "（已保留）" suffix. Blocking one call is also less invasive than skipping a whole
 * handler.
 */
final class RevokeHooks {

    private static final String REVOKE_ENTRY_CLASS = "l51.u";
    private static final String REVOKE_ENTRY_METHOD = "c";
    private static final String REVOKE_ENTRY_REQ_CLASS = "com.tencent.mm.modelbase.p0";

    private static final String REVOKE_SCENE_CLASS = "com.tencent.mm.modelsimple.d1";
    private static final String SELF_REVOKE_ANCHOR = "onGYNetEnd";
    private static final String MSG_INFO_CLASS = "com.tencent.mm.storage.e9";
    private static final String NET_SCENE_RESP_CLASS = "com.tencent.mm.network.y0";

    private static final String SELF_TIP = "你撤回了一条消息（已保留）";
    private static final String FALLBACK_TIP = "撤回了一条消息（已保留）";

    /** The row c() is about to replace, captured between E3 and the update call. */
    private static final ThreadLocal<Object> PENDING_ROW = new ThreadLocal<Object>();

    private static volatile long blockedMsgId = 0L;

    /** Own-revoke scenes by identity; reading talker/message back out of the scene is impossible. */
    private static final Map<Object, Object> PENDING =
            Collections.synchronizedMap(new WeakHashMap<Object, Object>());

    private RevokeHooks() {}

    static void install(ClassLoader cl) {
        MsgStore.bind(cl);
        installStorageHooks(cl);
        installReceive(cl);
        installSelf(cl);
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
     * a copy of WeChat's own tip text is inserted instead, so the conversation shows both the
     * original message and "…撤回了一条消息（已保留）".
     */
    private static void onUpdate(XC_MethodHook.MethodHookParam param) {
        try {
            long msgId = param.args[0] instanceof Long ? (Long) param.args[0] : 0L;
            Object msg = param.args[1];
            if (msgId == 0L || msg == null) return;

            // Only rows the revoke handler just loaded through E3 are candidate targets. A user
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
        long id = MsgStore.insert(store, MsgStore.buildTip(source, text));
        XposedBridge.log("[WeLatch] tip inserted id=" + id + " text=" + text);
        return true;
    }

    /** Received revoke: no longer suppressed; the update hook does the work. */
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

    /** Own revoke: keep skipping the scene tail, but leave a tip behind. */
    private static void installSelf(ClassLoader cl) {
        try {
            final Class<?> msgInfo = XposedHelpers.findClass(MSG_INFO_CLASS, cl);
            final Class<?> response = XposedHelpers.findClass(NET_SCENE_RESP_CLASS, cl);

            XposedHelpers.findAndHookConstructor(
                    REVOKE_SCENE_CLASS, cl,
                    msgInfo, String.class, String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.thisObject != null && param.args[0] != null) {
                                PENDING.put(param.thisObject, param.args[0]);
                            }
                        }
                    });

            XposedHelpers.findAndHookMethod(
                    REVOKE_SCENE_CLASS, cl, SELF_REVOKE_ANCHOR,
                    int.class, int.class, int.class, String.class, response, byte[].class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            int errType = (Integer) param.args[0];
                            int errCode = (Integer) param.args[1];
                            Object source = PENDING.remove(param.thisObject);
                            if (source == null || errType != 0 || errCode != 0) return;

                            try {
                                completeScene(param.thisObject, errType, errCode,
                                        (String) param.args[3]);
                            } catch (Throwable t) {
                                XposedBridge.log("[WeLatch] scene completion failed, "
                                        + "letting WeChat handle it: " + t);
                                return;
                            }
                            param.setResult(null);

                            try {
                                insertTip(source, SELF_TIP);
                            } catch (Throwable t) {
                                XposedBridge.log("[WeLatch] self tip failed: " + t);
                                Notice.show(SELF_TIP);
                            }
                        }
                    });
            XposedBridge.log("[WeLatch] self hook ok");
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] self hook FAILED: " + t);
        }
    }

    /** Replays the tail of the skipped onGYNetEnd body: find the scene's callback and call it. */
    private static void completeScene(Object scene, int errType, int errCode, String wording)
            throws Exception {
        Class<?> type = scene.getClass();
        while (type != null && type != Object.class) {
            for (Field field : type.getDeclaredFields()) {
                if (!Modifier.isInterface(field.getType().getModifiers())) continue;
                Method callback = null;
                for (Method method : field.getType().getDeclaredMethods()) {
                    if ("onSceneEnd".equals(method.getName())
                            && method.getParameterTypes().length == 4) {
                        callback = method;
                        break;
                    }
                }
                if (callback == null) continue;
                field.setAccessible(true);
                callback.setAccessible(true);
                callback.invoke(field.get(scene), errType, errCode, wording, scene);
                return;
            }
            type = type.getSuperclass();
        }
        throw new NoSuchMethodException("onSceneEnd callback");
    }
}
