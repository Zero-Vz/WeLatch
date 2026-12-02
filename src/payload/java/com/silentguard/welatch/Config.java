package com.silentguard.welatch;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Reads the WebUI config from the host app's private files. */
final class Config {
    private static long lastModified = -1L;
    private static boolean cachedEnabled = true;
    private static String cachedStyle = "dim";

    private static File configFile() {
        return new File(getDataDir(), "files/welatch/config");
    }

    private static void refresh() {
        File file = configFile();
        long mtime = file.lastModified();
        if (mtime == lastModified) return;
        lastModified = mtime;
        boolean enabled = true;
        String style = "dim";
        try {
            if (file.isFile()) {
                for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                    if (line.startsWith("anti_recall=")) {
                        enabled = !"0".equals(line.substring("anti_recall=".length()).trim());
                    } else if (line.startsWith("recall_style=")) {
                        String v = line.substring("recall_style=".length()).trim();
                        if (v.equals("dim") || v.equals("icon") || v.equals("text")) style = v;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        cachedEnabled = enabled;
        cachedStyle = style;
    }

    static boolean enabled() {
        refresh();
        return cachedEnabled;
    }

    /** One of: dim, icon, text. */
    static String style() {
        refresh();
        return cachedStyle;
    }

    private static volatile String cachedDataDir = null;

    static String getDataDir() {
        String cached = cachedDataDir;
        if (cached != null) return cached;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            Object info = app.getClass().getMethod("getApplicationInfo").invoke(app);
            java.lang.reflect.Field field = info.getClass().getField("dataDir");
            String dir = (String) field.get(info);
            if (dir != null && !dir.isEmpty()) {
                cachedDataDir = dir;
                return dir;
            }
        } catch (Throwable ignored) {
        }
        return "/data/data/com.tencent.mm";
    }
}
