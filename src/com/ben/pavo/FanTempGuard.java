package com.ben.pavo;

/**
 * Keeps a fan loop safe when the temperature sensors stop answering. A failed
 * read holds the last good reading; without one, or after six consecutive
 * failures, it falls back to the warm fail-safe temperature. Never treat a
 * failed read as 40 C.
 */
final class FanTempGuard {
    /** Consecutive failed reads before the fail-safe temperature is used. */
    private static final int FAIL_LIMIT = 6;
    static final float FAILSAFE_C = 75f;

    private float last = -1f;
    private int failures;

    synchronized float resolve(float raw) {
        if (valid(raw)) {
            last = raw;
            failures = 0;
            return raw;
        }
        failures++;
        if (failures >= FAIL_LIMIT || last <= 0f) return FAILSAFE_C;
        return last;
    }

    private static boolean valid(float raw) {
        return Float.isFinite(raw) && raw > 0f && raw < 200f;
    }

    synchronized void reset() {
        last = -1f;
        failures = 0;
    }
}
