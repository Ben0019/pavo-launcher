package com.ben.pavo;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Privileged charging controls. Odin firmware exposes charge separation
 * through its vendor Settings bridge; LineageOS has no vendor daemon and must
 * never be left with pmic_glink charge control disabled.
 *
 * <p>All hardware writes are serialized on one worker and verified. Callers on
 * the main thread or from activities/services must use {@link #requestSeparation}
 * or {@link #requestResetForSafety}; synchronous methods are for the controller
 * worker only.
 */
final class DeviceHealthController {
    private static final String USB_CHARGE_NODE = "/sys/class/qcom-battery/usb_charge_now";
    private static final String SEPARATION_SETTING = "is_charging_separation";
    private static final String CHARGE_CONTROL_EN = "/sys/class/qcom-battery/charge_control_en";
    private static final String START_THRESHOLD =
            "/sys/class/power_supply/battery/charge_control_start_threshold";
    private static final String END_THRESHOLD =
            "/sys/class/power_supply/battery/charge_control_end_threshold";
    private static final String LIMIT_NODE = "/sys/class/qcom-battery/limit_capacity_charge";
    private static final String LEGACY_LIMIT_SETTING = "percent_80_charge_limit";

    static final class Result {
        final boolean ok;
        final String message;

        Result(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }
    }

    interface Callback {
        void onResult(Result result);
    }

    private static final Object WRITE_LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PavoChargeControl");
        t.setDaemon(true);
        return t;
    });

    private DeviceHealthController() {}

    /** Runs a task in order with all charge-control reads/writes. */
    static void runSerialized(Runnable task) {
        if (task != null) WORKER.execute(task);
    }

    /** Queue a separation request; the callback runs on the main looper. */
    static void requestSeparation(final Context c, final boolean enabled, final Callback cb) {
        if (c == null) {
            if (cb != null) MAIN.post(() -> cb.onResult(
                    new Result(false, "Charge control unavailable")));
            return;
        }
        final Context app = c.getApplicationContext();
        WORKER.execute(() -> {
            Result r;
            try {
                r = setSeparation(app, enabled);
            } catch (Throwable t) {
                r = new Result(false, "Charge control failed");
            }
            if (cb != null) {
                final Result result = r;
                MAIN.post(() -> cb.onResult(result));
            }
        });
    }

    /**
     * Idempotent safety reset: clean old experimental charge-control state and
     * release vendor separation. Retries later if a write failed.
     */
    static void requestResetForSafety(final Context c, final boolean retry) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        WORKER.execute(() -> {
            Result r;
            try {
                r = resetForSafetyLocked(app);
            } catch (Throwable t) {
                r = new Result(false, "Charge reset failed");
            }
            if (!r.ok && retry) {
                MAIN.postDelayed(() -> requestResetForSafety(app, false), 15000L);
            }
        });
    }

    /** Synchronous implementation; call from the controller worker or guard worker. */
    static Result setSeparation(Context c, boolean enabled) {
        if (c == null) return new Result(false, "Charge control unavailable");
        synchronized (WRITE_LOCK) {
            if (nodeExists(c, USB_CHARGE_NODE)) {
                return setVendorSeparation(c, enabled);
            }
            // Never use pmic_glink charge_control_en to stop charging: it can
            // leave the device draining from battery with charging disabled.
            Result cleanup = disableStandardChargeControl(c);
            if (enabled) {
                return new Result(false, "Charge separation is not supported by this kernel");
            }
            return cleanup;
        }
    }

    static Result resetForSafetyLocked(Context c) {
        synchronized (WRITE_LOCK) {
            Result r;
            if (nodeExists(c, USB_CHARGE_NODE)) {
                r = setVendorSeparation(c, false);
            } else {
                r = disableStandardChargeControl(c);
            }
            cleanupLegacy(c);
            return r;
        }
    }

    private static Result setVendorSeparation(Context c, boolean enabled) {
        if (!enabled) {
            if (!runPrivileged("settings put system " + SEPARATION_SETTING + " 0")) {
                return new Result(false, "Charge separation did not respond");
            }
            if (DeviceHealthReader.isPlugged(c)
                    && !waitForNode(c, USB_CHARGE_NODE, 1, 1800L)) {
                return new Result(false, "Charge separation is still active");
            }
            return new Result(true, "Charge separation disabled");
        }
        if (!DeviceHealthReader.isPlugged(c)) {
            return new Result(false, "Connect the charger to enable separation");
        }
        // The vendor clears the hardware separation when the display sleeps
        // but leaves the settings value at 1. Rewriting the same value does
        // nothing, so force a 0 -> 1 transition to re-arm it.
        if (!runPrivileged("settings put system " + SEPARATION_SETTING + " 0")) {
            return new Result(false, "Charge separation did not respond");
        }
        SystemClock.sleep(160L);
        if (!runPrivileged("settings put system " + SEPARATION_SETTING + " 1")) {
            rollbackVendor(c);
            return new Result(false, "Charge separation did not respond");
        }
        if (waitForNode(c, USB_CHARGE_NODE, 0, 2000L)) {
            return new Result(true, "Charge separation enabled · running from charger");
        }
        // A second transition covers a slow vendor service after wake.
        if (!runPrivileged("settings put system " + SEPARATION_SETTING + " 0")) {
            rollbackVendor(c);
            return new Result(false, "Charge separation did not respond");
        }
        SystemClock.sleep(300L);
        if (!runPrivileged("settings put system " + SEPARATION_SETTING + " 1")) {
            rollbackVendor(c);
            return new Result(false, "Charge separation did not respond");
        }
        if (waitForNode(c, USB_CHARGE_NODE, 0, 2500L)) {
            return new Result(true, "Charge separation enabled · running from charger");
        }
        rollbackVendor(c);
        return new Result(false, "Odin charge separation did not respond");
    }

    private static void rollbackVendor(Context c) {
        runPrivileged("settings put system " + SEPARATION_SETTING + " 0");
        waitForNode(c, USB_CHARGE_NODE, 1, 1200L);
    }

    /**
     * SELinux hides the power_supply directories from the app, so existence
     * must be checked through the privileged read path as well.
     */
    private static boolean nodeExists(Context c, String path) {
        if (new File(path).exists()) return true;
        return DeviceHealthReader.text(c, path) != null;
    }

    /** Turn off any charge-control state left by the old experimental path. */
    private static Result disableStandardChargeControl(Context c) {
        if (!nodeExists(c, CHARGE_CONTROL_EN)) {
            return new Result(true, "Charging enabled");
        }
        String before = DeviceHealthReader.text(c, CHARGE_CONTROL_EN);
        if (before == null) {
            return new Result(false, "Charge control is unreadable");
        }
        if (!"0".equals(before.trim())) {
            if (!runPrivileged("echo 0 > " + CHARGE_CONTROL_EN)) {
                return new Result(false, "Could not disable standard charge control");
            }
        }
        if (!waitForNodeText(c, CHARGE_CONTROL_EN, "0", 1600L)) {
            return new Result(false, "Standard charge control is still enabled");
        }
        // Leave thresholds safe if another component ever re-enables the switch.
        runPrivileged("echo 100 > " + END_THRESHOLD
                + "; echo 95 > " + START_THRESHOLD);
        return new Result(true, "Charging enabled");
    }

    /** Clear old vendor charge-limit leftovers from earlier builds. */
    private static void cleanupLegacy(Context c) {
        runPrivileged("settings put system " + LEGACY_LIMIT_SETTING + " 0");
        if (nodeExists(c, LIMIT_NODE)) {
            String value = DeviceHealthReader.text(c, LIMIT_NODE);
            if (value != null && !"0".equals(value.trim())) {
                runPrivileged("echo 0 > " + LIMIT_NODE);
            }
        }
    }

    static boolean isSeparated(Context c) {
        if (c == null || !nodeExists(c, USB_CHARGE_NODE)) return false;
        if (!DeviceHealthReader.isPlugged(c)) return false;
        return DeviceHealthReader.num(c, USB_CHARGE_NODE, 1) == 0;
    }

    private static boolean waitForNode(Context c, String path, int expected, long timeoutMs) {
        long end = SystemClock.uptimeMillis() + timeoutMs;
        do {
            if (DeviceHealthReader.num(c, path, Integer.MIN_VALUE) == expected) return true;
            SystemClock.sleep(70L);
        } while (SystemClock.uptimeMillis() < end);
        return false;
    }

    private static boolean waitForNodeText(Context c, String path, String expected,
                                           long timeoutMs) {
        long end = SystemClock.uptimeMillis() + timeoutMs;
        do {
            String value = DeviceHealthReader.text(c, path);
            if (value != null && expected.equals(value.trim())) return true;
            SystemClock.sleep(70L);
        } while (SystemClock.uptimeMillis() < end);
        return false;
    }

    private static boolean runPrivileged(String command) {
        return PServer.available() && PServer.run(command);
    }
}
