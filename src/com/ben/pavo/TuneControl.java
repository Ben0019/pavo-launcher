package com.ben.pavo;

import android.content.Context;

/**
 * Single coordinator for manual clock ownership: global config vs per-app
 * overrides, HOLD service lifecycle, Auto/external/disabled release.
 */
final class TuneControl {
    private TuneControl() {}

    static TuneConfig foregroundConfig(Context context) {
        if (context == null) return null;
        Context app = context.getApplicationContext();
        TuneStore store = new TuneStore(app);
        String fg = FanProfile.normalizeForegroundPackage(app, ForegroundApp.read(app));
        if (fg != null) {
            TuneConfig override = store.app(fg);
            if (override != null) return override;
        }
        return store.global();
    }

    static FanProfile activeFanProfile(Context context) {
        if (context == null) return null;
        Context app = context.getApplicationContext();
        Prefs prefs = new Prefs(app);
        if (!prefs.fanControlEnabled() || prefs.autoPerfEnabled()
                || ExternalTuner.ownsFan(app)) {
            return null;
        }
        String fg = FanProfile.normalizeForegroundPackage(app, ForegroundApp.read(app));
        if (fg != null) {
            FanProfile p = new FanProfileStore(app).app(fg);
            if (p != null) return p;
        }
        return FanProfile.fromPrefs(prefs);
    }

    static boolean applyOnce(Context context, TuneConfig cfg) {
        if (context == null || cfg == null) return false;
        Context app = context.getApplicationContext();
        Prefs prefs = new Prefs(app);
        if (prefs.autoPerfEnabled() || ExternalTuner.ownsClocks(app)) return false;
        if (PerfProfiles.STOCK.equals(cfg.profile)) {
            return PerfTuner.releaseClocksToSystem(app);
        }
        if (!PerfTuner.Root.ensure()) return false;
        PerfTuner.State state = PerfTuner.readStateForHold(app);
        if (state == null) return false;
        if (!cfg.normalizeForState(state)) return false;
        synchronized (PerfTuner.CLOCK_LOCK) {
            return cfg.apply(app, state);
        }
    }

    /**
     * Reconciles manual clock ownership with the saved settings. Call from
     * startup, feature toggles, Auto-off, and setup restore after Auto cleanup.
     */
    static void reconcile(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        Prefs prefs = new Prefs(app);
        if (prefs.autoPerfEnabled()) {
            PerfTuneService.disable(app);
            PerAppTuneService.disable(app);
            return;
        }
        if (ExternalTuner.ownsClocks(app)) {
            PerfTuneService.disable(app);
            PerAppTuneService.disable(app);
            return;
        }
        if (!prefs.tunerServicesEnabled()) {
            boolean tuneWasRunning = PerfTuneService.isRunning();
            PerfTuneService.disable(app);
            PerAppTuneService.disable(app);
            prefs.clearTuneTargets();
            if (!tuneWasRunning) PerfTuner.releaseClocksToSystem(app);
            return;
        }
        TuneStore store = new TuneStore(app);
        if (store.hasOverrides()) {
            // Per-app watcher resolves the foreground override or global fallback.
            PerfTuneService.disable(app);
            PerAppTuneService.start(app);
            return;
        }
        PerAppTuneService.disable(app);
        TuneConfig global = store.global();
        if (global == null || !global.isUsable()
                || PerfProfiles.STOCK.equals(global.profile)) {
            PerfTuneService.disable(app);
            prefs.clearTuneTargets();
            PerfTuner.releaseClocksToSystem(app);
            return;
        }
        prefs.setTuneTargets(global.p0Max, global.p0Min, global.p0Gov,
                global.p6Max, global.p6Min, global.p6Gov,
                global.gpuMax, global.gpuMin);
        prefs.setHoldMode(PerfTuner.currentMode(app));
        if (prefs.perfHoldEnabled()) {
            PerfTuneService.start(app);
        } else {
            PerfTuneService.disable(app);
            applyOnce(app, global);
        }
    }

    /** Auto-off restore: choose per-app watcher or global config, never stale targets. */
    static void restoreManualClocks(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        if (new Prefs(app).autoPerfEnabled()) return;
        reconcile(app);
    }

    static void releaseClocks(Context context) {
        if (context == null) return;
        PerfTuner.releaseClocksToSystem(context.getApplicationContext());
    }

    /**
     * Writes firmware performance_mode once for every UI surface, preserving a
     * firmware-owned fan pairing and letting the active Pavo/Auto owner
     * reassert its own clocks/fan afterwards.
     */
    static boolean setPerformanceMode(Context context, int mode) {
        if (context == null) return false;
        Context app = context.getApplicationContext();
        int target = Math.max(0, Math.min(2, mode));
        Prefs prefs = new Prefs(app);
        boolean auto = prefs.autoPerfEnabled();
        boolean pavoFan = ExternalTuner.ownsFan(app)
                || (prefs.fanControlEnabled() && FanControl.hasFan(app));
        StringBuilder cmd = new StringBuilder();
        cmd.append("settings put system performance_mode ").append(target)
                .append("; settings put global performance_mode ").append(target)
                .append("; setprop persist.vendor.debug.mode ").append(target)
                .append("; sleep 1");
        if (!pavoFan) {
            int fanMode = PerfTuner.fanMode(app);
            int fanSpeed = PerfTuner.fanSpeed(app);
            if (fanMode >= 0) {
                int safe = PerfTuner.safeFanMode(fanMode, target);
                cmd.append("; settings put system fan_mode ").append(safe)
                        .append("; settings put global fan_mode ").append(safe);
            }
            if (fanSpeed >= 0) {
                cmd.append("; settings put system fan_speed ").append(fanSpeed)
                        .append("; settings put global fan_speed ").append(fanSpeed);
            }
        }
        if (!PerfTuner.Root.writeOk(cmd.toString())) return false;
        if (!auto && !ExternalTuner.ownsClocks(app)) {
            if (prefs.fanControlEnabled()) FanControl.reconcile(app);
            if (prefs.tunerServicesEnabled()) {
                if (prefs.perfHoldEnabled()) {
                    PerfTuner.applyModeClocks(app, target);
                } else {
                    TuneConfig cfg = foregroundConfig(app);
                    if (cfg != null && !PerfProfiles.STOCK.equals(cfg.profile)) {
                        applyOnce(app, cfg);
                    }
                }
            }
        }
        return true;
    }
}
