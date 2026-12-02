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
    private static volatile long errorCount = 0L;
    private static volatile String lastEvent = "";
    private static volatile boolean entryHooked = false;
    private static volatile boolean selfHooked = false;
    private static volatile boolean payloadReached = false;
    private static volatile String lastError = "";
    /** Host process name, e.g. "com.tencent.mm" or "com.tencent.mm:push". */
    private static volatile String procName = "";
    /**
     * Canary state: pending / ok / failed. "pending" on disk after a crash means Hook() itself
     * segfaulted, which is a different problem from Hook() returning null.
     */
    private static volatile String canary = "";

    static void setCanary(String state) {
        canary = state == null ? "" : state;
        flush();
    }

    static void setProcess(String name) {
        if (name != null && !name.isEmpty()) procName = name;
    }

    static void markPayloadReached() { payloadReached = true; flush(); }
    static void markEntry(boolean ok) { entryHooked = ok; flush(); }
    static void markSelf(boolean ok) { selfHooked = ok; flush(); }

    static void error(String message) {
        errorCount++;
        lastError = String.valueOf(message);
        flush();
    }

    /**
     * Records that the receive-revoke target was entered, before any guard can return early.
     * A hook that never fires and a hook that fires but bails out look identical from the
     * outside otherwise, and only this counter tells them apart.
     */
    static void markEntryCall(String detail) {
        entryCalls++;
        lastEvent = "recv " + detail;
        flush();
    }

    static void markSelfCall(int errType, int errCode, String tracked) {
        selfCalls++;
        lastEvent = "self err=" + errType + "/" + errCode
                + (tracked == null ? " untracked" : " tracked:" + tracked);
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
                    ",\"proc\":\"" + escape(procName) + "\"" +
                    ",\"canary\":\"" + escape(canary) + "\"" +
                    ",\"payloadReached\":" + payloadReached +
                    ",\"entryHooked\":" + entryHooked +
                    ",\"selfHooked\":" + selfHooked +
                    ",\"enabled\":" + Config.enabled() +
                    ",\"recallStyle\":\"" + Config.style() + "\"" +
                    ",\"blockedCount\":" + blocked +
                    ",\"lastBlockAt\":" + lastBlockAt +
                    ",\"entryCalls\":" + entryCalls +
                    ",\"selfCalls\":" + selfCalls +
                    ",\"errorCount\":" + errorCount +
                    ",\"lastEvent\":\"" + escape(lastEvent) + "\"" +
                    ",\"updatedAt\":" + System.currentTimeMillis() +
                    ",\"lastError\":\"" + escape(lastError) + "\"}\n";
            // Write then rename: a reader that samples status.json mid-write would otherwise
            // get a truncated document and report the payload as absent.
            // Subprocesses (":push" and friends) also load the payload and would otherwise
            // overwrite the main process's counters with their own zeros.
            String name;
            String proc = procName;
            if (proc.isEmpty()) {
                // Reached before Application.onCreate told us the process name: keep it in a
                // side file so it can never be mistaken for the main process's real counters.
                name = "status-boot.json";
            } else if (proc.indexOf(':') >= 0) {
                name = "status-" + proc.replace(':', '_').replace('/', '_') + ".json";
            } else {
                name = "status.json";
            }
            File target = new File(dir, name);
            File tmp = new File(dir, name + ".tmp");
            Files.write(tmp.toPath(), json.getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(target)) {
                target.delete();
                tmp.renameTo(target);
            }
        } catch (Throwable ignored) {
        }
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", " ").replace("\r", " ");
    }
}
