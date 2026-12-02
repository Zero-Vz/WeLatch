package com.silentguard.welatch.xposed;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * WeChat 8.0.79 message storage, mapped by reading the DEX instead of guessing names.
 *
 * e9 is MsgInfo. Its fields are obfuscated, but e9.A1(e9) is a clone helper that copies every
 * field through one getter/setter pair, which yields the exact list - and the order matches the
 * "msgId / msgSvrId / type / createTime / talker / flag / content" line that convertFrom() logs:
 *
 *   getMsgId -> setMsgId(long)   I0 -> n1(long) msgSvrId   getType -> setType(int)
 *   M0 -> r1(int) flag           C0 -> j1(int) status      getCreateTime -> a1(long)
 *   N0 -> s1(String) talker      j  -> Z0(String) content  A0 -> g1(String)
 *   J0 -> p1(String)             U0 -> v1(String)
 *
 * "content" is pinned by l51.u.c(): right before persisting, it calls Z0(String) and setType(int)
 * on the message it is about to replace.
 *
 * f9 is the message table:
 *   E3(String talker, long svrId) -> e9     find one message; also the earliest point where a
 *                                          storage instance is available
 *   ee(long msgId, e9 msg, boolean) -> int  the row update that swaps the message for the tip -
 *                                          this is the call we block
 *   Ic / lb / hb / xc / Mc(e9)              insert paths, tried in order
 */
final class MsgStore {

    static final String MSG_CLASS = "com.tencent.mm.storage.e9";
    static final String STORE_CLASS = "com.tencent.mm.storage.f9";

    static final int TYPE_SYSTEM = 10000;
    private static final String SUFFIX = "（已保留）";

    /** getter, setter, parameter type */
    private static final Object[][] FIELDS = {
            {"getMsgId", "setMsgId", long.class},
            {"I0", "n1", long.class},           // msgSvrId
            {"getType", "setType", int.class},
            {"M0", "r1", int.class},            // flag
            {"C0", "j1", int.class},            // status
            {"getCreateTime", "a1", long.class},
            {"N0", "s1", String.class},         // talker
            {"j", "Z0", String.class},          // content
            {"A0", "g1", String.class},
            {"J0", "p1", String.class},
            {"U0", "v1", String.class},
    };

    /**
     * Insert paths in the order they are tried. xc() comes first because it is the only one that
     * also tells the UI: xc(msg) is WeChat's own processAddMsg path and compiles to
     * zc(msg, false), which inserts the row and then calls doNotify() plus
     * c1(new op3.l0(talker, "insert", msg, flag)) - the pair that makes a new message appear
     * without waiting for a conversation reload. Ic/lb/Mc only write the table.
     */
    private static final String[] INSERT_METHODS = {"xc", "Ic", "lb", "Mc"};

    private static volatile String lastInsertMethod = "";

    static String lastInsertMethod() {
        return lastInsertMethod;
    }

    private static Class<?> msgClass;
    private static volatile Object store;

