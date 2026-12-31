package com.ben.pavo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Applies a fan-only profile for each foreground app, falling back to the global fan profile. */
public final class PerAppFanService extends Service {
    static final String ACTION_STOP = "com.ben.pavo.fanperapp.STOP";
    static final String ACTION_REFRESH = "com.ben.pavo.fanperapp.REFRESH";
    private static final String CHANNEL = "aurora_per_app_fan";
    private static final int NOTIFICATION_ID = ServiceNotifications.PER_FAN;
    private static final long POLL_MS = 900L;

    private static volatile boolean running;
    private static volatile boolean tunerVisible;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private volatile boolean destroyed;
    private boolean tickInFlight;
    private boolean nodesPrepared;
    private boolean lastApplyOk;
    private boolean lastWasManaged;
    private String lastKey = "";
    private final FanLoop loop = new FanLoop();
    private String lastNotificationText = "";
    private FanProfileStore store;
    private Prefs prefs;

    static boolean isRunning() {
        return running;
    }

    static void setTunerVisible(boolean visible) {
        tunerVisible = visible;
    }

    static void start(Context context) {
        if (context == null) return;
        if (!new Prefs(context).fanControlEnabled()) return;
        FanControl.cancelPendingRelease();
        try {
            Intent intent = new Intent(context, PerAppFanService.class);
            ServiceNotifications.start(context, intent);
        } catch (Throwable ignored) {
        }
    }

    static void stop(Context context) {
        if (context == null) return;
        Intent intent = new Intent(context, PerAppFanService.class);
        intent.setAction(ACTION_STOP);
        try {
            context.startService(intent);
        } catch (Throwable ignored) {
            context.stopService(new Intent(context, PerAppFanService.class));
        }
    }

    /** Stop the watcher without restoring or writing any profile. */
    static void disable(Context context) {
        if (context == null) return;
        context.stopService(new Intent(context, PerAppFanService.class));
    }

