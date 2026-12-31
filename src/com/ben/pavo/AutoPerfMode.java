package com.ben.pavo;

import android.content.Context;
import android.os.SystemClock;

/**
 * Single entry point for turning the global Auto performance/fan mode on or
 * off. Auto owns CPU/GPU caps and the fan while enabled; turning it off hands
 * them back to the saved manual Tuner and Fan Control settings.
 */
final class AutoPerfMode {
    private AutoPerfMode() {}

    static boolean isEnabled(Context c) {
        return c != null && new Prefs(c).autoPerfEnabled();
    }

    /** The three Winplay Auto fan bias modes: Silent, Auto and Cool. */
    static String fanBiasLabel(Context c, String bias) {
        String value = AutoPerfTuner.normalizeFanBias(bias);
        if (AutoPerfTuner.FAN_BIAS_SILENT.equals(value)) return Loc.s(c, "SILENT");
        if (AutoPerfTuner.FAN_BIAS_COOL.equals(value)) return Loc.s(c, "COOL");
        return Loc.s(c, "AUTO");
    }

    static int fanBiasColor(String bias) {
        String value = AutoPerfTuner.normalizeFanBias(bias);
        if (AutoPerfTuner.FAN_BIAS_SILENT.equals(value)) return 0xFF69D98B;
        if (AutoPerfTuner.FAN_BIAS_COOL.equals(value)) return 0xFF4DD0E1;
        return 0xFF5FB8FF;
    }

    /** Changing the Auto fan bias keeps Auto running and applies on its next tick. */
    static void setFanBias(Context context, String bias) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        Prefs prefs = new Prefs(app);
        prefs.setAutoPerfFanBias(bias);
        if (prefs.autoPerfEnabled()) AutoPerfService.start(app);
    }

    /** Toggle from UI/settings; hardware handoff happens on worker threads. */
    static void setEnabled(Context context, boolean on) {
        if (context == null) return;
        final Context app = context.getApplicationContext();
        final Prefs prefs = new Prefs(app);
        boolean was = prefs.autoPerfEnabled();
        if (was == on) {
            if (on) AutoPerfService.start(app);
            return;
        }
        prefs.setAutoPerfEnabled(on);
        if (on) {
            PerfTuneService.disable(app);
            PerAppTuneService.disable(app);
            FanControl.stopForAuto(app);
            AutoPerfService.start(app);
        } else {
            AutoPerfService.disable(app);
            new Thread(new Runnable() {
                @Override
                public void run() {
                    waitForAutoStop();
                    restoreManual(app);
                }
            }, "PavoAutoRestore").start();
        }
    }

    /**
     * Called on a background thread right before a manual clock preset is
     * applied: stops Auto, waits for its last write, and hands only the fan
     * back to manual/firmware so the caller's new clock preset is not clobbered.
     */
    static void stopForManualClocks(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        Prefs prefs = new Prefs(app);
        if (!prefs.autoPerfEnabled()) return;
        prefs.setAutoPerfEnabled(false);
        AutoPerfService.disable(app);
        waitForAutoStop();
        restoreManualFan(app);
    }

    /**
     * Called on a background thread right before a manual fan mode is applied:
     * stops Auto, waits for its last write, and hands only clocks back to the
     * saved manual/stock state so the caller's new fan mode is not clobbered.
     */
    static void stopForManualFan(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        Prefs prefs = new Prefs(app);
        if (!prefs.autoPerfEnabled()) return;
        prefs.setAutoPerfEnabled(false);
        AutoPerfService.disable(app);
        waitForAutoStop();
        restoreManualClocks(app);
    }

    static void stopForManual(Context context) {
        stopForManualClocks(context);
    }

    private static void waitForAutoStop() {
        long deadline = SystemClock.uptimeMillis() + 1500L;
        while (AutoPerfService.isRunning() && SystemClock.uptimeMillis() < deadline) {
            try {
                Thread.sleep(25L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        try {
            Thread.sleep(80L);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /** Re-applies the user's saved Tuner and Fan Control configuration. */
    static void restoreManual(Context context) {
        restoreManualClocks(context);
        restoreManualFan(context);
    }

    private static void restoreManualClocks(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        Prefs prefs = new Prefs(app);
        if (prefs.autoPerfEnabled()) return;

        // Clocks: restart the manual hold when it was active, otherwise apply
        // the saved static preset once or hand clocks back to the system.
        TuneConfig global = new TuneStore(app).global();
        boolean stock = global == null || PerfProfiles.STOCK.equals(global.profile);
        if (prefs.tunerServicesEnabled() && !stock) {
            if (prefs.tuneP0Max() <= 0 || prefs.tuneP6Max() <= 0
                    || prefs.tuneGpuMax() <= 0) {
                prefs.setTuneTargets(global.p0Max, global.p0Min, global.p0Gov,
                        global.p6Max, global.p6Min, global.p6Gov,
                        global.gpuMax, global.gpuMin);
            }
            if (prefs.perfHoldEnabled()) {
                PerfTuneService.start(app);
            } else if (!ExternalTuner.ownsClocks(app)) {
                PerfTuner.applyModeClocks(app, PerfTuner.currentMode(app));
            }
        } else if (!ExternalTuner.ownsClocks(app)) {
            PerfTuner.releaseClocksToSystem(app);
        }
    }

    private static void restoreManualFan(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        Prefs prefs = new Prefs(app);
        if (prefs.autoPerfEnabled()) return;

        // Fan: resume the saved mode/profile, or hand back to firmware.
        if (prefs.fanControlEnabled()) {
            if (new FanProfileStore(app).hasOverrides()) {
                PerAppFanService.start(app);
            } else {
                int mode = prefs.fanAppMode();
                if (FanProfile.isLoopMode(prefs, mode)) {
                    FanControl.start(app);
                } else if (!ExternalTuner.ownsFan(app)) {
                    FanWatchdog.disarm(app);
                    if (mode == PerfTuner.FAN_SMART) {
                        PerfTuner.releaseFanToFirmware(app);
                    } else if (mode == PerfTuner.FAN_OFF) {
                        PerfTuner.setFanOff(app);
                    } else if (mode == PerfTuner.FAN_MANUAL) {
                        int pct = prefs.fanManualPercent();
                        if (!VendorFan.setPercent(pct)) PerfTuner.setFanManual(pct);
                    } else {
                        PerfTuner.setFanMode(app, mode);
                    }
                }
            }
        } else if (!ExternalTuner.ownsFan(app)) {
            FanWatchdog.disarm(app);
            PerfTuner.releaseFanToFirmware(app);
        }
    }
}
