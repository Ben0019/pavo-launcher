package com.ben.pavo;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.StatusBarNotification;
import android.util.SparseArray;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Keeps the six background loops quiet while {@link PavoA11yService} is bound.
 *
 * <p>An accessibility service is bound by the system, so the process stays
 * alive and the loops do not need the foreground-service contract. When the
 * accessibility service is not connected the services fall back to their
 * normal foreground notifications.</p>
 */
final class ServiceNotifications {
    static final int FAN = 202;
    static final int RGB = 101;
    static final int OVERLAY = 4211;
    static final int TUNE = 0x4174756E;
    static final int GUARD = 0x42415448;
    static final int INPUT = 0x415552;
    static final int PER_TUNE = 0x50455241;
    static final int PER_FAN = 0x46414E50;
    static final int AUTO = 0x4155544F;

    private static final int[] PERSISTENT = {
            FAN, RGB, OVERLAY, TUNE, GUARD, INPUT, PER_TUNE, PER_FAN, AUTO
    };

    private static final int[] HOSTED_IDS = {
            RGB, OVERLAY, TUNE, GUARD, INPUT, PER_TUNE, PER_FAN, FAN, AUTO
    };
    private static final Class<?>[] HOSTED_SERVICES = {
            RgbService.class, PerfOverlayService.class, PerfTuneService.class,
            BatteryGuardService.class, PavoInputService.class,
            PerAppTuneService.class, PerAppFanService.class, FanCurveService.class,
            AutoPerfService.class
    };

    /** Rows that have been dropped; further updates must not re-post them. */
    private static final Set<Integer> HIDDEN =
            Collections.synchronizedSet(new HashSet<Integer>());
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final SparseArray<Runnable> PENDING = new SparseArray<>();

    private ServiceNotifications() {}

    /** Set on intents sent with startForegroundService(): the service must call startForeground(). */
    private static final String EXTRA_FOREGROUND = "com.ben.pavo.EXTRA_FOREGROUND_START";

