package com.ben.pavo;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

/**
 * Fan loop hosted by {@link PavoA11yService}.
 *
 * <p>Accessibility services are bound by the system, so the process stays
 * alive without a foreground service (and without a persistent notification).
 * The loop itself is the same controller the old FanCurveService used.</p>
 */
final class FanEngine {
    private static final Object LOCK = new Object();

    private static Context app;
    private static HandlerThread thread;
    private static Handler handler;
    private static volatile boolean running;
    private static volatile float controlTemp;

    private static int lastDuty = -1;
    private static String lastCurve = "";
    private static final FanCurveController controller = new FanCurveController();
    private static final FanTempGuard tempGuard = new FanTempGuard();
    private static boolean manualHeld;
    private static boolean modeNormalized;
    /** True while another app's tuner owns the fan and our loop is yielding. */
    private static boolean yieldedToExternal;
    private static long startedAt;

    private FanEngine() {}

    static boolean isRunning() {
        return running;
    }

    /** Temperature the controller is actually following (after damping). */
    static float controlTemp() {
        return controlTemp;
    }

    static void start(Context c) {
        if (c == null) return;
        synchronized (LOCK) {
            app = c.getApplicationContext();
            if (thread == null || !thread.isAlive()) {
                thread = new HandlerThread("PavoFan");
                thread.start();
                handler = new Handler(thread.getLooper());
            }
            // Already controlling: updates must not reset the controller or
            // start another three-second warm-up (which leaves the firmware in
            // charge while every UI tweak restarts the loop).
            if (running) return;
            running = true;
            controlTemp = 0f;
            tempGuard.reset();
            FanWatchdog.arm(app);
            startedAt = SystemClock.uptimeMillis();
            lastDuty = -1;
            manualHeld = false;
            modeNormalized = false;
            yieldedToExternal = false;
            lastCurve = "";
            controller.reset();
            handler.removeCallbacks(tick);
            handler.post(tick);
        }
    }

    static void update(Context c) {
        start(c);
    }

    static void stop(Context c) {
        final Context target;
        synchronized (LOCK) {
            if (!running) return;
            running = false;
            controlTemp = 0f;
            if (handler != null) handler.removeCallbacks(tick);
            target = c != null ? c.getApplicationContext() : app;
        }
        if (target == null) return;
        // Hand the blower back to the firmware curve instead of leaving it at
        // whatever duty the loop last wrote - but do not override a mode the
        // user just picked (OFF/LOW/MANUAL are applied separately).  The old
        // unconditional SMART write raced the OFF write, so OFF sometimes
        // ended up back on the smart curve.
        // Only disarm the root watchdog when no other Pavo fan loop remains.
        // During an Auto takeover keep it armed until Auto's loop starts beating.
        if (!FanCurveService.isActive() && !PerAppFanService.isRunning()
                && !new Prefs(target).autoPerfEnabled()) {
            FanWatchdog.disarm(target);
        }
        final int selected = new Prefs(target).fanAppMode();
        if (!FanProfile.isLoopMode(selected)) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(500L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return;
                }
                // Another Pavo loop may have taken over (accessibility host
                // switch or per-app watcher); never let this release thread
                // stomp the duty that loop is now applying.
                if (FanEngine.isRunning() || FanCurveService.isActive()
                        || PerAppFanService.isRunning()
                        || new Prefs(target).autoPerfEnabled()
                        || ExternalTuner.ownsFan(target)) return;
                PerfTuner.releaseFanToFirmware(target);
            }
        }, "PavoFanRelease");
        t.start();
    }

    private static final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running || app == null) return;
            Prefs prefs = new Prefs(app);
            if (prefs.autoPerfEnabled()) {
                running = false;
                return;
            }
            if (!prefs.fanControlEnabled()) {
                running = false;
                if (!FanCurveService.isActive() && !PerAppFanService.isRunning()) {
                    FanWatchdog.disarm(app);
                }
                return;
            }
            FanWatchdog.beat(app);
            if (ExternalTuner.ownsFan(app)) {
                // A game in the Winlator fork drives the fan; take it back afresh afterwards.
                yieldedToExternal = true;
                lastCurve = "";
                manualHeld = false;
                modeNormalized = false;
                Handler h = handler;
                if (h != null) h.postDelayed(this, 1000L);
                return;
            }
            boolean resumedFromExternal = yieldedToExternal;
            if (resumedFromExternal) {
                yieldedToExternal = false;
                // The other tuner may have left the blower at 100%. Start from
                // the curve value immediately instead of seeding the controller
                // with that stale duty and re-writing it (which kept the fan at
                // full speed for ten-plus seconds after the game closed).
                lastCurve = "";
                manualHeld = false;
                modeNormalized = false;
                controller.reset();
            }
            int appMode = prefs.fanAppMode();
            if (!FanProfile.isLoopMode(appMode)) {
                stop(app);
                return;
            }
            boolean high = appMode == PerfTuner.FAN_HIGH;
            boolean hold = appMode == FanActivity.MODE_HOLD;
            String preset = FanCurve.presetCurve(prefs, appMode);
            if (!modeNormalized) {
                modeNormalized = true;
                // Leave the firmware on a sane preset. Our duty writes below
                // override its curve and cancel its loop; if this process is
                // ever reclaimed, the vendor curve keeps the blower running.
                PerfTuner.setFanMode(app, PerfTuner.FAN_SMART);
            }
            float[] temps = PerfTuner.readTemperaturesRaw();
            float source = FanCurve.sourceTemp(temps[0], temps[1], prefs.fanTempSource());
            float temp = Math.max(source, 0f);
            boolean warmup = SystemClock.uptimeMillis() - startedAt < 3000L;
            temp = tempGuard.resolve(temp);
            String curve = high ? FanCurve.flat(100)
                    : hold ? FanCurve.holdServiceCurve(prefs, prefs.fanHoldTargetC(), prefs.fanHoldDuty())
                    : preset;
            if (!curve.equals(lastCurve)) {
                lastCurve = curve;
                controller.reset();
                // Keep the fan where it is and ease from there - except after
                // an external tuner, where the current duty is theirs, not ours.
                if (!resumedFromExternal) controller.seed(PerfTuner.fanPercent(app));
            }
            // High is a hard maximum: do not ease into it.
            controller.setResponse(prefs.fanResponse());
            int duty = high ? 100
                    : controller.next(curve, temp, SystemClock.uptimeMillis(), false, hold);
            controlTemp = controller.filteredTemp();
            if (warmup) duty = -1;
            if (duty >= 0) {
                lastDuty = duty;
                if (!VendorFan.setPercent(duty)) {
                    if (manualHeld) {
                        PerfTuner.setFanDuty(duty);
                    } else {
                        PerfTuner.setFanManual(duty);
                        manualHeld = true;
                    }
                }
            } else if (!warmup
                    && PerfTuner.fanManualDrifted(app, controller.applied())) {
                if (!VendorFan.setPercent(controller.applied())) {
                    PerfTuner.setFanManual(controller.applied());
                }
            }
            Handler h = handler;
            if (h != null) h.postDelayed(this, high ? 750L : hold ? 1000L : 500L);
        }
    };
}
