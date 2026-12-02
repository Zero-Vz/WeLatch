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
 * Revoke targets for WeChat 8.0.79_3182 Play, verified against the shipped DEX with a custom
 * parser (not guessed):
 *
 *   Ll51/u;->c(Ljava/lang/String;JLcom/tencent/mm/modelbase/p0;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V
 *       - instance, returns void
 *       - the only method in the whole app referencing "doRevokeMsg xmlSrvMsgId=%d talker=%s isGet=%s"
 *       - its only caller is Ll51/u;->p7(String, Map, p0), the sync-command dispatcher
 *       => received-revoke entry.
 *
 *   Lcom/tencent/mm/modelsimple/d1;-><init>(Lcom/tencent/mm/storage/e9;Ljava/lang/String;Ljava/lang/String;)V
 *   Lcom/tencent/mm/modelsimple/d1;->onGYNetEnd(IIILjava/lang/String;Lcom/tencent/mm/network/y0;[B)V
 *       => the self-revoke network scene.
 *
 * Blocking is done by skipping the original body, which is what deletes the message row. The
 * earlier Zygisk build skipped the same bodies; only the hooking engine changed.
 */
final class RevokeHooks {

    private static final String REVOKE_ENTRY_CLASS = "l51.u";
    private static final String REVOKE_ENTRY_METHOD = "c";
    private static final String REVOKE_ENTRY_REQ_CLASS = "com.tencent.mm.modelbase.p0";

    private static final String REVOKE_SCENE_CLASS = "com.tencent.mm.modelsimple.d1";
    private static final String SELF_REVOKE_ANCHOR = "onGYNetEnd";
    private static final String MSG_INFO_CLASS = "com.tencent.mm.storage.e9";
    private static final String NET_SCENE_RESP_CLASS = "com.tencent.mm.network.y0";

    /**
     * Scene instance -> true, for scenes this module created. Identity tracking is used because
     * 8.0.79's storage.e9 has no talker()/msgId() accessor (all 119 methods were enumerated), so
     * reading the message back out of the scene is not possible - and not needed.
     */
    private static final Map<Object, Boolean> PENDING =
            Collections.synchronizedMap(new WeakHashMap<Object, Boolean>());

    private RevokeHooks() {}

    static void install(ClassLoader cl) {
        installReceive(cl);
        installSelf(cl);
    }

    /** "Someone else's message was recalled" path. */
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
                            Object talker = param.args[0];
                            Object serverId = param.args[1];
                            // Skipping the body keeps the message row: this method is what
                            // rewrites/deletes it on a revoke notification.
                            param.setResult(null);
                            XposedBridge.log("[WeLatch] recv revoke blocked talker=" + talker
                                    + " id=" + serverId);
                            Notice.show("撤回了一条消息（已保留）");
                        }
                    });
            XposedBridge.log("[WeLatch] receive hook ok");
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] receive hook FAILED: " + t);
        }
    }

    /** "My own message was recalled" path: the network scene deletes it locally after onGYNetEnd. */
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
                            if (param.thisObject != null) {
                                PENDING.put(param.thisObject, Boolean.TRUE);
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
                            Boolean tracked = PENDING.remove(param.thisObject);
                            if (tracked == null || errType != 0 || errCode != 0) {
                                return;
                            }
                            // The skipped body also finishes the scene queue; without that the
                            // pending scene entry stays forever, so replay just that part.
                            try {
                                completeScene(param.thisObject, errType, errCode,
                                        (String) param.args[3]);
                            } catch (Throwable t) {
                                XposedBridge.log("[WeLatch] scene completion failed, "
                                        + "letting WeChat handle it: " + t);
                                return;
                            }
                            param.setResult(null);
                            XposedBridge.log("[WeLatch] self revoke blocked");
                            Notice.show("撤回了一条消息（已保留）");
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