    /** Start without a foreground-service contract when a11y keeps us alive. */
    static void start(Context context, android.content.Intent intent) {
        if (context == null || intent == null) return;
        try {
            if (PavoA11yService.isConnected()) {
                context.startService(intent);
            } else if (android.os.Build.VERSION.SDK_INT >= 26) {
                intent.putExtra(EXTRA_FOREGROUND, true);
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Throwable ignored) {
            // Background FGS restrictions can reject a service start; fall
            // back to a plain startService and never crash the caller.
            try {
                context.startService(intent);
            } catch (Throwable ignoredToo) {
            }
        }
    }

    /**
     * Whether onStartCommand() has to call startForeground().
     *
     * <p>The caller chose startForegroundService() or startService() when the
     * accessibility service was (or was not) connected. By the time the service
     * runs that can have changed, so asking hosted() again is a race: if the
     * binding came up in between, startForeground() was skipped for a service
     * started with startForegroundService() and Android killed the app with
     * ForegroundServiceDidNotStartInTimeException. The intent remembers the
     * choice; a missing intent (sticky restart) falls back to hosted().</p>
     */
    static boolean needsForeground(android.content.Intent intent) {
        if (intent != null && intent.getBooleanExtra(EXTRA_FOREGROUND, false)) return true;
        return !hosted();
    }

    /**
     * Remove a foreground row after the startForeground() contract window has
     * passed. Used when a service was started before the accessibility binding
     * came up; doing it immediately makes the system think startForeground()
     * was never called and kills the app with an ANR.
     */
    static void hideLater(final Service service, final int id) {
        if (service == null) return;
        HIDDEN.remove(id);
        // Without the accessibility host the foreground row is the only thing
        // keeping the process alive while the screen is off or a game runs.
        if (!PavoA11yService.isConnected()) return;
        schedule(id, 7000L, new Runnable() {
            @Override
            public void run() {
                if (!PavoA11yService.isConnected()) return;
                try {
                    service.stopForeground(Service.STOP_FOREGROUND_REMOVE);
                } catch (Throwable ignored) {
                }
                HIDDEN.add(id);
            }
        });
    }

    private static void schedule(int id, long delayMs, Runnable action) {
        Runnable old = PENDING.get(id);
        if (old != null) MAIN.removeCallbacks(old);
        PENDING.put(id, action);
        MAIN.postDelayed(action, delayMs);
    }

    private static void cancelPendingHides() {
        for (int i = 0; i < PENDING.size(); i++) {
            Runnable action = PENDING.valueAt(i);
            if (action != null) MAIN.removeCallbacks(action);
        }
        PENDING.clear();
    }

    /**
     * Drop this row only when another Pavo service is still foreground.
     * Used by the charge guard and fan loop so one keeper row always remains
     * to keep the process unfrozen with the display off.
     */
    static void hideLaterIfHosted(final Service service, final int id,
                                  final long delayMs) {
        if (service == null) return;
        HIDDEN.remove(id);
        final boolean hosted = PavoA11yService.isConnected();
        schedule(id, hosted ? 300L : delayMs, new Runnable() {
            @Override
            public void run() {
                // With accessibility hosting the process, no keeper row is
                // needed. Otherwise only drop this row when another Pavo
                // foreground service keeps the process alive.
                if (!PavoA11yService.isConnected() && !otherForeground(service)) {
                    return;
                }
                try {
                    service.stopForeground(Service.STOP_FOREGROUND_REMOVE);
                } catch (Throwable ignored) {
                }
                HIDDEN.add(id);
            }
        });
    }

    static boolean isHidden(int id) {
        return HIDDEN.contains(id);
    }

    /** True when this service must not call startForeground(). */
    static boolean hosted() {
        return PavoA11yService.isConnected();
    }

    /**
     * True when another Pavo service still holds a foreground row, or the
     * accessibility host is connected. A guard service can then drop its own
     * row without losing the process that keeps its wake lock and polling
     * loop alive.
     */
    static boolean otherForeground(Service service) {
        if (service == null) return false;
        if (PavoA11yService.isConnected()) return true;
        try {
            ActivityManager am = (ActivityManager)
                    service.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            List<ActivityManager.RunningServiceInfo> running =
                    am.getRunningServices(Integer.MAX_VALUE);
            if (running == null) return false;
            String self = service.getClass().getName();
            for (ActivityManager.RunningServiceInfo info : running) {
                if (info == null || info.service == null) continue;
                if (info.uid != android.os.Process.myUid()) continue;
                if (!info.foreground) continue;
                if (self.equals(info.service.getClassName())) continue;
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** Post or update a persistent notification, unless notifications are off. */
    static void update(Context context, int id, Notification notification) {
        if (context == null || notification == null
                || PavoA11yService.isConnected() || HIDDEN.contains(id)) return;
        NotificationManager nm = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(id, notification);
    }

    /** Remove rows that were posted before the accessibility service connected. */
    static void cancelPersistent(Context context) {
        if (context == null) return;
        NotificationManager nm = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        for (int id : PERSISTENT) nm.cancel(id);
    }

    /**
     * Accessibility disconnected: rows are no longer suppressed and active
     * hosted services are re-started with the foreground contract so they keep
     * their notification and process protection.
     */
    static void onAccessibilityDisconnected(Context context) {
        cancelPendingHides();
        HIDDEN.clear();
        if (context == null) return;
        final Context app = context.getApplicationContext();
        if (app == null) return;
        final Prefs prefs = new Prefs(app);
        final TuneStore tuneStore = new TuneStore(app);
        // RGB lighting keeps its saved modes.
        try {
            if (RgbService.isRunning()) {
                Intent rgb = new Intent(app, RgbService.class);
                rgb.setAction(RgbService.ACTION_APPLY);
                rgb.putExtra(RgbService.EXTRA_LEFT_MODE, prefs.rgbLeftMode());
                rgb.putExtra(RgbService.EXTRA_LEFT_COLOR, prefs.rgbLeftColor());
                rgb.putExtra(RgbService.EXTRA_RIGHT_MODE, prefs.rgbRightMode());
                rgb.putExtra(RgbService.EXTRA_RIGHT_COLOR, prefs.rgbRightColor());
                rgb.putExtra(RgbService.EXTRA_BRIGHTNESS, prefs.rgbBrightness());
                rgb.putExtra(RgbService.EXTRA_SPEED, prefs.rgbSpeed());
                rgb.putExtra(RgbService.EXTRA_LINKED, prefs.rgbLinked());
                start(app, rgb);
            }
        } catch (Throwable ignored) {
        }
        try {
            if (PerfOverlayService.isRunning() || prefs.perfOverlay()) {
                PerfOverlayService.start(app);
            }
        } catch (Throwable ignored) {
        }
        try {
            if (prefs.autoPerfEnabled()) {
                AutoPerfService.start(app);
            }
        } catch (Throwable ignored) {
        }
        try {
            if (!prefs.autoPerfEnabled() && prefs.tunerServicesEnabled()) {
                if (tuneStore.hasOverrides()) {
                    PerAppTuneService.start(app);
                } else {
                    TuneConfig global = tuneStore.global();
                    boolean held = global != null && global.isUsable()
                            && !PerfProfiles.STOCK.equals(global.profile)
                            && prefs.perfHoldEnabled();
                    if (PerfTuneService.isRunning() || held) {
                        PerfTuneService.start(app);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            if (!prefs.autoPerfEnabled() && prefs.fanControlEnabled()) {
                if (PerAppFanService.isRunning()) PerAppFanService.start(app);
                if (FanCurveService.isActive()) FanCurveService.start(app);
            }
        } catch (Throwable ignored) {
        }
        try {
            DeviceHealthStore health = new DeviceHealthStore(app);
            if (BatteryGuardService.targetLevel(health) >= 0) {
                BatteryGuardService.start(app);
            }
        } catch (Throwable ignored) {
        }
        try {
            if (PavoInputService.shouldRun(app)) PavoInputService.ensureStarted(app);
        } catch (Throwable ignored) {
        }
    }
}
