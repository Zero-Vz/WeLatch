package com.silentguard.welatch.xposed;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;

import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Message storage access, mapped per WeChat build from its DEX (never guessed).
 *
 * Both known builds keep the same structure, only the obfuscated names move:
 *
 *   8.0.79  revoke l51.u.c   storage com.tencent.mm.storage.f9   msg com.tencent.mm.storage.e9
 *           fetch E3         update ee                           cleanup l51.r
 *   8.0.80  revoke c61.t.c   storage com.tencent.mm.storage.g9   msg com.tencent.mm.storage.f9
 *           fetch k4         update Nd                           cleanup c61.q
 *
 * Names for 8.0.80 come from disassembling c61.t.c (k4 -> A1 -> set content/type -> Nd -> event)
 * and from the clone helper f9.A1, whose getter/setter pairs reveal each field.
 */
final class MsgStore {

    static final int TYPE_SYSTEM = 10000;
    /**
     * What WeChat itself writes into field_type for a locally generated system tip: the low 16
     * bits are 10000, the upper bits are its local-tip flags. f9.W2() checks exactly this value,
     * and the message table queries only special-case a plain 10000 ("not (type = 10000 and
     * isSend != 2)"), so a tip stored as plain 10000 is filtered out on reload.
     */
    static final int TYPE_TIP = 0x10002710;
    private static final String SUFFIX = "（已保留）";

    static final class Profile {
        final String name;
        final String revokeClass;
        final String storageClass;
        final String msgClass;
        final String fetchMethod;
        final String updateMethod;
        final String cleanupClass;
        final String[] insertMethods;
        final String cloneMethod;
        final String setCreateTime;
        final String getTalker, setTalker;
        final String getContent, setContent;
        final String getSvrId, setSvrId;

        Profile(String name, String revokeClass, String storageClass, String msgClass,
                String fetchMethod, String updateMethod, String cleanupClass,
                String[] insertMethods, String cloneMethod, String setCreateTime,
                String getTalker, String setTalker,
                String getContent, String setContent,
                String getSvrId, String setSvrId) {
            this.name = name;
            this.revokeClass = revokeClass;
            this.storageClass = storageClass;
            this.msgClass = msgClass;
            this.fetchMethod = fetchMethod;
            this.updateMethod = updateMethod;
            this.cleanupClass = cleanupClass;
            this.insertMethods = insertMethods;
            this.cloneMethod = cloneMethod;
            this.setCreateTime = setCreateTime;
            this.getTalker = getTalker;
            this.setTalker = setTalker;
            this.getContent = getContent;
            this.setContent = setContent;
            this.getSvrId = getSvrId;
            this.setSvrId = setSvrId;
        }
    }

    private static final Profile P8080 = new Profile(
            "8.0.80", "c61.t", "com.tencent.mm.storage.g9", "com.tencent.mm.storage.f9",
            "k4", "Nd", "c61.q", new String[]{"Yb", "fc", "bc"}, "A1", "f1",
            "P0", "t1", "j", "c1", "I0", "p1");

    private static final Profile P8079 = new Profile(
            "8.0.79", "l51.u", "com.tencent.mm.storage.f9", "com.tencent.mm.storage.e9",
            "E3", "ee", "l51.r", new String[]{"xc", "Ic", "lb", "Mc"}, "A1", "a1",
            "N0", "s1", "j", "Z0", "I0", "n1");

    private static Profile profile;
    private static Class<?> msgClass;
    private static volatile Object store;

