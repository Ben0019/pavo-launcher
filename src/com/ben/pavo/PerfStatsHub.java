package com.ben.pavo;

/**
 * The latest sample taken by the performance overlay, shared so other loops (Auto
 * TDP shadow mode) can read it instead of running a second SurfaceFlinger dump.
 * The FPS script keeps static state, so two samplers running at once would
 * overwrite each other's results.
 */
final class PerfStatsHub {
    private static volatile PerfStats latest;
    private static volatile boolean latestHasFps;
    private static volatile long latestAtMs;

    private PerfStatsHub() {}

    static void publish(PerfStats stats, boolean hasFps) {
        if (stats == null) return;
        latest = stats;
        latestHasFps = hasFps;
        latestAtMs = System.currentTimeMillis();
    }

    /** The newest sample if it is younger than maxAgeMs, else null. */
    static PerfStats latest(long maxAgeMs) {
        PerfStats s = latest;
        if (s == null || System.currentTimeMillis() - latestAtMs > maxAgeMs) return null;
        return s;
    }

    /** Whether that sample was taken with the FPS path on. */
    static boolean latestHasFps() {
        return latestHasFps;
    }
}