    static void refresh(Context context) {
        if (context == null) return;
        if (!new Prefs(context).fanControlEnabled()) return;
        FanControl.cancelPendingRelease();
        Intent intent = new Intent(context, PerAppFanService.class);
        intent.setAction(ACTION_REFRESH);
        try {
            ServiceNotifications.start(context, intent);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        destroyed = false;
        store = new FanProfileStore(this);
        prefs = new Prefs(this);
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean needsFg = ServiceNotifications.needsForeground(intent);
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            if (needsFg) {
                startForeground(NOTIFICATION_ID, notification("Fan control is off"));
                ServiceNotifications.hideLater(this, NOTIFICATION_ID);
            }
            stopAndRestoreGlobal();
            return START_NOT_STICKY;
        }
        if (!prefs.fanControlEnabled() || prefs.autoPerfEnabled()
                || !FanControl.hasFan(this)) {
            if (needsFg) {
                startForeground(NOTIFICATION_ID, notification("Fan control is off"));
                ServiceNotifications.hideLater(this, NOTIFICATION_ID);
            }
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!store.hasOverrides()) {
            if (needsFg) {
                startForeground(NOTIFICATION_ID, notification("Global fan profile"));
                ServiceNotifications.hideLater(this, NOTIFICATION_ID);
            }
            stopAndRestoreGlobal();
            return START_NOT_STICKY;
        }
        if (needsFg) {
            startForeground(NOTIFICATION_ID, notification("Watching foreground apps"));
            ServiceNotifications.hideLater(this, NOTIFICATION_ID);
        }
        // Keep the loop scheduled even while Fan Control is open; the watcher
        // keeps applying the foreground profile there too.
        schedule(0L);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        destroyed = true;
        FanControl.resetControlTemp();
        loop.stop(this);
        main.removeCallbacksAndMessages(null);
        io.shutdownNow();
        FanControl.scheduleReleaseFromLoop(getApplicationContext(), 0L);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void schedule(long delay) {
        main.removeCallbacks(tick);
        main.postDelayed(tick, delay);
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (tickInFlight || !running || destroyed) return;
            tickInFlight = true;
            try {
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        boolean stop;
                        try {
                            stop = processOnce();
                        } catch (Throwable ignored) {
                            stop = false;
                        }
                        final boolean shouldStop = stop;
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                tickInFlight = false;
                                if (!running || destroyed) return;
                                if (shouldStop) {
                                    stopAndRestoreGlobal();
                                } else {
                                    schedule(POLL_MS);
                                }
                            }
                        });
                    }
                });
            } catch (Throwable ignored) {
                tickInFlight = false;
            }
        }
    };

    /** @return true when the service should stop. */
    private boolean processOnce() {
        if (destroyed || !running) return true;
        if (!prefs.fanControlEnabled() || prefs.autoPerfEnabled()
                || !FanControl.hasFan(this)) return true;
        if (!store.hasOverrides()) return true;
        if (ExternalTuner.ownsFan(this)) {
            if (loop.isStarted()) {
                loop.stop(this);
                FanWatchdog.disarm(this);
            }
            lastKey = "";
            lastApplyOk = false;
            lastWasManaged = false;
            return false;
        }

        String pkg = foregroundPackage();
        FanProfile override = pkg == null ? null : store.app(pkg);
        boolean appOverride = override != null;
        FanProfile profile = appOverride ? override : FanProfile.fromPrefs(prefs);
        if (profile == null) return false;

        String key = (appOverride ? "app" : "global") + "|" + profile.encode();
        boolean ok = applyProfile(profile, key, appOverride);
        if (ok) notifyState(appOverride ? appLabel(pkg) : "Global fan profile");
        return false;
    }

    private boolean applyProfile(FanProfile profile, String key, boolean perApp) {
        if (profile == null) return false;
        if (!nodesPrepared) {
            if (!PerfTuner.prepare()) return false;
            nodesPrepared = true;
        } else if (!PerfTuner.Root.ensure()) {
            return false;
        }

        String activeCurve = FanCurve.managedCurve(prefs, profile, perApp);
        boolean high = profile.mode == PerfTuner.FAN_HIGH;
        boolean hold = profile.mode == FanProfile.MODE_HOLD;
        if (activeCurve != null) {
            if (!key.equals(lastKey)) {
                lastKey = key;
                loop.begin(this);
            }
            loop.step(this, prefs, activeCurve, high, hold);
            lastWasManaged = true;
            lastApplyOk = true;
            return true;
        }

        // Static/firmware profile (untouched STOCK, OFF, LOW, MANUAL).
        if (loop.isStarted() || lastWasManaged) {
            loop.stop(this);
            FanWatchdog.disarm(this);
            lastWasManaged = false;
        }
        if (!key.equals(lastKey) || !lastApplyOk) {
            if (profile.mode == PerfTuner.FAN_SMART) {
                PerfTuner.releaseFanToFirmware(this);
                prefs.setFanPavoTouched(false);
            } else if (profile.mode == PerfTuner.FAN_OFF) {
                PerfTuner.setFanOff(this);
                prefs.setFanPavoTouched(true);
            } else if (profile.mode == PerfTuner.FAN_LOW) {
                PerfTuner.setFanMode(this, PerfTuner.FAN_LOW);
                prefs.setFanPavoTouched(true);
            } else if (profile.mode == PerfTuner.FAN_MANUAL) {
                if (!VendorFan.setPercent(profile.manualPct)) {
                    PerfTuner.setFanManual(profile.manualPct);
                }
                prefs.setFanPavoTouched(true);
            } else {
                PerfTuner.setFanMode(this, profile.mode);
                prefs.setFanPavoTouched(true);
            }
            lastKey = key;
            lastApplyOk = true;
        }
        return true;
    }

    private void stopAndRestoreGlobal() {
        running = false;
        loop.stop(this);
        io.execute(new Runnable() {
            @Override
            public void run() {
                if (destroyed) return;
                if (prefs.fanControlEnabled() && !prefs.autoPerfEnabled()
                        && !ExternalTuner.ownsFan(PerAppFanService.this)
                        && !store.hasOverrides()) {
                    FanControl.reconcile(PerAppFanService.this);
                }
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            stopForeground(true);
                        } catch (Throwable ignored) {
                        }
                        if (!destroyed) stopSelf();
                    }
                });
            }
        });
    }

    private String foregroundPackage() {
        ForegroundApp.request(this);
        String cached = ForegroundApp.read(this);
        return FanProfile.normalizeForegroundPackage(this, cached);
    }

    private String appLabel(String pkg) {
        if (pkg == null) return "Global fan profile";
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            return String.valueOf(pm.getApplicationLabel(
                    pm.getApplicationInfo(pkg, 0)));
        } catch (Throwable ignored) {
            return pkg;
        }
    }

    private void notifyState(String text) {
        if (text.equals(lastNotificationText)) return;
        lastNotificationText = text;
        ServiceNotifications.update(this, NOTIFICATION_ID, notification(text));
    }

    private Notification notification(String text) {
        Intent open = new Intent(this, FanActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 32, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return b.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(Loc.s(this, "Per-app fan profile"))
                .setContentText(Loc.s(this, text))
                .setContentIntent(content)
                .setOngoing(true)
                .setShowWhen(false)
                .setPriority(Notification.PRIORITY_MIN)
                .build();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL,
                Loc.s(this, "Per-app fan"), NotificationManager.IMPORTANCE_MIN);
        channel.setDescription(Loc.s(this,
                "Applies each app's fan profile when it comes forward"));
        channel.setShowBadge(false);
        channel.setSound(null, null);
        nm.createNotificationChannel(channel);
    }
}
