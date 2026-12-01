package dev.vladefined.taskbridge.core;

import java.time.Instant;

public record Task(
        String id,
        String folder,
        RunMode mode,
        String resumeSessionId,
        String text,
        String sender,
        String sha256,
        TaskStatus status,
        String decidedBy,
        Instant createdAt,
        Instant decidedAt,
        Long telegramMessageId,
        String desktopToken,
        String result,
        String sessionId,
        Instant finishedAt,
        boolean resultTruncated,
        String outputPath,
        /** The agent's own one-line summary of what it did, if it wrote one. */
        String summary,
        /** Tools allowed for this task only, approved together with it (comma-separated), or null. */
        String extraTools,
        /**
         * Size in tokens of the session this task continues, as measured from the bridge's own log
         * of its last turn when the task arrived; null for a new session or when unknown.
         */
        Long contextTokens,
        /** Effort level this task asked for, approved with it; null = the bridge's default. */
        String effort) {

    /** From this size on, the approval request warns about the continued session's cost. */
    public static final long LARGE_CONTEXT = 50_000;

    public boolean largeContext() {
        return contextTokens != null && contextTokens >= LARGE_CONTEXT;
    }

    /** "180k" style. */
    public static String tokens(long n) {
        return n >= 1000 ? Math.round(n / 1000.0) + "k" : String.valueOf(n);
    }

    public java.util.List<String> extraToolList() {
        return extraTools == null || extraTools.isBlank() ? java.util.List.of()
                : java.util.List.of(extraTools.split(","));
    }

    /** First 12 hex chars of the text hash: enough to compare by eye across channels. */
    public String shortHash() {
        return sha256.substring(0, 12);
    }
}
