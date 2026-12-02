package com.silentguard.welatch;

import com.silentguard.welatch.bridge.HookBridge;
import com.silentguard.welatch.bridge.Hooks;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Version-specific targets for WeChat 8.0.79_3182 Play, verified against the supplied
 * base.apk. Confirmed in classes9.dex / classes7.dex / classes13.dex:
 *
 *   Ll51/u;->c(Ljava/lang/String;JLcom/tencent/mm/modelbase/p0;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V
 *       instance, void, and the only method that references the format string
 *       "doRevokeMsg xmlSrvMsgId=%d talker=%s isGet=%s". Received-revoke entry.
 *
 *   Lcom/tencent/mm/modelsimple/d1;-><init>(Lcom/tencent/mm/storage/e9;Ljava/lang/String;Ljava/lang/String;)V
 *   Lcom/tencent/mm/modelsimple/d1;->onGYNetEnd(IIILjava/lang/String;Lcom/tencent/mm/network/y0;[B)V
 *       the self-revoke network scene.
 */
final class RevokeHooks {
    private static final String REVOKE_ENTRY_CLASS = "l51.u";
    private static final String REVOKE_ENTRY_METHOD = "c";
    private static final String REVOKE_ENTRY_REQ_CLASS = "com.tencent.mm.modelbase.p0";

    private static final String REVOKE_SCENE_CLASS = "com.tencent.mm.modelsimple.d1";
    private static final String MSG_INFO_CLASS = "com.tencent.mm.storage.e9";
    private static final String NET_SCENE_RESP_CLASS = "com.tencent.mm.network.y0";

    /**
     * Scene instance -> a short description of the message it was built for.
     *
     * Earlier versions read the talker and message id through {@code e9.N0()} / {@code e9.I0()}.
     * 8.0.79's {@code com.tencent.mm.storage.e9} has neither method (all 119 methods verified),
     * so every lookup threw, the map stayed empty, onGYNetEnd bailed out at "no pending ref" and
     * self-revokes were silently never blocked. Identity tracking needs no accessors at all.
     */
    private static final Map<Object, String> pending =
            Collections.synchronizedMap(new WeakHashMap<Object, String>());

    static void install(ClassLoader cl) {
        try {
            Class<?> req = Hooks.findClass(REVOKE_ENTRY_REQ_CLASS, cl);
            Hooks.findAndHookMethod(
                    REVOKE_ENTRY_CLASS, cl, REVOKE_ENTRY_METHOD,
                    new Class<?>[]{String.class, long.class, req,
                            String.class, String.class, String.class},
                    new HookBridge.Callback() {
                        @Override
                        public void before(HookBridge.Param param) {
                            String talker = (String) param.args[0];
                            long serverId = (Long) param.args[1];
                            Status.markEntryCall(talker + "/" + serverId);
                            if (!Config.enabled()) return;
                            // Count first, notify second: a notification failure must never
                            // swallow the block it was describing.
                            Status.blocked();
                            RecallNotifier.onBlocked();
                            // Skip WeChat's revoke body: the original message row stays intact.
                            param.skipOriginal = true;
                            param.result = null;
                        }
                        @Override
                        public void after(HookBridge.Param param) {}
                    });
            Status.markEntry(true);
        } catch (Throwable t) {
            Status.markEntry(false);
            Status.error("entry hook: " + t);
        }

        try {
            Class<?> msgInfo = Hooks.findClass(MSG_INFO_CLASS, cl);
            Class<?> resp = Hooks.findClass(NET_SCENE_RESP_CLASS, cl);

            Hooks.findAndHookConstructor(
                    REVOKE_SCENE_CLASS, cl,
                    new Class<?>[]{msgInfo, String.class, String.class},
                    new HookBridge.Callback() {
                        @Override
                        public void before(HookBridge.Param param) {
                            Object msg = param.args[0];
                            String kind = msg == null ? "null" : msg.getClass().getSimpleName();
                            pending.put(param.thisObject, kind);
                        }
                        @Override
                        public void after(HookBridge.Param param) {}
                    });

            Hooks.findAndHookMethod(
                    REVOKE_SCENE_CLASS, cl, "onGYNetEnd",
                    new Class<?>[]{int.class, int.class, int.class, String.class, resp, byte[].class},
                    new HookBridge.Callback() {
                        @Override
                        public void before(HookBridge.Param param) {
                            int errType = (Integer) param.args[0];
                            int errCode = (Integer) param.args[1];
                            String tracked = pending.remove(param.thisObject);
                            Status.markSelfCall(errType, errCode, tracked);
                            if (!Config.enabled()) return;
                            if (errType != 0 || errCode != 0) return;
                            if (tracked == null) return;
                            try {
                                completeScene(param.thisObject, errType, errCode, (String) param.args[3]);
                            } catch (Throwable t) {
                                // Keep WeChat's own path when the scene queue cannot be finished.
                                Status.error("self complete: " + t);
                                return;
                            }
                            Status.blocked();
                            RecallNotifier.onBlocked();
                            param.skipOriginal = true;
                            param.result = null;
                        }
                        @Override
                        public void after(HookBridge.Param param) {}
                    });
            Status.markSelf(true);
        } catch (Throwable t) {
            Status.markSelf(false);
            Status.error("self hook: " + t);
        }
    }

    /** Replicates the scene queue completion that the skipped original body performs at its end. */
    private static void completeScene(Object scene, int errType, int errCode, String wording) throws Exception {
        Class<?> c = scene.getClass();
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isInterface(f.getType().getModifiers())) continue;
                Method callback = null;
                for (Method m : f.getType().getDeclaredMethods()) {
                    if ("onSceneEnd".equals(m.getName()) && m.getParameterTypes().length == 4) {
                        callback = m;
                        break;
                    }
                }
                if (callback == null) continue;
                f.setAccessible(true);
                callback.setAccessible(true);
                callback.invoke(f.get(scene), errType, errCode, wording, scene);
                return;
            }
            c = c.getSuperclass();
        }
        throw new NoSuchMethodException("onSceneEnd callback");
    }
}
