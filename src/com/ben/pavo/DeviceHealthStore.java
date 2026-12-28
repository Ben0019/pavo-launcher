package com.ben.pavo;

import android.content.Context;
import android.content.SharedPreferences;

/** Persistent settings for charge limiting and automatic charge separation. */
final class DeviceHealthStore {
    private static final String FILE = "device_health";
    private static final String KEY_LIMIT_ON = "limit_on";
    private static final String KEY_LIMIT = "limit";
    private static final String KEY_SEPARATED = "separated";
    private static final String KEY_AUTO = "auto_separation";
    private static final String KEY_AUTO_LEVEL = "auto_level";
    private static final String KEY_GUARD_SEPARATED = "guard_separated";
    private static final String KEY_SAFE_V2 = "safe_charge_v2";
    private static final Object MIGRATE_LOCK = new Object();

    private final SharedPreferences sp;

    DeviceHealthStore(Context c) {
        sp = c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    boolean limitEnabled() { return sp.getBoolean(KEY_LIMIT_ON, false); }
    void setLimitEnabled(boolean v) { sp.edit().putBoolean(KEY_LIMIT_ON, v).commit(); }

    int limitPercent() { return clamp(sp.getInt(KEY_LIMIT, 80), 50, 100); }
    void setLimitPercent(int v) { sp.edit().putInt(KEY_LIMIT, clamp(v, 50, 100)).apply(); }

    /** User-requested manual separation. */
    boolean separated() { return sp.getBoolean(KEY_SEPARATED, false); }
    void setSeparated(boolean v) { sp.edit().putBoolean(KEY_SEPARATED, v).commit(); }

    /** True while the guard (limit/auto rule) owns the active hardware separation. */
    boolean guardSeparated() { return sp.getBoolean(KEY_GUARD_SEPARATED, false); }
    void setGuardSeparated(boolean v) {
        sp.edit().putBoolean(KEY_GUARD_SEPARATED, v).commit();
    }

    boolean autoSeparation() { return sp.getBoolean(KEY_AUTO, false); }
    void setAutoSeparation(boolean v) { sp.edit().putBoolean(KEY_AUTO, v).commit(); }

    int autoLevel() { return clamp(sp.getInt(KEY_AUTO_LEVEL, 80), 50, 100); }
    void setAutoLevel(int v) { sp.edit().putInt(KEY_AUTO_LEVEL, clamp(v, 50, 100)).apply(); }

    /**
     * One-time migration for installs that may have left charging stopped.
     * Clears active charge limits/separation and records a manual separated
     * request as off, so the hardware can be released and normal charging
     * restored before the user explicitly opts in again.
     */
    boolean migrateSafeChargeRules() {
        synchronized (MIGRATE_LOCK) {
            if (sp.getBoolean(KEY_SAFE_V2, false)) return false;
            return sp.edit()
                    .putBoolean(KEY_LIMIT_ON, false)
                    .putBoolean(KEY_AUTO, false)
                    .putBoolean(KEY_SEPARATED, false)
                    .putBoolean(KEY_GUARD_SEPARATED, false)
                    .putBoolean(KEY_SAFE_V2, true)
                    .commit();
        }
    }

    void clearSeparated() { sp.edit().putBoolean(KEY_SEPARATED, false).commit(); }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
