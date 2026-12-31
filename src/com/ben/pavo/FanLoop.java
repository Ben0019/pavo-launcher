package com.ben.pavo;

import android.content.Context;
import android.os.SystemClock;

/**
 * Shared managed-curve loop state used by FanEngine, FanCurveService and
 * PerAppFanService: seeding, 3 s warm-up, one-time SMART normalisation,
 * watchdog/external-yield handling and de-duplicated duty writes.
 */
final class FanLoop {
    private final FanCurveController controller = new FanCurveController();
    private final FanTempGuard tempGuard = new FanTempGuard();
    private final FanWakeLock wakeLock = new FanWakeLock();
    private String lastCurve = "";
    private boolean started;
    private boolean modeNormalized;
    private boolean yieldedToExternal;
    private boolean manualHeld;
    private boolean touched;
    private long startedAt;
    private int lastWritten = -1;
    private volatile boolean cancelled;

    void begin(Context c) {
        controller.reset();
        tempGuard.reset();
        lastCurve = "";
        modeNormalized = false;
        yieldedToExternal = false;
        manualHeld = false;
        touched = false;
        startedAt = SystemClock.uptimeMillis();
        lastWritten = -1;
        started = true;
        cancelled = false;
        FanControl.cancelPendingRelease();
        wakeLock.acquire(c, "loop");
        FanWatchdog.arm(c);
    }

    /** Stop the managed loop timing/wake lock; caller decides watchdog/release. */
    void stop(Context c) {
        cancelled = true;
        started = false;
        wakeLock.release();
    }

    boolean isStarted() {
        return started;
    }

    boolean isYielded() {
        return yieldedToExternal;
    }

    float controlTemp() {
        return controller.filteredTemp();
    }

    int applied() {
        return controller.applied();
    }

    static long delayFor(boolean high, boolean hold) {
        return high ? 750L : hold ? 1000L : 500L;
    }

    /**
     * Perform one managed-curve tick.
     *
     * @return delay in milliseconds until the next tick, or -1 when the caller
     *         should stop the loop (no curve).
     */
    long step(Context c, Prefs prefs, String curve, boolean high, boolean hold) {
        if (curve == null) return -1L;
        if (!started) begin(c);
        if (ExternalTuner.ownsFan(c)) {
            if (!yieldedToExternal) {
                yieldedToExternal = true;
                lastCurve = "";
                manualHeld = false;
                modeNormalized = false;
                lastWritten = -1;
                controller.reset();
                tempGuard.reset();
                FanWatchdog.disarm(c);
            }
            return 1000L;
        }
        boolean resumedFromExternal = yieldedToExternal;
        if (resumedFromExternal) {
            yieldedToExternal = false;
            lastCurve = "";
            manualHeld = false;
            modeNormalized = false;
            lastWritten = -1;
            controller.reset();
            tempGuard.reset();
            startedAt = SystemClock.uptimeMillis() - 4000L;
            FanWatchdog.arm(c);
        }
        FanWatchdog.beat(c);
        if (!modeNormalized) {
            modeNormalized = true;
            // Leave the firmware on a sane preset. Our duty writes below
            // override its curve; if this process is reclaimed the vendor
            // curve keeps the blower running instead of the last mode.
            PerfTuner.setFanMode(c, PerfTuner.FAN_SMART);
            markTouched(prefs);
        }
        controller.setResponse(high ? FanCurveController.RESPONSE_FAST : prefs.fanResponse());
        boolean warmup = !resumedFromExternal
                && SystemClock.uptimeMillis() - startedAt < 3000L;
        if (!curve.equals(lastCurve)) {
            lastCurve = curve;
            controller.reset();
            // Keep the fan where it is and ease from there, except after an
            // external tuner, where the current duty is theirs, not ours.
            if (!resumedFromExternal) controller.seed(PerfTuner.fanPercent(c));
        }
        if (warmup) return delayFor(high, hold);

        float[] temps = PerfTuner.readTemperaturesRaw();
        float source = FanCurve.sourceTemp(temps[0], temps[1], prefs.fanTempSource());
        float temp = tempGuard.resolve(source);
        if (cancelled) return -1L;
        int duty = controller.next(curve, temp, SystemClock.uptimeMillis(), false, hold);
        int applied = controller.applied();
        FanControl.noteControlTemp(controller.filteredTemp());
        if (cancelled) return -1L;
        if (duty >= 0) {
            if (duty != lastWritten) {
                writeDuty(c, prefs, duty);
                lastWritten = duty;
            }
        } else if (applied >= 0 && PerfTuner.fanManualDrifted(c, applied)) {
            // Something else moved the blower; always re-assert, even when the
            // drift happened during the controller's deadband.
            writeDuty(c, prefs, applied);
            lastWritten = applied;
        }
        return delayFor(high, hold);
    }

    private void writeDuty(Context c, Prefs prefs, int duty) {
        if (VendorFan.setPercent(duty)) {
            if (manualHeld) {
                // Clear a stale manual fallback setting once the provider is
                // back so drift checks do not re-trigger every tick.
                PerfTuner.setFanMode(c, PerfTuner.FAN_SMART);
                manualHeld = false;
            }
        } else if (manualHeld) {
            PerfTuner.setFanDuty(duty);
        } else {
            PerfTuner.setFanManual(duty);
            manualHeld = true;
        }
        markTouched(prefs);
    }

    private void markTouched(Prefs prefs) {
        if (prefs != null && !touched) {
            prefs.setFanPavoTouched(true);
            touched = true;
        }
    }
}
