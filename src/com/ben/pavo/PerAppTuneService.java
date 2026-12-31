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

/**
 * Applies a full tuner configuration for each foreground app. Apps without an
 * override use the global tuner configuration.
 */
public final class PerAppTuneService extends Service {

    static final String ACTION_STOP = "com.ben.pavo.perapp.STOP";
    static final String ACTION_REFRESH = "com.ben.pavo.perapp.REFRESH";
    private static final String CHANNEL = "aurora_per_app";
    private static final int NOTIFICATION_ID = 0x50455241;
    private static final long POLL_MS = 1200L;
    private static final float THERMAL_LIMIT_C = 88f;

    private static volatile boolean running;
    private static volatile boolean tunerVisible;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private boolean tickInFlight;
    private volatile boolean destroyed;
    private boolean nodesPrepared;
    private boolean lastApplyOk;
    private boolean stockReleased;
    private String lastAppliedKey = "";
    private String lastNotificationText = "";
    private TuneStore store;
    private Prefs prefs;

    static boolean isRunning() {
        return running;
    }

    static void setTunerVisible(boolean visible) {
        tunerVisible = visible;
    }

    static void start(Context context) {
        if (context == null) return;
        if (!new Prefs(context).tunerServicesEnabled()) return;
        try {
            Intent intent = new Intent(context, PerAppTuneService.class);
            ServiceNotifications.start(context, intent);
        } catch (Throwable ignored) {
        }
    }

    static void stop(Context context) {
        if (context == null) return;
        Intent intent = new Intent(context, PerAppTuneService.class);
        intent.setAction(ACTION_STOP);
        try {
            context.startService(intent);
        } catch (Throwable ignored) {
            context.stopService(new Intent(context, PerAppTuneService.class));
        }
    }

    /** Stop the watcher without restoring or writing any configuration. */
    static void disable(Context context) {
        if (context == null) return;
        context.stopService(new Intent(context, PerAppTuneService.class));
    }

