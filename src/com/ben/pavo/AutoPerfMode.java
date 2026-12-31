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
    private static final java.util.concurrent.atomic.AtomicLong RESTORE_GEN =
            new java.util.concurrent.atomic.AtomicLong();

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
            RESTORE_GEN.incrementAndGet();
            PerfTuneService.disable(app);
            PerAppTuneService.disable(app);
            FanControl.stopForAuto(app);
            AutoPerfService.start(app);
        } else {
            final long gen = RESTORE_GEN.incrementAndGet();
            AutoPerfService.disable(app);
            new Thread(new Runnable() {
                @Override
                public void run() {
                    if (!waitForAutoStop()) return;
                    if (gen != RESTORE_GEN.get() || new Prefs(app).autoPerfEnabled()) return;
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
        final long gen = RESTORE_GEN.incrementAndGet();
        prefs.setAutoPerfEnabled(false);
        AutoPerfService.disable(app);
        if (!waitForAutoStop()) return;
        if (gen != RESTORE_GEN.get() || new Prefs(app).autoPerfEnabled()) return;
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
        final long gen = RESTORE_GEN.incrementAndGet();
        prefs.setAutoPerfEnabled(false);
        AutoPerfService.disable(app);
        if (!waitForAutoStop()) return;
        if (gen != RESTORE_GEN.get() || new Prefs(app).autoPerfEnabled()) return;
        restoreManualClocks(app);
    }

    static void stopForManual(Context context) {
        stopForManualClocks(context);
    }

    private static boolean waitForAutoStop() {
        long deadline = SystemClock.uptimeMillis() + 15000L;
        while (AutoPerfService.isRunning() && SystemClock.uptimeMillis() < deadline) {
            try {
                Thread.sleep(20L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return !AutoPerfService.isRunning();
    }

    /** Re-applies the user's saved Tuner and Fan Control configuration. */
    static void restoreManual(Context context) {
        restoreManualClocks(context);
        restoreManualFan(context);
    }

    private static void restoreManualClocks(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        if (new Prefs(app).autoPerfEnabled()) return;
        TuneControl.restoreManualClocks(app);
    }

    private static void restoreManualFan(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        Prefs prefs = new Prefs(app);
        if (prefs.autoPerfEnabled()) return;

        // Fan: resume the saved mode/profile, or hand back to firmware.
        if (!prefs.fanControlEnabled()) {
            if (prefs.fanPavoTouched()) FanControl.release(app);
            else FanWatchdog.disarm(app);
            return;
        }
        FanControl.reconcile(app);
    }
}
