package com.silentguard.welatch.bridge;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Minimal XposedHelpers-style facade over the LSPlant HookBridge. */
public final class Hooks {
    private Hooks() {}

    public static Class<?> findClass(String name, ClassLoader cl) throws ClassNotFoundException {
        return Class.forName(name, false, cl);
    }

    public static HookBridge.Handle findAndHookMethod(
            String className, ClassLoader cl, String methodName,
            Class<?>[] paramTypes, HookBridge.Callback callback) throws Exception {
        Class<?> cls = findClass(className, cl);
        Method m = cls.getDeclaredMethod(methodName, paramTypes);
        return HookBridge.hook(m, callback);
    }

    public static HookBridge.Handle findAndHookMethod(
            Class<?> cls, String methodName, Class<?>[] paramTypes,
            HookBridge.Callback callback) throws Exception {
        Method m = cls.getDeclaredMethod(methodName, paramTypes);
        return HookBridge.hook(m, callback);
    }

    public static HookBridge.Handle findAndHookConstructor(
            String className, ClassLoader cl, Class<?>[] paramTypes,
            HookBridge.Callback callback) throws Exception {
        Class<?> cls = findClass(className, cl);
        Constructor<?> c = cls.getDeclaredConstructor(paramTypes);
        return HookBridge.hook(c, callback);
    }

    /** Find a no-arg method by name walking up the class hierarchy (for reflection helpers). */
    public static Method findMethodNoArgs(Object target, String name) throws NoSuchMethodException {
        Class<?> c = target.getClass();
        while (c != null && c != Object.class) {
            try {
                Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchMethodException(name);
    }
}
