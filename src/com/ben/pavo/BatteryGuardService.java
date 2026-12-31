package com.ben.pavo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Keeps charge limiting / automatic separation working while Device Health is
 * closed. All hardware reads and writes happen on the worker thread; the main
 * looper only updates notifications and toasts.
 */
public final class BatteryGuardService extends Service {
    private static final String CHANNEL = "aurora_device_health_guard_v3";
    private static final int NOTIFICATION_ID = 0x42415448; // "BATH"
    private static final long POLL_MS = 5000L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PavoChargeGuard");
        t.setDaemon(true);
        return t;
    });
    private PowerManager.WakeLock wakeLock;
    private boolean wakeLockHeld;
    private DeviceHealthStore store;
    private boolean polling;
    private boolean pollInFlight;
    private volatile int generation;
    private int unpluggedPolls;
    private String lastStatus;
    private String lastToast = "";
    private int lastRepairPerf = Integer.MIN_VALUE;
    private int lastRepairFan = Integer.MIN_VALUE;
    private long lastRepairAt;

    private static final class GuardOutcome {
        boolean stop;
        boolean wakeHold;
        String statusTitle;
        String statusText;
        String toastKey;
        String toastSuffix;
    }

    static void start(Context c) {
        if (c == null) return;
        try {
            Intent i = new Intent(c, BatteryGuardService.class);
            ServiceNotifications.start(c, i);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Reconcile the guard with the persisted rules. Called from onResume,
     * Setup/Feature toggles and boot receivers.
     */
    static void armIfNeeded(Context c) {
        if (c == null) return;
        try {
            final Context app = c.getApplicationContext();
            DeviceHealthStore store = new DeviceHealthStore(app);
            boolean migrated = false;
            try {
                migrated = store.migrateSafeChargeRules();
            } catch (Throwable ignored) {
            }
            if (migrated) {
                store.clearSeparated();
                store.setGuardSeparated(false);
                DeviceHealthController.requestResetForSafety(app, true);
                return;
            }
            if (targetLevel(store) >= 0) {
                start(c);
                return;
            }
            stop(c);
            if (!store.separated()) {
                if (store.guardSeparated()) store.setGuardSeparated(false);
                DeviceHealthController.requestResetForSafety(app, true);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Idempotent safety cleanup/release through the serialized controller.
     * Without force, a manual separation request is left for the user.
     */
    static void releaseInBackground(final Context c, final boolean force) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        try {
            DeviceHealthStore store = new DeviceHealthStore(app);
            if (!force && store.separated()) return;
            if (force) store.clearSeparated();
            if (force || store.guardSeparated()) store.setGuardSeparated(false);
        } catch (Throwable ignored) {
        }
        DeviceHealthController.requestResetForSafety(app, true);
    }

    static void stop(Context c) {
        if (c == null) return;
        try {
            c.stopService(new Intent(c, BatteryGuardService.class));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        store = new DeviceHealthStore(this);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                    "Pavo:ChargeGuard");
            wakeLock.setReferenceCounted(false);
        }
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (store == null) store = new DeviceHealthStore(this);
        int target = targetLevel(store);
        boolean idle = target < 0;
        startForeground(NOTIFICATION_ID, notification(
                idle ? "Charge guard" : store.limitEnabled()
                        && (target == store.limitPercent() || !store.autoSeparation())
                        ? "Charge limit" : "Automatic charge separation",
                idle ? "Nothing to do" : target + "%"));
        if (idle) {
            setWakeLock(false);
            boolean manual = store.separated();
            boolean owned = store.guardSeparated();
            if (!manual) {
                if (owned) store.setGuardSeparated(false);
                DeviceHealthController.requestResetForSafety(
                        getApplicationContext(), true);
            } else {
                // Manual separation is not owned by this guard service.
                if (owned) store.setGuardSeparated(false);
            }
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        ServiceNotifications.hideLaterIfHosted(this, NOTIFICATION_ID, 8000L);
        if (!polling) {
            polling = true;
            main.post(poll);
        }
        return START_STICKY;
    }

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (!polling || pollInFlight) return;
            pollInFlight = true;
            final int gen = generation;
            worker.execute(new Runnable() {
                @Override
                public void run() {
                    final GuardOutcome out = new GuardOutcome();
                    try {
                        runGuardTick(out);
                    } catch (Throwable t) {
                        android.util.Log.w("BatteryGuard", "guard poll failed", t);
                    }
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            pollInFlight = false;
                            if (!polling || gen != generation) return;
                            if (out.stop) {
                                setWakeLock(false);
                                stopSelf();
                                return;
                            }
                            setWakeLock(out.wakeHold);
                            if (out.statusTitle != null) {
                                updateStatus(out.statusTitle, out.statusText);
                            }
                            if (out.toastKey != null) {
                                toastState(out.toastKey, out.toastSuffix);
                            }
                            if (polling) main.postDelayed(poll, POLL_MS);
                        }
                    });
                }
            });
        }
    };

    /** Runs entirely on the guard worker thread. */
    private void runGuardTick(GuardOutcome out) {
        // Heal a fan/performance pairing left by the charger or an older build,
        // but do not rewrite every poll while the pairing is already valid.
        repairFanModeIfNeeded();
        DeviceHealthReader.Snapshot snap = DeviceHealthReader.read(this);
        int threshold = targetLevel(store);
        if (threshold < 0) {
            boolean manual = store.separated();
            boolean owned = store.guardSeparated();
            if (!manual && (owned || snap.separated
                    || DeviceHealthController.isSeparated(this))) {
                DeviceHealthController.Result r =
                        DeviceHealthController.setSeparation(this, false);
                if (r.ok) store.setGuardSeparated(false);
            } else if (manual) {
                // Manual separation is owned by the user, not the guard.
                if (owned) store.setGuardSeparated(false);
            }
            out.stop = true;
            out.wakeHold = false;
            return;
        }
        out.wakeHold = false;
        if (snap.level < 0) return;

        if (snap.plugged) unpluggedPolls = 0;
        else unpluggedPolls++;
        boolean atLimit = snap.plugged && snap.level >= threshold;
        boolean release = unpluggedPolls >= 3 || snap.level <= threshold - 3;
        // Only hold a partial wake lock while limiting/separation is actively
        // engaged, not for the whole plugged idle/full period.
        out.wakeHold = snap.plugged && (atLimit || snap.separated);
        boolean manual = store.separated();
        boolean owned = store.guardSeparated();

        if (atLimit) {
            if (snap.separated) {
                if (!owned && !manual) {
                    // Adopt a separation left by a previous process so the
                    // limit can release it later.
                    store.setGuardSeparated(true);
                }
                out.statusTitle = "Charge separation active";
                out.statusText = snap.level + "%";
            } else {
                android.util.Log.i("BatteryGuard", "separating at "
                        + snap.level + "% (target " + threshold + "%)");
                DeviceHealthController.Result r =
                        DeviceHealthController.setSeparation(this, true);
                if (r.ok) {
                    store.setGuardSeparated(true);
                    out.statusTitle = "Charge separation active";
                    out.statusText = snap.level + "%";
                    out.toastKey = "Charge separation active";
                    out.toastSuffix = " · " + snap.level + "%";
                } else {
                    out.statusTitle = "Charge separation unavailable";
                    out.statusText = snap.level + "%";
                    out.toastKey = "Charge separation unavailable";
                    out.toastSuffix = "";
                }
            }
            return;
        }

        if (release) {
            boolean shouldRelease = owned
                    || (!manual && (snap.separated || unpluggedPolls >= 3));
            if (shouldRelease) {
                if (unpluggedPolls >= 3) {
                    android.util.Log.i("BatteryGuard", "cable removed; releasing separation");
                }
                DeviceHealthController.Result r =
                        DeviceHealthController.setSeparation(this, false);
                if (r.ok) {
                    store.setGuardSeparated(false);
                    out.statusTitle = "Charging normally";
                    out.statusText = threshold + "%";
                    out.toastKey = "Charging normally";
                    out.toastSuffix = " · " + threshold + "%";
                }
            }
        }
    }

    /**
     * Keep the firmware's fan/performance pairing legal for its tile, but only
     * rewrite on a mismatch (and rate-limit failed repairs) instead of every poll.
     */
    private void repairFanModeIfNeeded() {
        try {
            int perf = PerfTuner.currentMode(this);
            int fan;
            try {
                fan = android.provider.Settings.System.getInt(
                        getContentResolver(), "fan_mode", PerfTuner.FAN_SMART);
            } catch (Throwable ignored) {
                fan = PerfTuner.FAN_SMART;
            }
            if (PerfTuner.fanModeFitsPerformance(fan, perf)) {
                lastRepairPerf = perf;
                lastRepairFan = fan;
                return;
            }
            long now = android.os.SystemClock.uptimeMillis();
            if (perf == lastRepairPerf && fan == lastRepairFan
                    && now - lastRepairAt < 30000L) {
                return;
            }
            lastRepairPerf = perf;
            lastRepairFan = fan;
            lastRepairAt = now;
            PerfTuner.repairFanMode(this);
        } catch (Throwable ignored) {
        }
    }

    /** Lowest active charge ceiling, or -1 when neither guard is on. */
    static int targetLevel(DeviceHealthStore store) {
        int target = Integer.MAX_VALUE;
        if (store.limitEnabled() && store.limitPercent() < 100) {
            target = store.limitPercent();
        }
        if (store.autoSeparation() && store.autoLevel() < 100) {
            target = Math.min(target, store.autoLevel());
        }
        return target == Integer.MAX_VALUE ? -1 : target;
    }

    private void updateStatus(String title, String text) {
        String value = title + "|" + text;
        if (value.equals(lastStatus)) return;
        lastStatus = value;
        ServiceNotifications.update(this, NOTIFICATION_ID,
                notification(title, text));
    }

    private void setWakeLock(boolean hold) {
        if (wakeLock == null || hold == wakeLockHeld) return;
        try {
            if (hold) {
                wakeLock.acquire();
                wakeLockHeld = true;
            } else {
                wakeLock.release();
                wakeLockHeld = false;
            }
        } catch (Throwable ignored) {
        }
    }

    private void toastState(String key, String suffix) {
        final String text = Loc.s(this, key) + (suffix == null ? "" : suffix);
        if (text.equals(lastToast)) return;
        lastToast = text;
        android.util.Log.i("BatteryGuard", "toast: " + text);
        android.widget.Toast.makeText(getApplicationContext(), text,
                android.widget.Toast.LENGTH_SHORT).show();
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL,
                "Device health guard", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Automatic charge separation at the configured battery level");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification notification(String title, String text) {
        Intent open = new Intent(this, DeviceHealthActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 22, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setOnlyAlertOnce(true)
                .setSmallIcon(R.drawable.ic_perf)
                .setContentTitle(Loc.s(this, title))
                .setContentText(Loc.s(this, text))
                .setContentIntent(pi)
                .setOngoing(true).setGroup("pavo_services")
                .setCategory(Notification.CATEGORY_SERVICE);
        return b.build();
    }

    @Override
    public void onDestroy() {
        generation++;
        polling = false;
        pollInFlight = false;
        setWakeLock(false);
        main.removeCallbacksAndMessages(null);
        boolean manual = store != null && store.separated();
        boolean owned = store != null && store.guardSeparated();
        if (store != null && owned) store.setGuardSeparated(false);
        // Never block the main thread; the serialized controller releases the
        // hardware. A manual separation remains the user's request.
        if (!manual) {
            DeviceHealthController.requestSeparation(getApplicationContext(), false, null);
        }
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
