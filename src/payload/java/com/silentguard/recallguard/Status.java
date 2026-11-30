package com.silentguard.recallguard;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Writes runtime status into the host app's private files for the root WebUI to read. */
final class Status {
    private static volatile long blocked = 0L;
    private static volatile long lastBlockAt = 0L;
    private static volatile boolean entryHooked = false;
    private static volatile boolean selfHooked = false;

    static void markEntry(boolean ok) { entryHooked = ok; flush(); }
    static void markSelf(boolean ok) { selfHooked = ok; flush(); }

    static void blocked() {
        blocked++;
        lastBlockAt = System.currentTimeMillis();
        flush();
    }

    static void flush() {
        try {
            File dir = new File(Config.getDataDir(), "files/recall_guard");
            if (!dir.isDirectory()) dir.mkdirs();
            String json = "{\"hooked\":" + (entryHooked && selfHooked) +
                    ",\"entryHooked\":" + entryHooked +
                    ",\"selfHooked\":" + selfHooked +
                    ",\"enabled\":" + Config.enabled() +
                    ",\"blockedCount\":" + blocked +
                    ",\"lastBlockAt\":" + lastBlockAt +
                    ",\"updatedAt\":" + System.currentTimeMillis() + "}\n";
            Files.write(new File(dir, "status.json").toPath(), json.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }
}
