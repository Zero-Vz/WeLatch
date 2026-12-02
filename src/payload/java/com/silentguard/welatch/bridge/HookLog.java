package com.silentguard.welatch.bridge;

/**
 * Error channel for the hook layer. The payload installs the sink so native-facing code can
 * report failures without depending on the payload's package-private Status class.
 */
public final class HookLog {
    private HookLog() {}

    public interface Sink {
        void onError(String message);
    }

    private static volatile Sink sink;

    public static void setSink(Sink s) {
        sink = s;
    }

    public static void error(String message) {
        Sink s = sink;
        if (s == null) return;
        try {
            s.onError(message);
        } catch (Throwable ignored) {
            // Logging must never be the thing that breaks the hook.
        }
    }
}
