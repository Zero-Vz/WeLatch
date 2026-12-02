package com.silentguard.welatch;

import com.silentguard.welatch.bridge.HookBridge;
import com.silentguard.welatch.bridge.Hooks;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.WeakHashMap;

/**
 * Version-specific targets for WeChat 8.0.79_3182 Play.
 * Verified against the supplied base.apk, classes7.dex / classes9.dex.
 */
final class RevokeHooks {
    private static final String REVOKE_ENTRY_CLASS = "l51.u";
    private static final String REVOKE_ENTRY_METHOD = "c";
    private static final String REVOKE_ENTRY_REQ_CLASS = "com.tencent.mm.modelbase.p0";

    private static final String REVOKE_SCENE_CLASS = "com.tencent.mm.modelsimple.d1";
    private static final String MSG_INFO_CLASS = "com.tencent.mm.storage.e9";
    private static final String NET_SCENE_RESP_CLASS = "com.tencent.mm.network.y0";

    private static final WeakHashMap<Object, MsgRef> pending = new WeakHashMap<>();

    private static final class MsgRef {
        final String talker;
        final long serverId;
        MsgRef(String talker, long serverId) {
            this.talker = talker;
            this.serverId = serverId;
        }
    }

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
                            RecallNotifier.onBlocked();
                            Status.blocked();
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
                            if (msg == null) return;
                            try {
                                String talker = (String) call(msg, "N0");
                                Object id = call(msg, "I0");
                                long serverId = id instanceof Number ? ((Number) id).longValue() : 0L;
                                pending.put(param.thisObject, new MsgRef(talker, serverId));
                            } catch (Throwable ignored) {
                            }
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
                            MsgRef ref = pending.remove(param.thisObject);
                            Status.markSelfCall(errType, errCode, ref != null);
                            if (!Config.enabled()) return;
                            if (errType != 0 || errCode != 0) return;
                            if (ref == null) return;
                            try {
                                completeScene(param.thisObject, errType, errCode, (String) param.args[3]);
                            } catch (Throwable t) {
                                return; // keep WeChat's original path if callback completion fails
                            }
                            RecallNotifier.onBlocked();
                            Status.blocked();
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

    private static Object call(Object target, String name) throws Exception {
        Method m = Hooks.findMethodNoArgs(target, name);
        return m.invoke(target);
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