    /** msgId -> the row instance, kept only so a vanished message can be rebuilt */
    private static final Map<Long, Object> ROWS = new LinkedHashMap<Long, Object>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Object> eldest) {
            return size() > 64;
        }
    };

    private MsgStore() {}

    static void bind(ClassLoader cl) {
        try {
            msgClass = XposedHelpers.findClass(MSG_CLASS, cl);
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] MsgInfo class missing: " + t);
        }
    }

    static boolean ready() {
        return msgClass != null;
    }

    static Class<?> msgClass() {
        return msgClass;
    }

    static Object store() {
        return store;
    }

    /** Called from the E3 hook: the message was just loaded, before any revoke mutates it. */
    static void onFetched(Object storage, Object msg) {
        store = storage;
        long id = msgIdOf(msg);
        if (id == 0L) return;
        synchronized (ROWS) {
            ROWS.put(id, msg);
        }
    }

    static Object rowFor(long msgId) {
        synchronized (ROWS) {
            return ROWS.get(msgId);
        }
    }

    static long msgIdOf(Object msg) {
        try {
            Object v = XposedHelpers.callMethod(msg, "getMsgId");
            return v instanceof Long ? (Long) v : 0L;
        } catch (Throwable t) {
            return 0L;
        }
    }

    static String talkerOf(Object msg) {
        return callString(msg, "N0");
    }

    static String contentOf(Object msg) {
        return callString(msg, "j");
    }

    static int typeOf(Object msg) {
        try {
            Object v = XposedHelpers.callMethod(msg, "getType");
            return v instanceof Integer ? (Integer) v : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * A revoke tip is recognised by its text, not by its type: the type is only set to 10000 a
     * few instructions earlier in the same method, and hard-coding that value would silently
     * stop blocking if this build uses a different system type - which would lose messages
     * instead of merely missing the tip.
     */
    static boolean isRevokeTip(Object msg) {
        String content = contentOf(msg);
        return content != null && content.contains("撤回");
    }

    /** Copy of a message, new row id, everything else intact. */
    static Object duplicate(Object source) {
        Object copy = XposedHelpers.newInstance(msgClass);
        for (Object[] field : FIELDS) {
            try {
                Object value = XposedHelpers.callMethod(source, (String) field[0]);
                if (value == null) continue;
                Method setter = findSetter((String) field[1], (Class<?>) field[2]);
                setter.invoke(copy, value);
            } catch (Throwable ignored) {
                // A pair this build does not have is left at its default.
            }
        }
        setLong(copy, "setMsgId", 0L);
        return copy;
    }

    /** The tip row: duplicate of what WeChat built, as a fresh system message with our suffix. */
    static Object buildTip(Object source, String text) {
        Object tip = duplicate(source);
        setLong(tip, "n1", 0L);            // msgSvrId: the tip is local, never synced
        setLong(tip, "a1", System.currentTimeMillis());
        setInt(tip, "setType", TYPE_SYSTEM);
        setString(tip, "Z0", text);
        return tip;
    }

    static String withSuffix(String tipText) {
        return tipText + SUFFIX;
    }

    static boolean hasSuffix(String tipText) {
        return tipText != null && tipText.endsWith(SUFFIX);
    }

    /** Rewrites the text of a message object, used to adjust the tip WeChat is about to insert. */
    static void setContent(Object msg, String text) {
        setString(msg, "Z0", text);
    }

    /**
     * A row id is only valid when positive; -1 and 0 are the failure codes the storage uses.
     * Trying the next signature on failure is what turns "insert returned -1" into a real row.
     */
    static long insert(Object storage, Object msg) {
        Throwable last = null;
        for (String name : INSERT_METHODS) {
            try {
                Object result = XposedHelpers.callMethod(storage, name, msg);
                long id = result instanceof Number ? ((Number) result).longValue() : 0L;
                if (id > 0L) {
                    lastInsertMethod = name;
                    return id;
                }
                XposedBridge.log("[WeLatch] insert via " + name + " returned " + id);
            } catch (Throwable t) {
                last = t;
                XposedBridge.log("[WeLatch] insert via " + name + " threw: " + t);
            }
        }
        throw new IllegalStateException("no insert path produced a row id", last);
    }

    // ── reflection helpers ───────────────────────────────────────────────────

    private static String callString(Object target, String getter) {
        try {
            Object v = XposedHelpers.callMethod(target, getter);
            return v instanceof String ? (String) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void setString(Object target, String setter, String value) {
        try {
            findSetter(setter, String.class).invoke(target, value);
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] " + setter + " failed: " + t);
        }
    }

    private static void setInt(Object target, String setter, int value) {
        try {
            findSetter(setter, int.class).invoke(target, value);
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] " + setter + " failed: " + t);
        }
    }

    private static void setLong(Object target, String setter, long value) {
        try {
            findSetter(setter, long.class).invoke(target, value);
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] " + setter + " failed: " + t);
        }
    }

    /**
     * XposedHelpers.findMethodExact only calls getDeclaredMethod on the class it is given, and most
     * MsgInfo setters are declared two levels up: e9 extends ny0.q3 extends hn.c8, and setMsgId /
     * setType / n1 / a1 live in hn.c8. Looking them up on e9 threw NoSuchMethodError, so the copy
     * kept its original row id and the first insert came back -1.
     */
    private static Method findSetter(String name, Class<?> type) throws NoSuchMethodException {
        for (Class<?> c = msgClass; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method method = c.getDeclaredMethod(name, type);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                // keep walking up
            }
        }
        throw new NoSuchMethodException(msgClass.getName() + "#" + name + "(" + type + ")");
    }
}
