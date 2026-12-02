package com.silentguard.welatch.bridge;

import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;

/**
 * Lightweight LSPlant-backed hook API. Native registers the two native methods on this class
 * and calls MethodHook.callback(Object[]) as the replacement for every hooked method.
 */
public final class HookBridge {
    private HookBridge() {}

    static native Method nativeHook(Executable target, Object hooker, Method callback);

    static native boolean nativeDeoptimize(Executable target);

    /** Install a hook on member. Returns a handle that can invoke the original. */
    public static Handle hook(Member member, Callback callback) {
        MethodHook hooker = new MethodHook(member, callback);
        Executable executable = (Executable) member;
        Method backup = nativeHook(executable, hooker, CALLBACK_METHOD);
        // LSPlant returns null when it cannot hook the method. Failing loudly keeps status.json
        // honest: a "hooked" checkbox must never be ticked by a hook that was never installed.
        if (backup == null) {
            throw new IllegalStateException("engine rejected "
                    + member.getDeclaringClass().getName() + "." + member.getName());
        }
        hooker.backup = backup;
        return new Handle(hooker);
    }

    private static final Method CALLBACK_METHOD;
    static {
        Method m = null;
        try { m = MethodHook.class.getDeclaredMethod("callback", Object[].class); }
        catch (Throwable ignored) {}
        CALLBACK_METHOD = m;
    }

    public interface Callback {
        void before(Param param);
        void after(Param param);
    }

    public static final class Param {
        public final Member member;
        public final Object thisObject;
        public final Object[] args;
        public Object result;
        public Throwable throwable;
        public boolean skipOriginal;

        Param(Member member, Object thisObject, Object[] args) {
            this.member = member;
            this.thisObject = thisObject;
            this.args = args;
        }
    }

    /** Calls the original method through the LSPlant backup. */
    public static final class Handle {
        private final MethodHook hooker;
        Handle(MethodHook hooker) { this.hooker = hooker; }
        public Object invokeOriginal(Object thisObject, Object... args) {
            return hooker.invokeOriginal(thisObject, args);
        }
    }

    /** The hooker object handed to LSPlant. Must expose callback(Object[]). */
    public static final class MethodHook {
        private final Member member;
        private final Callback callback;
        private Method backup;

        public MethodHook(Member member, Callback callback) {
            this.member = member;
            this.callback = callback;
        }

        /** LSPlant-required signature: public Object callback(Object[] args). */
        @SuppressWarnings("unused")
        public Object callback(Object[] rawArgs) {
            Object[] all = rawArgs == null ? new Object[0] : rawArgs;
            boolean isStatic = member instanceof Method
                    && Modifier.isStatic(((Method) member).getModifiers());
            Object receiver = isStatic ? null : (all.length > 0 ? all[0] : null);
            Object[] args = isStatic ? all : Arrays.copyOfRange(all, 1, all.length);
            Param param = new Param(member, receiver, args);
            try {
                callback.before(param);
            } catch (Throwable t) {
                // A hook callback must never throw into the host: a foreign exception escaping
                // WeChat's revoke handler aborts work the app still expects. Log it, drop any
                // half-applied skip, and let the original body run.
                HookLog.error("before " + describe() + ": " + t);
                param.skipOriginal = false;
            }
            if (!param.skipOriginal && param.throwable == null) {
                try {
                    param.result = invokeOriginal(receiver, args);
                } catch (Throwable t) {
                    // The original method's own failure belongs to the host, not to us.
                    param.throwable = t;
                }
            }
            try {
                callback.after(param);
            } catch (Throwable t) {
                HookLog.error("after " + describe() + ": " + t);
            }
            if (param.throwable != null) {
                if (param.throwable instanceof RuntimeException) throw (RuntimeException) param.throwable;
                if (param.throwable instanceof Error) throw (Error) param.throwable;
                throw new RuntimeException(param.throwable);
            }
            return param.result;
        }

        private String describe() {
            return member.getDeclaringClass().getName() + "." + member.getName();
        }

        Object invokeOriginal(Object receiver, Object[] args) {
            if (backup == null) return null;
            try {
                return backup.invoke(receiver, args);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException) throw (RuntimeException) cause;
                if (cause instanceof Error) throw (Error) cause;
                throw new RuntimeException(cause != null ? cause : e);
            } catch (IllegalAccessException e) {
                throw new RuntimeException(e);
            }
        }
    }
}
