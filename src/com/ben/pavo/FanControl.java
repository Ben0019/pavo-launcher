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
        return prefs.fanControlEnabled()
                && FanProfile.isLoopMode(prefs.fanAppMode());
    }

    static void start(Context c) {
        if (!allowed(c)) return;
        if (PavoA11yService.isConnected()) {
            FanEngine.start(c);
            if (FanCurveService.isActive()) FanCurveService.stop(c);
        } else {
            FanCurveService.start(c);
            FanEngine.stop(c);
        }
    }

    static void update(Context c) {
        if (!allowed(c)) return;
        if (PavoA11yService.isConnected()) FanEngine.update(c);
        else FanCurveService.update(c);
    }

    static void stop(Context c) {
        if (c == null) return;
        FanEngine.stop(c);
        if (FanCurveService.isActive()) FanCurveService.stop(c);
    }

    /** Stop every Pavo fan loop/watchdog without writing a duty unless one was active. */
    static void handBack(final Context c) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        boolean active = FanEngine.isRunning() || FanCurveService.isActive()
                || PerAppFanService.isRunning();
        FanEngine.stop(app);
        app.stopService(new Intent(app, FanCurveService.class));
        PerAppFanService.disable(app);
        FanWatchdog.disarm(app);
        if (active) {
            new Thread(new Runnable() {
                @Override
                public void run() {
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
        FanEngine.stop(c);
        Prefs prefs = new Prefs(c);
        if (!prefs.fanControlEnabled()) return;
        int mode = prefs.fanAppMode();
        if (FanProfile.isLoopMode(mode)) {
            if (!FanCurveService.isActive()) FanCurveService.start(c);
        }
    }
}
