package com.ben.pavo;

import android.content.Context;

/**
 * Picks the fan-loop host: the accessibility service when it is connected
 * (zero notifications), otherwise the foreground FanCurveService.
 */
final class FanControl {
    private FanControl() {}

    static void start(Context c) {
        if (c == null) return;
        if (!new Prefs(c).fanControlEnabled()) return;
        if (PavoA11yService.isConnected()) {
            FanEngine.start(c);
            if (FanCurveService.isActive()) FanCurveService.stop(c);
        } else {
            FanCurveService.start(c);
            FanEngine.stop(c);
        }
    }

    static void update(Context c) {
        if (c == null) return;
        if (!new Prefs(c).fanControlEnabled()) return;
        if (PavoA11yService.isConnected()) FanEngine.update(c);
        else FanCurveService.update(c);
    }

    static void stop(Context c) {
        if (c == null) return;
        FanEngine.stop(c);
        if (FanCurveService.isActive()) FanCurveService.stop(c);
    }

    /**
     * Pavo fan control was switched off: stop every loop without writing a
     * profile, and hand the blower back to the firmware's own curve.
     */
    static void release(final Context c) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        FanEngine.stop(app);
        app.stopService(new android.content.Intent(app, FanCurveService.class));
        PerAppFanService.disable(app);
        FanWatchdog.disarm(app);
        new Thread(new Runnable() {
            @Override
            public void run() {
                PerfTuner.releaseFanToFirmware(app);
            }
        }, "PavoFanRelease").start();
    }

    /** Called when the accessibility host goes away: keep the curve running. */
    static void fallback(Context c) {
        if (c == null) return;
        FanEngine.stop(c);
        Prefs prefs = new Prefs(c);
        if (!prefs.fanControlEnabled()) return;
        int mode = prefs.fanAppMode();
        if (mode == FanActivity.MODE_CURVE || FanCurve.isPresetMode(mode)
                || mode == FanActivity.MODE_HOLD
                || mode == PerfTuner.FAN_SMART || mode == PerfTuner.FAN_HIGH) {
            if (!FanCurveService.isActive()) FanCurveService.start(c);
        }
    }
}
