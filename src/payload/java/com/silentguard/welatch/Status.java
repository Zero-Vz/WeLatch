package com.silentguard.welatch;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Writes runtime status into the host app's private files for the root WebUI to read. */
final class Status {
    private static volatile long blocked = 0L;
    private static volatile long lastBlockAt = 0L;
    private static volatile long entryCalls = 0L;
    private static volatile long selfCalls = 0L;
    private static volatile String lastEvent = "";
    private static volatile boolean entryHooked = false;
    private static volatile boolean selfHooked = false;
    private static volatile boolean payloadReached = false;
    private static volatile String lastError = "";

    static void markPayloadReached() { payloadReached = true; flush(); }
    static void markEntry(boolean ok) { entryHooked = ok; flush(); }
    static void markSelf(boolean ok) { selfHooked = ok; flush(); }
    static void error(String message) { lastError = String.valueOf(message); flush(); }

    /**
     * Records that the receive-revoke target was entered, before any guard can return early.
     * A hook that never fires and a hook that fires but bails out look identical from the
     * outside otherwise, and only this counter tells them apart.
     */
    static void markEntryCall(String talker) {
        entryCalls++;
        lastEvent = "recv " + talker;
        flush();
    }

    static void markSelfCall(int errType, int errCode, boolean tracked) {
        selfCalls++;
        lastEvent = "self err=" + errType + "/" + errCode + (tracked ? " tracked" : " untracked");
        flush();
    }

    static void blocked() {
        blocked++;
        lastBlockAt = System.currentTimeMillis();
        flush();
    }

    static void flush() {
        try {
            File dir = new File(Config.getDataDir(), "files/welatch");
            if (!dir.isDirectory()) dir.mkdirs();
            String json = "{\"hooked\":" + (entryHooked && selfHooked) +
                    ",\"payloadReached\":" + payloadReached +
                    ",\"entryHooked\":" + entryHooked +
                    ",\"selfHooked\":" + selfHooked +
                    ",\"enabled\":" + Config.enabled() +
                    ",\"recallStyle\":\"" + Config.style() + "\"" +
                    ",\"blockedCount\":" + blocked +
                    ",\"lastBlockAt\":" + lastBlockAt +
                    ",\"entryCalls\":" + entryCalls +
                    ",\"selfCalls\":" + selfCalls +
                    ",\"lastEvent\":\"" + escape(lastEvent) + "\"" +
                    ",\"updatedAt\":" + System.currentTimeMillis() +
                    ",\"lastError\":\"" + escape(lastError) + "\"}\n";
            Files.write(new File(dir, "status.json").toPath(), json.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
        }
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", " ").replace("\r", " ");
    }
}
