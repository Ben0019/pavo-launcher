package com.ben.pavo;

import android.content.Context;

/** Fan-only profile used by the global and per-app fan contexts. */
final class FanProfile {
    static final int MODE_CURVE = 7;
    static final int MODE_SMALL = 8;
    static final int MODE_MEDIUM = 9;
    static final int MODE_LARGE = 10;
    static final int MODE_HOLD = 11;
    static final int MODE_CUSTOM = 12;
    private static final String VERSION = "1";

    int mode = PerfTuner.FAN_SMART;
    int manualPct = 50;
    String curve = FanCurve.DEFAULT;

    FanProfile() {}

    FanProfile(int mode, int manualPct, String curve) {
        this.mode = normalizeMode(mode);
        this.manualPct = clampPct(manualPct);
        this.curve = FanCurve.densify(curve == null ? FanCurve.DEFAULT : curve);
    }

    static FanProfile fromPrefs(Prefs prefs) {
        return new FanProfile(prefs.fanAppMode(), prefs.fanManualPercent(), prefs.fanCurve());
    }

    FanProfile copy() {
        return new FanProfile(mode, manualPct, curve);
    }

    void saveToPrefs(Prefs prefs) {
        prefs.setFanAppMode(mode);
        prefs.setFanManualPercent(manualPct);
        prefs.setFanCurve(curve);
    }

    String encode() {
        return VERSION + "|" + mode + "|" + manualPct + "|"
                + (curve == null ? FanCurve.DEFAULT : curve).replace('|', ' ');
    }

    static FanProfile decode(String value) {
        if (value == null) return null;
        String[] p = value.split("\\|", -1);
        if (p.length < 4 || !VERSION.equals(p[0])) return null;
        try {
            return new FanProfile(Integer.parseInt(p[1]), Integer.parseInt(p[2]), p[3]);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static int normalizeMode(int value) {
        // The old editable CURVE preset is retired; legacy saved value 7
        // migrates to STOCK (FAN_SMART), which is system-controlled.
        if (value == MODE_SMALL || value == MODE_MEDIUM
                || value == MODE_LARGE || value == MODE_HOLD || value == MODE_CUSTOM
                || value == PerfTuner.FAN_MANUAL
                || value == PerfTuner.FAN_OFF || value == PerfTuner.FAN_LOW
                || value == PerfTuner.FAN_SMART || value == PerfTuner.FAN_HIGH) {
            return value;
        }
        return PerfTuner.FAN_SMART;
    }

    /** True for modes that run Pavo's continuous fan loop (not Stock/system). */
    static boolean isLoopMode(int mode) {
        return FanCurve.isPresetMode(mode) || mode == MODE_HOLD
                || mode == MODE_CUSTOM || mode == PerfTuner.FAN_HIGH;
    }

    /**
     * STOCK only runs Pavo's loop once the user edits it from Fan Control,
     * saving a STOCK curve override; untouched STOCK stays firmware-owned.
     */
    static boolean isLoopMode(Prefs prefs, int mode) {
        if (mode == PerfTuner.FAN_SMART && prefs != null && prefs.hasFanStockCurve()) {
            return true;
        }
        return isLoopMode(mode);
    }

    static int clampPct(int pct) {
        return Math.max(10, Math.min(100, pct));
    }

    /** Pavo's live fan mode, including per-app overrides. */
    static int activeMode(Context c) {
        if (c == null) return PerfTuner.FAN_SMART;
        Prefs p = new Prefs(c);
        String fg = PavoA11yService.foregroundPackage();
        if (fg != null && !fg.isEmpty() && !fg.equals(c.getPackageName())) {
            FanProfile app = new FanProfileStore(c).app(fg);
            if (app != null) return app.mode;
        }
        return p.hasFanAppMode() ? p.fanAppMode() : PerfTuner.fanMode(c);
    }

    static String label(Context c, int mode) {
        switch (mode) {
            case PerfTuner.FAN_OFF: return Loc.s(c, "OFF");
            case PerfTuner.FAN_LOW: return Loc.s(c, "LOW");
            case PerfTuner.FAN_SMART: return Loc.s(c, "STOCK");
            case PerfTuner.FAN_HIGH: return Loc.s(c, "HIGH");
            case PerfTuner.FAN_MANUAL: return Loc.s(c, "MANUAL");
            case MODE_SMALL: return Loc.s(c, "SMALL");
            case MODE_MEDIUM: return Loc.s(c, "MEDIUM");
            case MODE_LARGE: return Loc.s(c, "LARGE");
            case MODE_HOLD: return Loc.s(c, "HOLD");
            case MODE_CUSTOM: return Loc.s(c, "CUSTOM");
            default: return null;
        }
    }

    static String activeLabel(Context c) {
        return label(c, activeMode(c));
    }
}
