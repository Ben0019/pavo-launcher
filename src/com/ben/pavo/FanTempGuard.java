package com.ben.pavo;

/**
 * Keeps a fan loop safe when the temperature sensors stop answering. A failed
 * read used to be treated as a cool 40 C, which dropped the blower to its idle
 * duty even when the chip was hot. Now the last good reading is held, and a
 * sensor that stays dark is treated as warm so the fan does not go quiet.
 */
final class FanTempGuard {
    /** Consecutive failed reads before the fail-safe temperature is used. */
    private static final int FAIL_LIMIT = 6;
    static final float FAILSAFE_C = 75f;

    private float last = -1f;
    private int failures;

    float resolve(float raw) {
        if (raw > 0f) {
            last = raw;
            failures = 0;
            return raw;
        }
        failures++;
        if (failures >= FAIL_LIMIT) return FAILSAFE_C;
        return last > 0f ? last : 40f;
    }

    void reset() {
        last = -1f;
        failures = 0;
    }
}
