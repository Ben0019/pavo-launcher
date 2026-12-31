package com.ben.pavo;

import android.content.Context;
import android.content.Intent;

import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Central fan ownership and reconciliation.
 *
 * <p>Decides whether the firmware, a global loop, the per-app watcher or a
 * static mode (OFF/LOW/MANUAL) owns the blower. Every entry point (launcher,
 * accessibility host, feature toggle, Quick Controls, backup restore) goes
 * through {@link #reconcile(Context)} so transitions cannot leave a stale loop
 * or a stuck duty behind.</p>
 */
final class FanControl {
    private FanControl() {}

    private static final ScheduledThreadPoolExecutor IO = new ScheduledThreadPoolExecutor(
            1, r -> {
                Thread t = new Thread(r, "PavoFanControl");
                t.setDaemon(true);
                return t;
            });
    static {
        IO.setRemoveOnCancelPolicy(true);
    }

    private static final Object GEN_LOCK = new Object();
    private static long releaseGeneration;
    private static long applyGeneration;
    private static boolean releaseForcePending;
    private static volatile float lastControlTemp;

    static boolean hasFan(Context c) {
        if (c == null) return false;
        DeviceProfile p = DeviceProfile.get(c.getApplicationContext());
        return p != null && p.fanControl && p.fanDir != null && !p.fanDir.isEmpty();
    }

    static boolean anyLoopRunning() {
        return FanEngine.isRunning() || FanCurveService.isActive()
                || PerAppFanService.isRunning();
    }

    static void noteControlTemp(float temp) {
        if (Float.isFinite(temp) && temp > 0f) lastControlTemp = temp;
    }

    /** Damped temperature followed by whichever Pavo loop is active. */
    static float controlTemp() {
        return lastControlTemp;
    }

    static void resetControlTemp() {
        lastControlTemp = 0f;
    }

    private static boolean wasTouched(Prefs prefs) {
        // Older builds did not persist the flag; assume they may have written
        // the fan once so a first hand-back after upgrading is never skipped.
        return prefs.fanPavoTouched()
                || (!prefs.hasFanPavoTouched() && prefs.defaultsApplied());
    }

    private static boolean hasOverrides(Context c) {
        return new FanProfileStore(c.getApplicationContext()).hasOverrides();
    }

    static void cancelPendingRelease() {
        synchronized (GEN_LOCK) {
            releaseGeneration++;
            releaseForcePending = false;
        }
    }

    /** Idempotent truth pass: stop stale owners, then start the active one. */
    static void reconcile(Context c) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        Prefs prefs = new Prefs(app);
        if (prefs.autoPerfEnabled()) {
            stopGlobal(app);
            PerAppFanService.disable(app);
            cancelPendingRelease();
            return;
        }
        if (!prefs.fanControlEnabled() || !hasFan(app)) {
            stopGlobal(app);
            PerAppFanService.disable(app);
            if (!prefs.fanControlEnabled()) scheduleRelease(app, 0L, false);
            return;
        }
        if (hasOverrides(app)) {
            stopGlobal(app);
            PerAppFanService.start(app);
            return;
        }
        if (PerAppFanService.isRunning()) PerAppFanService.disable(app);
        int mode = prefs.fanAppMode();
        if (FanProfile.isLoopMode(prefs, mode)) {
            startLoop(app);
            return;
        }
        stopGlobal(app);
        if (ExternalTuner.ownsFan(app)) return;
        if (mode == PerfTuner.FAN_SMART) {
            // Untouched STOCK hands any Pavo-written blower state back. When
            // Pavo never touched it, do not bounce the firmware curve.
            scheduleRelease(app, 0L, false);
            return;
        }
        scheduleStatic(app, mode, prefs.fanManualPercent());
    }

    private static void startLoop(Context app) {
        if (PavoA11yService.isConnected()) {
            FanEngine.start(app);
            if (FanCurveService.isActive()) FanCurveService.stop(app);
        } else {
            FanCurveService.start(app);
            if (FanEngine.isRunning()) FanEngine.stop(app);
        }
    }

    static void start(Context c) {
        reconcile(c);
    }

    static void update(Context c) {
        reconcile(c);
    }

    private static void stopGlobal(Context c) {
        if (c == null) return;
        Context app = c.getApplicationContext();
        FanEngine.stop(app);
        if (FanCurveService.isActive()) FanCurveService.stop(app);
    }

    static void stop(Context c) {
        if (c == null) return;
        stopGlobal(c.getApplicationContext());
    }

    /** Stop manual fan loops as Auto takes ownership of the blower. */
    static void stopForAuto(Context c) {
        if (c == null) return;
        Context app = c.getApplicationContext();
        stopGlobal(app);
        PerAppFanService.disable(app);
        cancelPendingRelease();
    }

    /**
     * Stop every Pavo fan owner and hand a Pavo-written blower back to the
     * firmware. Coalesced through one worker so overlapping transitions cannot
     * bounce the hardware out of order.
     */
    static void handBack(Context c) {
        if (c == null) return;
        Context app = c.getApplicationContext();
        Prefs prefs = new Prefs(app);
        int mode = prefs.fanAppMode();
        boolean force = anyLoopRunning() || wasTouched(prefs)
                || FanProfile.isLoopMode(prefs, mode)
                || mode == PerfTuner.FAN_OFF || mode == PerfTuner.FAN_LOW
                || mode == PerfTuner.FAN_MANUAL;
        stopGlobal(app);
        try {
            app.stopService(new Intent(app, FanCurveService.class));
        } catch (Throwable ignored) {
        }
        PerAppFanService.disable(app);
        scheduleRelease(app, 0L, force);
    }

    static void release(Context c) {
        handBack(c);
    }

    static void scheduleReleaseFromLoop(Context c, long delayMs) {
        if (c == null) return;
        scheduleRelease(c.getApplicationContext(), delayMs, false);
    }

    private static void scheduleRelease(final Context app, final long delayMs,
                                        final boolean force) {
        final long gen;
        synchronized (GEN_LOCK) {
            gen = ++releaseGeneration;
            if (force) releaseForcePending = true;
        }
        IO.schedule(() -> {
            boolean useForce;
            synchronized (GEN_LOCK) {
                if (gen != releaseGeneration) return;
                useForce = force || releaseForcePending;
            }
            boolean released = releaseNowIfSafe(app, useForce, false);
            boolean blocked = ExternalTuner.ownsFan(app)
                    || new Prefs(app).autoPerfEnabled();
            boolean needRetry = !released && !anyLoopRunning()
                    && (ExternalTuner.ownsFan(app)
                    || new Prefs(app).fanPavoTouched());
            synchronized (GEN_LOCK) {
                // Keep a forced hand-back alive while a loop shuts down, an
                // external owner holds the fan, or the write failed.
                if (released || (!anyLoopRunning() && !blocked && !needRetry)) {
                    releaseForcePending = false;
                }
                if (needRetry && gen == releaseGeneration) {
                    IO.schedule(() -> {
                        boolean retry = false;
                        synchronized (GEN_LOCK) {
                            retry = releaseForcePending || new Prefs(app).fanPavoTouched();
                        }
                        if (retry) scheduleRelease(app, 0L, false);
                    }, 3000L, TimeUnit.MILLISECONDS);
                }
            }
        }, Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
    }

    /** Used by AutoPerfService on its own background thread. */
    static boolean releaseFanForAuto(Context c) {
        if (c == null) return false;
        Context app = c.getApplicationContext();
        boolean released = releaseNowIfSafe(app, true, true);
        if (!released && new Prefs(app).fanPavoTouched()) {
            scheduleRelease(app, 3000L, true);
        }
        return released;
    }

    static boolean releaseNowIfSafe(Context app, boolean force, boolean allowWhileAuto) {
        if (anyLoopRunning()) return false;
        Prefs prefs = new Prefs(app);
        if (!allowWhileAuto && prefs.autoPerfEnabled()) return false;
        if (ExternalTuner.ownsFan(app)) return false;
        int mode = prefs.fanAppMode();
        boolean staticMode = !hasOverrides(app) && prefs.fanControlEnabled()
                && (mode == PerfTuner.FAN_OFF || mode == PerfTuner.FAN_LOW
                || mode == PerfTuner.FAN_MANUAL);
        boolean released = false;
        if (!staticMode && (force || wasTouched(prefs))) {
            if (PerfTuner.releaseFanToFirmware(app)) {
                prefs.setFanPavoTouched(false);
                released = true;
            }
        }
        if ((allowWhileAuto || !prefs.autoPerfEnabled()) && !anyLoopRunning()
                && !ExternalTuner.ownsFan(app)) {
            FanWatchdog.disarm(app);
        }
        return released;
    }

    private static void scheduleStatic(final Context app, final int mode,
                                       final int manualPct) {
        final long gen;
        synchronized (GEN_LOCK) {
            gen = ++applyGeneration;
        }
        applyStaticTask(app, mode, manualPct, gen);
    }

    private static void applyStaticTask(final Context app, final int mode,
                                        final int manualPct, final long gen) {
        IO.execute(() -> {
            synchronized (GEN_LOCK) {
                if (gen != applyGeneration) return;
            }
            Prefs prefs = new Prefs(app);
            if (!prefs.fanControlEnabled() || prefs.autoPerfEnabled()
                    || !hasFan(app) || hasOverrides(app)) {
                return;
            }
            if (prefs.fanAppMode() != mode) return;
            if (FanProfile.isLoopMode(prefs, mode)) return;
            if (ExternalTuner.ownsFan(app)) {
                // Winplay/the system holds the fan right now; defer instead of
                // writing over it, retrying until the claim clears.
                synchronized (GEN_LOCK) {
                    if (gen != applyGeneration) return;
                }
                IO.schedule(() -> applyStaticTask(app, mode, manualPct, gen),
                        3000L, TimeUnit.MILLISECONDS);
                return;
            }
            synchronized (GEN_LOCK) {
                if (gen != applyGeneration) return;
            }
            boolean ok;
            if (mode == PerfTuner.FAN_OFF) {
                ok = PerfTuner.setFanOff(app);
            } else if (mode == PerfTuner.FAN_LOW) {
                ok = PerfTuner.setFanMode(app, PerfTuner.FAN_LOW);
            } else if (mode == PerfTuner.FAN_MANUAL) {
                ok = VendorFan.setPercent(manualPct) || PerfTuner.setFanManual(manualPct);
            } else {
                return;
            }
            if (ok) prefs.setFanPavoTouched(true);
        });
    }

    /** Called when the accessibility host goes away: keep Pavo-controlled curves running. */
    static void fallback(Context c) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        FanEngine.stop(app);
        Prefs prefs = new Prefs(app);
        if (!prefs.fanControlEnabled()) {
            scheduleRelease(app, 200L, false);
            return;
        }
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
        } else if (mode != PerfTuner.FAN_SMART) {
            scheduleStatic(app, mode, prefs.fanManualPercent());
        }
    }
}
