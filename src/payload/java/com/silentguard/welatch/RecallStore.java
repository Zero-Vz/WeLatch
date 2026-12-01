package com.silentguard.welatch;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Persists the set of locally blocked recall messages as "talker\u001FmsgSvrId" lines so the
 * message-view styling hook can mark them even after a view rebind or a process restart.
 */
final class RecallStore {
    private static final String SEP = "\u001F";
    private static final Set<String> keys = Collections.synchronizedSet(new LinkedHashSet<String>());
    private static boolean loaded = false;

    static String key(String talker, long serverId) {
        return (talker == null ? "" : talker) + SEP + serverId;
    }

    private static File file() {
        return new File(Config.getDataDir(), "files/welatch/recalled.txt");
    }

    private static void ensureLoaded() {
        if (loaded) return;
        loaded = true;
        try {
            File f = file();
            if (!f.isFile()) return;
            BufferedReader r = new BufferedReader(new FileReader(f, StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                if (!line.isEmpty()) keys.add(line);
            }
            r.close();
        } catch (Throwable ignored) {
        }
    }

    static void add(String talker, long serverId) {
        ensureLoaded();
        String k = key(talker, serverId);
        if (keys.add(k)) persist();
    }

    static boolean contains(String talker, long serverId) {
        ensureLoaded();
        return keys.contains(key(talker, serverId));
    }

    private static void persist() {
        try {
            File f = file();
            File parent = f.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            FileWriter w = new FileWriter(f, false);
            synchronized (keys) {
                for (String k : keys) {
                    w.write(k);
                    w.write('\n');
                }
            }
            w.close();
        } catch (Throwable ignored) {
        }
    }
}
