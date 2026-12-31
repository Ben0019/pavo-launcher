package com.ben.pavo;

import android.content.Context;
import android.provider.Settings;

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
                    startTuning(app);
                } else {
                    stopTuning(app);
                }
                if (onComplete != null) onComplete.run();
                break;
            }
            case FAN: {
                prefs.setFanControlEnabled(on);
                if (on) {
                    // Preserve the user's saved fan mode and per-app profiles;
                    // reconcile starts whatever is now active.
                    FanControl.reconcile(app);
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
                final boolean hadAuto = store.autoSeparation();
                final boolean hadLimit = store.limitEnabled();
                if (on) {
                    // Manual separation takes over from automatic rules. Let a
                    // running guard observe no active rule and stop itself
                    // without releasing this manual request.
                    if (hadAuto) store.setAutoSeparation(false);
                    if (hadLimit) store.setLimitEnabled(false);
                }
                store.setSeparated(on);
                DeviceHealthController.requestSeparation(app, on,
                        new DeviceHealthController.Callback() {
                            @Override public void onResult(DeviceHealthController.Result r) {
                                if (!r.ok) {
                                    store.setSeparated(!on);
                                    if (on) {
                                        if (hadAuto) store.setAutoSeparation(true);
                                        if (hadLimit) store.setLimitEnabled(true);
                                        if (hadAuto || hadLimit) {
                                            BatteryGuardService.armIfNeeded(app);
                                        }
                                    }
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
                if (on && !Settings.canDrawOverlays(app)) {
                    LToast.makeText(app,
                            "Allow Pavo to display over other apps first",
                            android.widget.Toast.LENGTH_LONG).show();
                } else {
                    prefs.setPerfOverlay(on);
                    if (on) PerfOverlayService.start(app);
                    else PerfOverlayService.stop(app);
                }
                if (onComplete != null) onComplete.run();
                break;
            }
            case DRAWER: {
                if (on) {
                    String key = Prefs.DRAWER_SHORTCUT;
                    if (key.equals(prefs.perfControllerRaw())) {
                        prefs.setPerfControllerRaw("");
                    }
                    if (key.equals(prefs.perfLogControllerRaw())) {
                        prefs.setPerfLogControllerRaw("");
                    }
                    if (key.equals(prefs.quickControllerRaw())) {
                        prefs.setQuickControllerRaw("");
                    }
                    if (key.equals(prefs.recentsShortRaw())) {
                        prefs.setRecentsShortRaw("");
                    }
                    prefs.setDrawerControllerRaw(key);
                    if (PavoInputService.shouldRun(app)) {
                        PavoInputService.ensureStarted(app);
                    }
                } else {
                    prefs.setDrawerControllerRaw("");
                }
                if (onComplete != null) onComplete.run();
                break;
            }
            default:
                if (onComplete != null) onComplete.run();
                break;
        }
    }

    /**
     * Reconciles the tuner off the main thread: seeds Balanced only when no
     * saved config exists and the user opted in, then lets TuneControl restore
     * the saved profile, per-app overrides and HOLD preference. Auto and
     * external tuners always win.
     */
    private static void startTuning(final Context app) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Prefs prefs = new Prefs(app);
                    if (prefs.autoPerfEnabled()) {
                        TuneControl.reconcile(app);
                        return;
                    }
                    if (new TuneStore(app).global() == null) {
                        Defaults.applyTuning(app);
                    }
                    TuneControl.reconcile(app);
                } catch (Throwable ignored) {
                }
            }
        }, "pavo-feature-tuner").start();
    }

    /** Stops tuner services, waits for their last write, then releases safely. */
    private static void stopTuning(final Context app) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    PerfTuneService.disable(app);
                    PerAppTuneService.disable(app);
                    long deadline = android.os.SystemClock.uptimeMillis() + 3000L;
                    while ((PerfTuneService.isRunning() || PerAppTuneService.isRunning())
                            && android.os.SystemClock.uptimeMillis() < deadline) {
                        try {
                            Thread.sleep(20L);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    // Reconcile with the current switches: when still off this
                    // clears targets and releases clocks through TuneControl;
                    // Auto and external owners are never overwritten.
                    TuneControl.reconcile(app);
                } catch (Throwable ignored) {
                }
            }
        }, "pavo-untune").start();
    }

}
