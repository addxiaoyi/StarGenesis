package dev.stargenesis.paper;

/**
 * Elapsed monotonic time for in-process retries; never used for persisted packet deadlines.
 * nanoTime has an arbitrary signed origin: null, not zero, means no previous attempt.
 * Subtraction is valid for elapsed durations below 2^63 nanoseconds (about 292 years).
 */
final class RelayRetryTiming {
    private RelayRetryTiming() { }

    static boolean due(Long previous, long now, long intervalNanos) {
        return previous == null || now - previous >= intervalNanos;
    }

    /** Unsent requests come first; subtraction also works across nanoTime's signed wraparound. */
    static long age(Long previous, long now) {
        return previous == null ? Long.MAX_VALUE : now - previous;
    }
}
