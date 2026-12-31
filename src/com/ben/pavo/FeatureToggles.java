package com.ben.pavo;

import android.content.Context;

/**
 * The optional services and overlays Pavo can run. A fresh install leaves every
 * one of them off; first-run setup (and each feature's own app) can turn them on
 * later. This is the single place that persists a switch and starts or stops the
 * matching service, so setup cannot drift from the app-side toggles.
 */
final class FeatureToggles {
    static final int TUNER = 0;
    static final int FAN = 1;
    static final int RGB = 2;
    static final int CHARGE_LIMIT = 3;
    static final int SEPARATION = 4;
    static final int AUTO_SEPARATION = 5;
    static final int HUD = 6;
    static final int DRAWER = 7;
    static final int COUNT = 8;

    private FeatureToggles() {
    }

    static boolean isOn(Context c, int feature) {
        Prefs prefs = new Prefs(c);
        DeviceHealthStore store = new DeviceHealthStore(c);
        switch (feature) {
            case TUNER:
                return prefs.tunerServicesEnabled();
            case FAN:
                return prefs.fanControlEnabled();
            case RGB:
                return prefs.rgbEnabled();
            case CHARGE_LIMIT:
                return store.limitEnabled();
            case SEPARATION:
                return store.separated();
            case AUTO_SEPARATION:
                return store.autoSeparation();
            case HUD:
                return prefs.perfOverlay();
            case DRAWER:
                return !prefs.drawerControllerRaw().isEmpty();
            default:
                return false;
        }
    }

    /** Persists the switch, then starts or stops whatever it controls. */
    static void set(Context c, int feature, boolean on) {
        set(c, feature, on, null);
    }

    static void set(Context c, int feature, boolean on, final Runnable onComplete) {
        if (c == null) {
            if (onComplete != null) onComplete.run();
            return;
        }
        final Context app = c.getApplicationContext();
        Prefs prefs = new Prefs(app);
        DeviceHealthStore store = new DeviceHealthStore(app);
        switch (feature) {
            case TUNER: {
                prefs.setTunerServicesEnabled(on);
                if (on) {
                    prefs.setPerfHoldEnabled(true);
                    startTuning(app);
                } else {
                    PerfTuneService.disable(app);
                    PerAppTuneService.disable(app);
                    final Context appCtx = app;
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                Thread.sleep(300L);
                            } catch (InterruptedException ignored) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                            if (!PerfTuneService.isRunning()
                                    && !ExternalTuner.ownsClocks(appCtx)) {
                                PerfTuner.releaseClocksToSystem(appCtx);
                            }
                        }
                    }, "pavo-untune").start();
                }
                if (onComplete != null) onComplete.run();
                break;
            }
            case FAN: {
                prefs.setFanControlEnabled(on);
                if (on) {
                    // Untouched STOCK stays system-controlled; a saved STOCK edit
                    // opts into Pavo's curve loop.
                    prefs.setFanAppMode(PerfTuner.FAN_SMART);
                    if (prefs.hasFanStockCurve()) FanControl.start(app);
                    else FanControl.handBack(app);
                } else {
                    FanControl.release(app);
                }
                if (onComplete != null) onComplete.run();
                break;
            }
            case RGB: {
                prefs.setRgbEnabled(on);
                if (!on) {
                    prefs.setRgbLeftMode(RgbControl.MODE_OFF);
                    prefs.setRgbRightMode(RgbControl.MODE_OFF);
                    RgbService.stop(app);
                }
                // On leaves the rings dark until the RGB app applies an effect.
                if (onComplete != null) onComplete.run();
                break;
            }
            case CHARGE_LIMIT: {
                store.setLimitEnabled(on);
                if (on) {
                    if (store.limitPercent() >= 100) store.setLimitPercent(80);
                    BatteryGuardService.armIfNeeded(app);
                } else if (store.autoSeparation()) {
                    BatteryGuardService.armIfNeeded(app);
                } else {
                    BatteryGuardService.stop(app);
                }
                if (onComplete != null) onComplete.run();
                break;
            }
            case SEPARATION: {
                if (on) {
                    // Manual separation takes over from automatic rules. Let a
                    // running guard observe no active rule and stop itself
                    // without releasing this manual request.
                    if (store.autoSeparation()) store.setAutoSeparation(false);
                    if (store.limitEnabled()) store.setLimitEnabled(false);
                }
                store.setSeparated(on);
                DeviceHealthController.requestSeparation(app, on,
                        new DeviceHealthController.Callback() {
                            @Override public void onResult(DeviceHealthController.Result r) {
                                if (!r.ok) {
                                    store.setSeparated(!on);
                                    LToast.makeText(app, r.message,
                                            android.widget.Toast.LENGTH_LONG).show();
                                }
                                if (onComplete != null) onComplete.run();
                            }
                        });
                break;
            }
            case AUTO_SEPARATION: {
                store.setAutoSeparation(on);
                if (on) {
                    BatteryGuardService.armIfNeeded(app);
                } else if (!store.limitEnabled() || store.limitPercent() >= 100) {
                    BatteryGuardService.stop(app);
                } else {
                    BatteryGuardService.armIfNeeded(app);
                }
                if (onComplete != null) onComplete.run();
                break;
            }
            case HUD: {
                prefs.setPerfOverlay(on);
                if (on) PerfOverlayService.start(app);
                else PerfOverlayService.stop(app);
                if (onComplete != null) onComplete.run();
                break;
            }
            case DRAWER: {
                prefs.setDrawerControllerRaw(on ? Prefs.DRAWER_SHORTCUT : "");
                if (on && PavoInputService.shouldRun(app)) {
                    PavoInputService.ensureStarted(app);
                }
                if (onComplete != null) onComplete.run();
                break;
            }
            default:
                if (onComplete != null) onComplete.run();
                break;
        }
    }

    /** Balanced clocks are written off the main thread; they retry until PServer answers. */
    private static void startTuning(final Context app) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                Defaults.applyTuning(app);
                Prefs prefs = new Prefs(app);
                TuneConfig cfg = new TuneStore(app).global();
                if (cfg != null && !PerfProfiles.STOCK.equals(cfg.profile)) {
                    prefs.setTuneTargets(cfg.p0Max, cfg.p0Min, cfg.p0Gov,
                            cfg.p6Max, cfg.p6Min, cfg.p6Gov, cfg.gpuMax, cfg.gpuMin);
                }
                if (prefs.perfHoldEnabled()) PerfTuneService.start(app);
                if (new TuneStore(app).hasOverrides()) PerAppTuneService.start(app);
            }
        }, "pavo-feature-tuner").start();
    }

}
