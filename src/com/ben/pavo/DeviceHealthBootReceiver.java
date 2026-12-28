package com.ben.pavo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

/** Restores the charge guard and clears stale charging stops after boot/updates. */
public final class DeviceHealthBootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(final Context context, Intent intent) {
        if (context == null || intent == null) return;
        final String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                && !Intent.ACTION_POWER_CONNECTED.equals(action)
                && !Intent.ACTION_POWER_DISCONNECTED.equals(action)) {
            return;
        }
        try {
            android.os.UserManager um = context.getSystemService(android.os.UserManager.class);
            if (um != null && !um.isUserUnlocked()) return;
        } catch (Throwable ignored) {
            return;
        }
        final PendingResult pending = goAsync();
        final Context app = context.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        DeviceHealthController.runSerialized(new Runnable() {
            @Override public void run() {
                boolean migrated = false;
                boolean resetOk = true;
                try {
                    DeviceHealthStore store = new DeviceHealthStore(app);
                    migrated = store.migrateSafeChargeRules();
                    if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                            || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
                        // A reboot/update must never inherit a stopped-charging
                        // state. Release it first, then re-arm only explicit rules.
                        store.clearSeparated();
                        store.setGuardSeparated(false);
                        resetOk = DeviceHealthController.resetForSafetyLocked(app).ok;
                    } else if (Intent.ACTION_POWER_DISCONNECTED.equals(action)) {
                        // Running on battery: restore normal charging immediately.
                        store.clearSeparated();
                        store.setGuardSeparated(false);
                        resetOk = DeviceHealthController.resetForSafetyLocked(app).ok;
                    } else if (Intent.ACTION_POWER_CONNECTED.equals(action)
                            && !migrated) {
                        resetOk = DeviceHealthController.resetForSafetyLocked(app).ok;
                    }
                } catch (Throwable ignored) {
                    resetOk = false;
                }
                if (!resetOk) {
                    DeviceHealthController.requestResetForSafety(app, true);
                }
                final boolean didMigrate = migrated;
                final boolean bootOrPower = Intent.ACTION_BOOT_COMPLETED.equals(action)
                        || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                        || Intent.ACTION_POWER_CONNECTED.equals(action)
                        || Intent.ACTION_POWER_DISCONNECTED.equals(action);
                if (bootOrPower && !didMigrate) {
                    main.post(new Runnable() {
                        @Override public void run() {
                            try {
                                BatteryGuardService.armIfNeeded(app);
                            } catch (Throwable ignored) {
                            } finally {
                                try { pending.finish(); } catch (Throwable ignored) {
                                }
                            }
                        }
                    });
                } else {
                    try { pending.finish(); } catch (Throwable ignored) {
                    }
                }
            }
        });
    }
}