    static void refresh(Context context) {
        if (context == null) return;
        if (!new Prefs(context).tunerServicesEnabled()) return;
        Intent intent = new Intent(context, PerAppTuneService.class);
        intent.setAction(ACTION_REFRESH);
        try {
            // startService() is refused from the background on Android 12+, so
            // use the same path as start() and let the service post its row.
            ServiceNotifications.start(context, intent);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        destroyed = false;
        store = new TuneStore(this);
        prefs = new Prefs(this);
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopAndRestoreGlobal();
            return START_NOT_STICKY;
        }
        if (!prefs.tunerServicesEnabled() || prefs.autoPerfEnabled()) {
            if (ServiceNotifications.needsForeground(intent)) {
                startForeground(NOTIFICATION_ID, notification("Tuner services are off"));
                ServiceNotifications.hideLater(this, NOTIFICATION_ID);
            }
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!store.hasOverrides()) {
            if (ServiceNotifications.needsForeground(intent)) {
                startForeground(NOTIFICATION_ID, notification("Global tuner settings"));
                ServiceNotifications.hideLater(this, NOTIFICATION_ID);
            }
            stopAndRestoreGlobal();
            return START_NOT_STICKY;
        }
        if (ServiceNotifications.needsForeground(intent)) {
            startForeground(NOTIFICATION_ID, notification("Watching foreground apps"));
            ServiceNotifications.hideLater(this, NOTIFICATION_ID);
        }
        schedule(0L);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        destroyed = true;
        main.removeCallbacksAndMessages(null);
        io.shutdownNow();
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
            if (tickInFlight || !running) return;
            tickInFlight = true;
            io.execute(new Runnable() {
                @Override
                public void run() {
                    boolean stop;
                    try {
                        stop = processOnce();
                    } catch (Throwable t) {
                        stop = false;
                    }
                    final boolean shouldStop = stop;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            tickInFlight = false;
                            if (!running || destroyed) return;
                            if (shouldStop) stopSelf();
                            else schedule(POLL_MS);
                        }
                    });
                }
            });
        }
    };

    /** @return true when the service should stop. */
    private boolean processOnce() {
        if (destroyed) return true;
        if (!prefs.tunerServicesEnabled() || prefs.autoPerfEnabled()) return true;
        if (!store.hasOverrides()) {
            stopAndRestoreGlobal();
            return true;
        }
        if (ExternalTuner.ownsClocks(this)) {
            // Re-apply in full once the game hands the clocks back.
            lastAppliedKey = "";
            stockReleased = false;
            lastApplyOk = false;
            return false;
        }

        String pkg = foregroundPackage();
        TuneConfig override = pkg == null ? null : store.app(pkg);
        TuneConfig config;
        String label;
        String contextKey;
        if (override != null) {
            config = override;
            label = pkg;
            contextKey = "app:" + pkg;
        } else {
            config = globalConfig();
            label = "Global tuner settings";
            contextKey = "global";
        }
        if (config == null) return false;
        String key = contextKey + "|" + config.encode();
        boolean full = !key.equals(lastAppliedKey) || !lastApplyOk;
        lastApplyOk = applyConfig(config, full);
        if (lastApplyOk) lastAppliedKey = key;
        notifyState(label);
        return false;
    }

    private TuneConfig globalConfig() {
        TuneConfig g = store.global();
        if (g != null) return g;
        if (prefs.autoPerfEnabled()) return null;
        if (!PerfTuner.prepare()) return null;
        return store.globalOrInit(PerfTuner.readState(this), prefs);
    }

    private void stopAndRestoreGlobal() {
        io.execute(new Runnable() {
            @Override
            public void run() {
                if (!destroyed && prefs.tunerServicesEnabled()
                        && !prefs.autoPerfEnabled()
                        && !ExternalTuner.ownsClocks(PerAppTuneService.this)
                        && !store.hasOverrides()) {
                    TuneControl.reconcile(PerAppTuneService.this);
                }
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!destroyed) stopSelf();
                    }
                });
            }
        });
    }

    private String foregroundPackage() {
        String cached = ForegroundApp.read(this);
        ForegroundApp.request(this);
        return normalize(cached);
    }

    private String normalize(String pkg) {
        return FanProfile.normalizeForegroundPackage(this, pkg);
    }

    private boolean applyConfig(TuneConfig config, boolean full) {
        if (destroyed || config == null) return false;
        if (PerfProfiles.STOCK.equals(config.profile)) {
            if (!stockReleased) {
                stockReleased = true;
                if (!nodesPrepared && PerfTuner.prepare()) nodesPrepared = true;
                // Temporarily stop the hold while this app is foreground, but do
                // not destroy the saved global targets/hold preference.
                PerfTuneService.disable(this);
                for (int i = 0; i < 20 && PerfTuneService.isRunning(); i++) {
                    try {
                        Thread.sleep(25L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                if (!destroyed && !ExternalTuner.ownsClocks(this)) {
                    PerfTuner.releaseClocksToSystem(this);
                }
            }
            return true;
        }
        stockReleased = false;
        if (!nodesPrepared) {
            if (!PerfTuner.prepare()) return false;
            nodesPrepared = true;
        } else if (!PerfTuner.Root.ensure()) {
            return false;
        }
        if (destroyed) return false;
        float[] temps = PerfTuner.readTemperaturesRaw();
        float limit = prefs.perfHoldLimitC();
        if (limit <= 0f) limit = THERMAL_LIMIT_C;
        if (Math.max(temps[0], temps[1]) >= limit) return false;
        PerfTuner.State state = PerfTuner.readStateForHold(this);
        if (state == null || state.efficiency == null || state.performance == null
                || state.gpu == null
                || state.efficiency.freqs.length == 0
                || state.performance.freqs.length == 0
                || state.gpu.freqs.length == 0) {
            return false;
        }
        if (!config.normalizeForState(state)) return false;
        boolean holdRunning = prefs.perfHoldEnabled() && PerfTuneService.isRunning();
        boolean drifted = PerfTuner.capsDrifted(state.efficiency,
                config.p0Max, config.p0Min, config.p0Gov)
                || PerfTuner.capsDrifted(state.performance,
                config.p6Max, config.p6Min, config.p6Gov)
                || PerfTuner.gpuCapsDrifted(state.gpu, config.gpuMax, config.gpuMin);
        // Same profile and no vendor lift: do not rewrite every poll. When HOLD
        // is already running it owns the per-second cap adjustments.
        if (!full && (!drifted || holdRunning)) return true;
        if (destroyed) return false;
        boolean ok;
        synchronized (PerfTuner.CLOCK_LOCK) {
            ok = config.apply(this, state);
        }
        if (!ok || destroyed) return false;
        if (prefs.perfHoldEnabled()) {
            prefs.setTuneTargets(config.p0Max, config.p0Min, config.p0Gov,
                    config.p6Max, config.p6Min, config.p6Gov,
                    config.gpuMax, config.gpuMin);
            prefs.setHoldMode(PerfTuner.currentMode(this));
            if (!PerfTuneService.isRunning()) PerfTuneService.start(this);
        }
        return true;
    }

    private void notifyState(String text) {
        if (text.equals(lastNotificationText)) return;
        lastNotificationText = text;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        ServiceNotifications.update(this, NOTIFICATION_ID, notification(text));
    }

    private Notification notification(String text) {
        Intent open = new Intent(this, PerformanceTunerActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 31, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return b.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(Loc.s(this, "Per-app performance"))
                .setContentText(Loc.s(this, text))
                .setContentIntent(content)
                .setOngoing(true).setGroup("pavo_services")
                .setShowWhen(false).setGroup("pavo_services")
                .setPriority(Notification.PRIORITY_MIN)
                .build();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL,
                Loc.s(this, "Per-app performance"), NotificationManager.IMPORTANCE_MIN);
        channel.setDescription(Loc.s(this,
                "Applies each app's tuner configuration when it comes forward"));
        channel.setShowBadge(false);
        channel.setSound(null, null);
        nm.createNotificationChannel(channel);
    }
}
