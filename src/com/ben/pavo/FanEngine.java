package com.ben.pavo;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;

/**
 * Fan loop hosted by {@link PavoA11yService}.
 *
 * <p>Accessibility services are bound by the system, so the process stays
 * alive without a foreground service (and without a persistent notification).
 * The loop shares {@link FanLoop}'s controller, seeding, warm-up and watchdog
 * contract with the other fan hosts.</p>
 */
final class FanEngine {
    private static final Object LOCK = new Object();

    private static Context app;
    private static HandlerThread thread;
    private static Handler handler;
    private static volatile boolean running;
    private static volatile float controlTemp;
    private static final FanLoop loop = new FanLoop();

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
            if (!FanControl.hasFan(app)) return;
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
            loop.begin(app);
            if (handler != null) {
                handler.removeCallbacks(tick);
                handler.post(tick);
            }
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
            FanControl.resetControlTemp();
            if (handler != null) handler.removeCallbacks(tick);
            loop.stop(app);
            target = c != null ? c.getApplicationContext() : app;
        }
        if (target == null) return;
        FanControl.scheduleReleaseFromLoop(target, 500L);
    }

    private static final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running || app == null) return;
            Prefs prefs = new Prefs(app);
            if (prefs.autoPerfEnabled() || !prefs.fanControlEnabled()
                    || !FanControl.hasFan(app)) {
                stop(app);
                return;
            }
            int appMode = prefs.fanAppMode();
            if (!FanProfile.isLoopMode(prefs, appMode)) {
                stop(app);
                return;
            }
            String curve = FanCurve.managedCurve(prefs, appMode);
            if (curve == null) {
                stop(app);
                return;
            }
            boolean high = appMode == PerfTuner.FAN_HIGH;
            boolean hold = appMode == FanActivity.MODE_HOLD;
            long next = loop.step(app, prefs, curve, high, hold);
            controlTemp = loop.controlTemp();
            if (!running || next < 0L) {
                if (next < 0L) stop(app);
                return;
            }
            Handler h = handler;
            if (h != null) h.postDelayed(this, next);
        }
    };
}
