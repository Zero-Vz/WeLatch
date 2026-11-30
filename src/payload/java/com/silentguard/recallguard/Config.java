package com.silentguard.recallguard;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Reads the WebUI switch from the host app's private files. */
final class Config {
    private static long lastModified = -1L;
    private static boolean cached = true;

    static boolean enabled() {
        File file = new File(getDataDir(), "files/recall_guard/config");
        long mtime = file.lastModified();
        if (mtime == lastModified) return cached;
        lastModified = mtime;
        cached = read(file);
        return cached;
    }

    private static boolean read(File file) {
        try {
            if (!file.isFile()) return true; // fail open: keep protection until told otherwise
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                if (line.startsWith("anti_recall=")) {
                    return !"0".equals(line.substring("anti_recall=".length()).trim());
                }
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    static String getDataDir() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            Object info = app.getClass().getMethod("getApplicationInfo").invoke(app);
            java.lang.reflect.Field field = info.getClass().getField("dataDir");
            return (String) field.get(info);
        } catch (Throwable ignored) {
            return "/data/data/com.tencent.mm";
        }
    }
}
