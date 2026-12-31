package com.ben.pavo;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * First-run defaults. Everything optional ships off: the Balanced tuner profile
 * and Smart fan are only applied when setup (or the user) turned those features
 * on. A stock install therefore keeps Odin's own clocks and fan curve.
 */
final class Defaults {

    private static final Object TUNE_LOCK = new Object();

    private Defaults() {}

    /**
     * True when this preference file belongs to an existing install rather than
     * a first launch. Legacy builds may predate defaults_applied, so also look
     * for setup completion, a seeded layout and the feature switches themselves.
     * Keys copied from default_prefs.xml (layout, defaults_seeded, style values)
     * are deliberately not evidence of an existing install.
     */
    static boolean isExistingInstall(Context context) {
        if (context == null) return false;
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        Prefs prefs = new Prefs(app);
        if (prefs.setupDone() || prefs.layoutSeeded() || prefs.defaultsApplied()) {
            return true;
        }
        try {
            SharedPreferences sp = app.getSharedPreferences(
                    Prefs.FILE, Context.MODE_PRIVATE);
            return sp.contains("fan_control_enabled")
                    || sp.contains("tuner_services_enabled")
                    || sp.contains("rgb_enabled")
                    || sp.contains("perf_overlay")
                    || sp.contains("auto_perf_enabled")
                    || sp.contains("drawer_controller_raw")
                    || sp.contains("wallpaper_mode")
                    || sp.contains("wallpaper_builtin")
                    || sp.contains("wallpaper_video")
                    || sp.contains("wallpaper_history_path")
                    || sp.contains("perf_hold_enabled")
                    || sp.contains("setup_skipped")
                    || sp.contains("layout_backup")
                    || sp.contains("custom_backup")
                    || sp.contains("theme_accent")
                    || sp.contains("icon_pack");
        } catch (Throwable ignored) {
            return false;
        }
    }

    static void apply(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        Prefs prefs = new Prefs(app);
        boolean existing = prefs.defaultsApplied() || isExistingInstall(app);
        prefs.setDefaultsApplied(true);
        if (!existing) {
            // A fresh install follows the wallpaper that is already on the
            // device; only an explicit backdrop choice should replace it.
            prefs.setWallpaperMode(Prefs.MODE_DEVICE);
            // Fresh installs have never written the blower; older installs
            // without this key are treated as possibly touched once.
            prefs.setFanPavoTouched(false);
        }
        // Odin's background whitelist keeps the overlay and services alive.
        OdinWhitelist.ensure(app);
        if (prefs.tunerServicesEnabled()) applyTuning(app);
    }

    /**
     * Seeds the Balanced clock caps once when the user explicitly enabled the
     * tuner and no saved tuner configuration exists yet. Existing saved configs
     * and the user's HOLD preference are never overwritten.
     */
    static void applyTuning(Context context) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        synchronized (TUNE_LOCK) {
            Prefs prefs = new Prefs(app);
            if (!prefs.tunerServicesEnabled() || prefs.autoPerfEnabled()) return;
            TuneStore store = new TuneStore(app);
            if (store.global() != null) return;
            // PServer can still be coming up on the very first launch; make sure the
            // channel exists, then apply and re-apply once it has settled.
            PerfTuner.preparePServer();
            PerfTuner.State state = PerfTuner.readState(app);
            if (state == null) return;
            PerfProfiles.Spec spec = PerfProfiles.get(PerfProfiles.MEDIUM, state);
            if (spec == null) return;
            // The vendor daemon can race the first write with its own restore, so
            // apply a few times until the hardware really reports the target.
            for (int attempt = 0; attempt < 5; attempt++) {
                applyClocks(state, spec);
                try {
                    Thread.sleep(350L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                }
                PerfTuner.State now = PerfTuner.readState(app);
                if (now != null && now.efficiency != null && now.performance != null
                        && spec.p0Max > 0 && now.efficiency.max == spec.p0Max
                        && now.performance.max == spec.p6Max) {
                    state = now;
                    break;
                }
                if (now != null) state = now;
            }
            if (state == null) return;
            TuneConfig config = TuneConfig.fromState(state, PerfTuner.FAN_SMART,
                    prefs.fanManualPercent(), spec.performanceMode, PerfProfiles.MEDIUM);
            config.p0Max = spec.p0Max;
            config.p0Min = spec.p0Min;
            config.p0Gov = spec.p0Gov;
            config.p6Max = spec.p6Max;
            config.p6Min = spec.p6Min;
            config.p6Gov = spec.p6Gov;
            config.gpuMax = spec.gpuMax;
            config.gpuMin = spec.gpuMin;
            config.profile = PerfProfiles.MEDIUM;
            if (!config.normalizeForState(state) || !config.isUsable()) return;
            store.setGlobal(config);
        }
    }

    private static void applyClocks(PerfTuner.State state, PerfProfiles.Spec spec) {
        if (state == null || spec == null) return;
        PerfTuner.setCpu(state.efficiency, spec.p0Max, spec.p0Min, spec.p0Gov);
        PerfTuner.setCpu(state.performance, spec.p6Max, spec.p6Min, spec.p6Gov);
        if (state.gpu != null && state.gpu.freqs.length > 0) {
            PerfTuner.setGpu(state.gpu, spec.gpuMax, spec.gpuMin);
        }
    }
}
