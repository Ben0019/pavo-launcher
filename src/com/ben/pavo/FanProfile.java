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
    /** Canonical user-facing mode order shared by Fan Control and Quick Controls. */
    static final int[] ALL_MODES = {
            PerfTuner.FAN_SMART, PerfTuner.FAN_OFF, PerfTuner.FAN_LOW,
            PerfTuner.FAN_MANUAL, MODE_SMALL, MODE_MEDIUM, MODE_LARGE,
            MODE_HOLD, MODE_CUSTOM, PerfTuner.FAN_HIGH
    };
    private static final String VERSION = "3";

    int mode = PerfTuner.FAN_SMART;
    int manualPct = 50;
    int holdTargetC = 65;
    int holdDutyPct = 100;
    /** CUSTOM curve, or a per-app override curve for a preset mode. */
    String curve = FanCurve.DEFAULT;
    /** Per-app STOCK edit; null keeps STOCK firmware-owned. */
    String stockCurve;

    FanProfile() {}

    FanProfile(int mode, int manualPct, String curve) {
        this(mode, manualPct, 65, 100, curve, null);
    }

    FanProfile(int mode, int manualPct, int holdTargetC, int holdDutyPct,
               String curve, String stockCurve) {
        this.mode = normalizeMode(mode);
        this.manualPct = clampPct(manualPct);
        this.holdTargetC = clampHoldTarget(holdTargetC);
        this.holdDutyPct = clampDuty(holdDutyPct);
        this.curve = FanCurve.sanitizeCurve(curve, FanCurve.DEFAULT);
        this.stockCurve = stockCurve == null || stockCurve.trim().isEmpty()
                ? null : FanCurve.sanitizeCurve(stockCurve, FanCurve.STOCK_DEFAULT);
    }

    static FanProfile fromPrefs(Prefs prefs) {
        return new FanProfile(prefs.fanAppMode(), prefs.fanManualPercent(),
                prefs.fanHoldTargetC(), prefs.fanHoldDuty(),
                prefs.fanCurve(), prefs.fanStockCurve());
    }

    FanProfile copy() {
        FanProfile p = new FanProfile(mode, manualPct, holdTargetC, holdDutyPct,
                curve, stockCurve);
        return p;
    }

    void saveToPrefs(Prefs prefs) {
        prefs.setFanAppMode(mode);
        prefs.setFanManualPercent(manualPct);
        prefs.setFanHoldTargetC(holdTargetC);
        prefs.setFanHoldDuty(holdDutyPct);
        prefs.setFanCurve(curve);
        if (stockCurve != null && !stockCurve.isEmpty()) {
            prefs.setFanStockCurve(stockCurve);
        }
    }

    String encode() {
        return VERSION + "|" + mode + "|" + manualPct + "|" + holdTargetC + "|"
                + holdDutyPct + "|" + (stockCurve == null ? "-" : clean(stockCurve))
                + "|" + clean(curve);
    }

    static FanProfile decode(String value) {
        if (value == null) return null;
        String[] p = value.split("\\|", -1);
        if (p.length < 4) return null;
        try {
            String version = p[0];
            if ("1".equals(version)) {
                int mode = normalizeMode(Integer.parseInt(p[1]));
                int pct = clampPct(Integer.parseInt(p[2]));
                String oldCurve = p[3];
                if (isPresetMode(mode)) {
                    oldCurve = FanCurve.factoryPreset(mode);
                } else if (mode == PerfTuner.FAN_SMART) {
                    oldCurve = FanCurve.STOCK_DEFAULT;
                }
                // Version 1 profiles always stored the old global custom curve
                // alongside the mode. Make the preset/STOCK defaults sane while
                // preserving custom/manual data.
                return new FanProfile(mode, pct, 65, 100, oldCurve, null);
            }
            if ("2".equals(version)) {
                if (p.length < 6) return null;
                int mode = strictMode(Integer.parseInt(p[1]));
                if (mode < 0 || !FanCurve.isValidCurve(p[5])) return null;
                return new FanProfile(mode, Integer.parseInt(p[2]),
                        Integer.parseInt(p[3]), Integer.parseInt(p[4]),
                        p[5], null);
            }
            if (!VERSION.equals(version)) return null;
            if (p.length < 7) return null;
            int mode = strictMode(Integer.parseInt(p[1]));
            if (mode < 0 || !FanCurve.isValidCurve(p[6])) return null;
            String stock = "-".equals(p[5]) || p[5].isEmpty() ? null : p[5];
            if (stock != null && !FanCurve.isValidCurve(stock)) return null;
            return new FanProfile(mode, Integer.parseInt(p[2]),
                    Integer.parseInt(p[3]), Integer.parseInt(p[4]),
                    p[6], stock);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String clean(String value) {
        return value == null ? "" : value.replace('|', ' ');
    }

    private static boolean isPresetMode(int mode) {
        return mode == MODE_SMALL || mode == MODE_MEDIUM || mode == MODE_LARGE;
    }

    private static int strictMode(int value) {
        if (value == MODE_CURVE) return PerfTuner.FAN_SMART;
        return isKnownMode(value) ? value : -1;
    }

    private static boolean isKnownMode(int value) {
        return value == MODE_SMALL || value == MODE_MEDIUM
                || value == MODE_LARGE || value == MODE_HOLD || value == MODE_CUSTOM
                || value == PerfTuner.FAN_MANUAL
                || value == PerfTuner.FAN_OFF || value == PerfTuner.FAN_LOW
                || value == PerfTuner.FAN_SMART || value == PerfTuner.FAN_HIGH;
    }

    static int normalizeMode(int value) {
        // The old editable CURVE preset is retired; legacy saved value 7
        // migrates to STOCK (FAN_SMART), which is system-controlled.
        if (value == MODE_CURVE) return PerfTuner.FAN_SMART;
        return isKnownMode(value) ? value : PerfTuner.FAN_SMART;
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

    /** Per-app STOCK checks the profile's own saved STOCK curve. */
    boolean isLoopMode(Prefs prefs, boolean perApp) {
        if (perApp) {
            if (mode == PerfTuner.FAN_SMART) {
                return stockCurve != null && !stockCurve.isEmpty();
            }
            return isLoopMode(mode);
        }
        return isLoopMode(prefs, mode);
    }

    static int clampPct(int pct) {
        return Math.max(10, Math.min(100, pct));
    }

    static int clampHoldTarget(int value) {
        return Math.max(30, Math.min(95, value));
    }

    static int clampDuty(int value) {
        return Math.max(0, Math.min(100, value));
    }

    /** Shared foreground filter for the per-app watcher and active-mode reporting. */
    static String normalizeForegroundPackage(Context c, String pkg) {
        if (pkg == null || pkg.isEmpty()) return null;
        String own = c == null ? "" : c.getPackageName();
        if (pkg.equals(own)) return null;
        if (pkg.equals("com.android.systemui")) return null;
        if (pkg.equals("com.odin.gameassistant")) return null;
        if (pkg.equals("com.android.launcher3")) return null;
        if (pkg.equals("com.odin.odinlauncher")) return null;
        if (pkg.equals("android")) return null;
        if (pkg.contains("inputmethod") || pkg.contains("permissioncontroller")
                || pkg.contains("packageinstaller")) {
            return null;
        }
        return pkg;
    }

    /** Pavo's live fan mode, including per-app overrides. */
    static int activeMode(Context c) {
        if (c == null) return PerfTuner.FAN_SMART;
        Prefs p = new Prefs(c);
        if (!p.fanControlEnabled() || p.autoPerfEnabled()
                || ExternalTuner.ownsFan(c)) {
            return PerfTuner.FAN_SMART;
        }
        String fg = normalizeForegroundPackage(c, ForegroundApp.read(c));
        if (fg != null) {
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
        String label = label(c, activeMode(c));
        return label == null ? Loc.s(c, "STOCK") : label;
    }
}
