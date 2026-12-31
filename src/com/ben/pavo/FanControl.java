package com.ben.pavo;

import android.content.Context;
import android.content.Intent;

/**
 * Picks the fan-loop host: the accessibility service when it is connected
 * (zero notifications), otherwise the foreground FanCurveService.
 *
 * <p>STOCK (FAN_SMART) means the system owns the fan, so Pavo
 * starts no loop and hands any active loop back cleanly.</p>
 */
final class FanControl {
    private FanControl() {}

    private static boolean allowed(Context c) {
        if (c == null) return false;
        Prefs prefs = new Prefs(c);
        return !prefs.autoPerfEnabled()
                && prefs.fanControlEnabled()
                && FanProfile.isLoopMode(prefs, prefs.fanAppMode());
    }

    private static boolean hasOverrides(Context c) {
        if (c == null) return false;
        return new FanProfileStore(c.getApplicationContext()).hasOverrides();
    }

    static void start(Context c) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        if (hasOverrides(app)) {
            // Per-app profiles own the fan whenever overrides exist. Starting
            // the global loop as well makes the two controllers fight.
            stopGlobal(app);
            PerAppFanService.start(app);
            return;
        }
        if (!allowed(app)) return;
        if (PavoA11yService.isConnected()) {
            FanEngine.start(app);
            if (FanCurveService.isActive()) FanCurveService.stop(app);
        } else {
            FanCurveService.start(app);
            if (FanEngine.isRunning()) FanEngine.stop(app);
        }
    }

    static void update(Context c) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        if (hasOverrides(app)) {
            PerAppFanService.refresh(app);
            return;
        }
        if (!allowed(app)) return;
        if (PavoA11yService.isConnected()) FanEngine.update(app);
        else FanCurveService.update(app);
    }

    private static void stopGlobal(Context c) {
        if (c == null) return;
        FanEngine.stop(c);
        if (FanCurveService.isActive()) FanCurveService.stop(c);
    }

    static void stop(Context c) {
        if (c == null) return;
        stopGlobal(c);
    }

    /** Stop the manual fan loops as Auto takes ownership of the blower. */
    static void stopForAuto(Context c) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        stopGlobal(app);
        PerAppFanService.disable(app);
    }

    /** Stop every Pavo fan loop/watchdog without writing a duty unless one was active. */
    static void handBack(final Context c) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        boolean active = FanEngine.isRunning() || FanCurveService.isActive()
                || PerAppFanService.isRunning();
        stopGlobal(app);
        app.stopService(new Intent(app, FanCurveService.class));
        PerAppFanService.disable(app);
        FanWatchdog.disarm(app);
        if (active) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(500L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    // A quick toggle or host handoff may have started a new
                    // loop, or an external tuner may own the fan now.
                    if (FanEngine.isRunning() || FanCurveService.isActive()
                            || PerAppFanService.isRunning()
                            || new Prefs(app).autoPerfEnabled()
                            || ExternalTuner.ownsFan(app)) {
                        return;
                    }
                    PerfTuner.releaseFanToFirmware(app);
                }
            }, "PavoFanHandBack").start();
        }
    }

    /**
     * Pavo fan control was switched off: stop every loop without writing a
     * profile, and hand the blower back to the system's own control.
     */
    static void release(final Context c) {
        handBack(c);
    }

    /** Called when the accessibility host goes away: keep Pavo-controlled curves running. */
    static void fallback(Context c) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        FanEngine.stop(app);
        Prefs prefs = new Prefs(app);
        if (!prefs.fanControlEnabled()) return;
        if (prefs.autoPerfEnabled()) {
            AutoPerfService.start(app);
            return;
        }
        if (hasOverrides(app)) {
            PerAppFanService.start(app);
            return;
        }
        int mode = prefs.fanAppMode();
        if (FanProfile.isLoopMode(prefs, mode)) {
            if (!FanCurveService.isActive()) FanCurveService.start(app);
        }
    }
}