    /** msgId -> the row instance, kept so a vanished message can be rebuilt */
    private static final Map<Long, Object> ROWS = new LinkedHashMap<Long, Object>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Long, Object> eldest) {
            return size() > 64;
        }
    };

    /**
     * Snapshot of a message taken at fetch time. 8.0.80's revoke handler mutates the fetched row
     * in place (content, type) before calling the update that we intercept, so by the time the
     * update hook runs the row no longer describes the original message.
     */
    static final class Snapshot {
        final long msgId;
        final long svrId;
        final String talker;
        final int type;
        final String content;
        final long createTime;

        Snapshot(long msgId, long svrId, String talker, int type, String content, long createTime) {
            this.msgId = msgId;
            this.svrId = svrId;
            this.talker = talker;
            this.type = type;
            this.content = content;
            this.createTime = createTime;
        }
    }

    private static final Map<String, Snapshot> SNAPSHOTS = new LinkedHashMap<String, Snapshot>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Snapshot> eldest) {
            return size() > 128;
        }
    };
    private static final ThreadLocal<Snapshot> LAST_FETCH = new ThreadLocal<Snapshot>();

    private MsgStore() {}

    static String revokeClass() { return profile.revokeClass; }
    static String storageClass() { return profile.storageClass; }
    static String fetchMethod() { return profile.fetchMethod; }
    static String updateMethod() { return profile.updateMethod; }
    static String cleanupClass() { return profile.cleanupClass; }
    static String profileName() { return profile == null ? "?" : profile.name; }

    static void bind(ClassLoader cl) {
        profile = null;
        if (exists(cl, "c61.t")) {
            profile = P8080;
        } else if (exists(cl, "l51.u")) {
            profile = P8079;
        }
        if (profile == null) {
            XposedBridge.log("[WeLatch] no profile for this WeChat build");
            return;
        }
        try {
            msgClass = XposedHelpers.findClass(profile.msgClass, cl);
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] MsgInfo class " + profile.msgClass + " missing: " + t);
            return;
        }
        XposedBridge.log("[WeLatch] profile=" + profile.name
                + " revoke=" + profile.revokeClass
                + " storage=" + profile.storageClass
                + " msg=" + profile.msgClass);
    }

    private static boolean exists(ClassLoader cl, String name) {
        try {
            XposedHelpers.findClass(name, cl);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean ready() {
        return profile != null && msgClass != null;
    }

    static Class<?> msgClass() {
        return msgClass;
    }

    static Object store() {
        return store;
    }

    static void onFetched(Object storage, Object msg) {
        store = storage;
        long id = msgIdOf(msg);
        if (id == 0L) return;
        synchronized (ROWS) {
            ROWS.put(id, msg);
        }
        String talker = talkerOf(msg);
        Snapshot snap = new Snapshot(id, svrIdOf(msg), talker, rawTypeOf(msg),
                contentOf(msg), createTimeOf(msg));
        LAST_FETCH.set(snap);
        synchronized (SNAPSHOTS) {
            SNAPSHOTS.put(snapKey(talker, id), snap);
        }
    }

    private static String snapKey(String talker, long msgId) {
        return (talker == null ? "" : talker) + '#' + msgId;
    }

    static void clearLastFetch() {
        LAST_FETCH.remove();
    }

    /** The original message as it was loaded, before WeChat turned the row into a tip. */
    static Snapshot snapshotOf(String talker, long msgId) {
        Snapshot s = LAST_FETCH.get();
        if (s != null && s.msgId == msgId) return s;
        synchronized (SNAPSHOTS) {
            return SNAPSHOTS.get(snapKey(talker, msgId));
        }
    }

    static Object rowFor(long msgId) {
        synchronized (ROWS) {
            return ROWS.get(msgId);
        }
    }

    /*
     * Fields carry the database column names (field_msgId, field_msgSvrId, field_type,
     * field_createTime, field_talker, field_content) and stay the same across WeChat builds,
     * while the accessor methods get renamed each release. Read the field first, use the
     * version's accessor only as a fallback.
     */
    static long msgIdOf(Object msg) {
        Object v = field(msg, "field_msgId");
        if (v instanceof Long) return (Long) v;
        v = invoke(msg, "getMsgId");
        return v instanceof Long ? (Long) v : 0L;
    }

    static String talkerOf(Object msg) {
        Object v = field(msg, "field_talker");
        if (v instanceof String) return (String) v;
        v = invoke(msg, profile.getTalker);
        return v instanceof String ? (String) v : null;
    }

    /**
     * Reads the content field directly. 8.0.80's f9.j() override parses voice/video payloads
     * before returning, which the tip preview does not need and should not risk.
     */
    static String contentOf(Object msg) {
        Object v = field(msg, "field_content");
        if (v instanceof String) return (String) v;
        v = invoke(msg, profile.getContent);
        return v instanceof String ? (String) v : null;
    }

    static long svrIdOf(Object msg) {
        Object v = field(msg, "field_msgSvrId");
        if (v instanceof Long) return (Long) v;
        v = invoke(msg, profile.getSvrId);
        return v instanceof Long ? (Long) v : 0L;
    }

    static int rawTypeOf(Object msg) {
        Object v = field(msg, "field_type");
        if (v instanceof Integer) return (Integer) v;
        v = invoke(msg, "getType");
        return v instanceof Integer ? (Integer) v : -1;
    }

    /** The real type lives in the low 16 bits; the upper bits are WeChat's local flags. */
    static int typeOf(Object msg) {
        return rawTypeOf(msg) & 0xFFFF;
    }

    static long createTimeOf(Object msg) {
        Object v = field(msg, "field_createTime");
        if (v instanceof Long) return (Long) v;
        v = invoke(msg, "getCreateTime");
        return v instanceof Long ? (Long) v : 0L;
    }

    static boolean isRevokeTip(Object msg) {
        String content = contentOf(msg);
        return content != null && content.contains("撤回");
    }

    static String withSuffix(String tipText) {
        return tipText + SUFFIX;
    }

    static boolean hasSuffix(String tipText) {
        return tipText != null && tipText.endsWith(SUFFIX);
    }

    static void setContent(Object msg, String text) {
        setter(msg, profile.setContent, String.class, text);
        if (!text.equals(contentOf(msg))) {
            fieldSet(msg, "field_content", text);
        }
    }

    /**
     * Copy of a message. WeChat's own clone helper copies every field; the manual fallback runs
     * when a build moves that helper.
     */
    static Object cloneMsg(Object src) {
        try {
            Object c = XposedHelpers.callStaticMethod(msgClass, profile.cloneMethod, src);
            if (c != null && msgClass.isInstance(c)) return c;
        } catch (Throwable ignored) {
            // fall through
        }
        try {
            Object c = XposedHelpers.newInstance(msgClass);
            copy(src, c, "getMsgId", "setMsgId", long.class);
            copy(src, c, profile.getSvrId, profile.setSvrId, long.class);
            copy(src, c, "getType", "setType", int.class);
            copy(src, c, "getCreateTime", profile.setCreateTime, long.class);
            copy(src, c, profile.getTalker, profile.setTalker, String.class);
            copy(src, c, profile.getContent, profile.setContent, String.class);
            return c;
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] clone failed: " + t);
            return null;
        }
    }

    private static void copy(Object src, Object dst, String getter, String setter,
                             Class<?> type) {
        try {
            Object value = invoke(src, getter);
            if (value == null) return;
            setter(dst, setter, type, value);
        } catch (Throwable ignored) {
            // optional field
        }
    }

    /**
     * The tip row: WeChat's own tip text plus the original content preview, placed directly
     * below the message it belongs to. The row is stored with WeChat's own local-tip type so
     * the chat queries treat it like a native revoke tip, and its createTime is one second
     * after the message so ORDER BY createTime always keeps it below, never tied above.
     */
    static Object buildTip(Object tipSource, Object originalRow, Snapshot original, String text) {
        Object tip = cloneMsg(tipSource);
        if (tip == null) tip = XposedHelpers.newInstance(msgClass);
        setter(tip, "setMsgId", long.class, 0L);
        fieldSet(tip, "field_msgId", 0L);
        setter(tip, profile.setSvrId, long.class, 0L);
        fieldSet(tip, "field_msgSvrId", 0L);
        setter(tip, "setType", int.class, TYPE_TIP);
        fieldSet(tip, "field_type", TYPE_TIP);
        setContent(tip, text);
        long createTime = original != null ? original.createTime : createTimeOf(originalRow);
        if (createTime <= 0L) createTime = System.currentTimeMillis() / 1000L;
        else createTime += 1L;
        setter(tip, profile.setCreateTime, long.class, createTime);
        fieldSet(tip, "field_createTime", createTime);
        return tip;
    }

    /**
     * Copy of what the message was before WeChat rewrote its row into the tip; used when the
     * original row vanished and has to be put back.
     */
    static Object restoreCopy(Object template, Snapshot original) {
        Object c = cloneMsg(template);
        if (c == null || original == null) return c;
        setter(c, "setMsgId", long.class, 0L);
        fieldSet(c, "field_msgId", 0L);
        setter(c, profile.setSvrId, long.class, original.svrId);
        fieldSet(c, "field_msgSvrId", original.svrId);
        setter(c, "setType", int.class, original.type);
        fieldSet(c, "field_type", original.type);
        setContent(c, original.content);
        setter(c, profile.setCreateTime, long.class, original.createTime);
        fieldSet(c, "field_createTime", original.createTime);
        return c;
    }

    static String previewOf(Snapshot original) {
        if (original == null) return null;
        return preview(original.type, original.content);
    }

    /**
     * Content preview appended to the tip: text is quoted, media and app messages get WeChat's
     * usual bracketed label.
     */
    static String previewOf(Object row) {
        if (row == null) return null;
        return preview(typeOf(row), contentOf(row));
    }

    private static String preview(int rawType, String content) {
        int type = rawType & 0xFFFF;
        switch (type) {
            case 1: {
                String text = content;
                if (text == null) return null;
                text = text.replace('\n', ' ').replace('\r', ' ').trim();
                if (text.isEmpty()) return null;
                return "\"" + text + "\"";
            }
            case 3:
                return "[图片]";
            case 34:
                return "[语音]";
            case 43:
                return "[视频]";
            case 47:
                return "[表情]";
            case 42:
                return "[名片]";
            case 48:
                return "[位置]";
            case 49:
                return appMsgPreview(content);
            case 10000:
                return "[系统消息]";
            default:
                return "[消息]";
        }
    }

    private static String appMsgPreview(String xml) {
        int type = parseAppType(xml);
        switch (type) {
            case 3:
                return "[音乐]";
            case 4:
                return "[视频]";
            case 6:
                return "[文件]";
            case 19:
                return "[聊天记录]";
            case 33:
            case 36:
                return "[小程序]";
            case 51:
                return "[视频号]";
            case 53:
            case 57:
                return "[引用]";
            case 2000:
                return "[转账]";
            case 2001:
                return "[红包]";
            default:
                return "[链接]";
        }
    }

    private static int parseAppType(String xml) {
        if (xml == null) return -1;
        try {
            int a = xml.indexOf("<type>");
            if (a < 0) return -1;
            a += 6;
            int b = xml.indexOf("</type>", a);
            if (b <= a) return -1;
            return Integer.parseInt(xml.substring(a, b).trim());
        } catch (Throwable t) {
            return -1;
        }
    }

    private static volatile String lastInsertMethod = "";

    static String lastInsertMethod() {
        return lastInsertMethod;
    }

    /**
     * Insert paths in order. The first one is WeChat's own processAddMsg insert, which writes the
     * row and then notifies the UI (doNotify + k1/c1 with an "insert" event); the others only
     * write the table.
     */
    static long insert(Object storage, Object msg) {
        Throwable last = null;
        for (String name : profile.insertMethods) {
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

    private static Object field(Object target, String name) {
        if (target == null) return null;
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                // keep walking up
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static void fieldSet(Object target, String name, Object value) {
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                // keep walking up
            } catch (Throwable t) {
                XposedBridge.log("[WeLatch] field " + name + " failed: " + t);
                return;
            }
        }
    }

    private static Object invoke(Object target, String name) {
        if (target == null || name == null) return null;
        try {
            Method m = findAccessor(target.getClass(), name, new Class<?>[0]);
            return m.invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void setter(Object target, String name, Class<?> type, Object value) {
        try {
            findAccessor(target.getClass(), name, type).invoke(target, value);
        } catch (Throwable t) {
            XposedBridge.log("[WeLatch] " + name + " failed: " + t);
        }
    }

    /** Walk the hierarchy: most MsgInfo accessors live in a superclass. */
    private static Method findAccessor(Class<?> start, String name, Class<?>... types)
            throws NoSuchMethodException {
        for (Class<?> c = start; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, types);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                // keep walking up
            }
        }
        throw new NoSuchMethodException(start.getName() + "#" + name);
    }
}
