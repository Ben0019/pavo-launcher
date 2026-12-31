package com.ben.pavo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;

/** Applies the user's fan curve while the Fan Control app is closed. */
public final class FanCurveService extends Service {
    static final String ACTION_START = "com.ben.pavo.FAN_CURVE_START";
    static final String ACTION_UPDATE = "com.ben.pavo.FAN_CURVE_UPDATE";
    static final String ACTION_STOP = "com.ben.pavo.FAN_CURVE_STOP";
    static final String ACTION_DISABLE = "com.ben.pavo.FAN_CURVE_DISABLE";
    private static final String CHANNEL = "aurora_fan_curve";
    private static final int NOTIFICATION_ID = ServiceNotifications.FAN;

    private static volatile boolean active;

    static boolean isActive() { return active; }

    private HandlerThread thread;
    private Handler handler;
    private volatile boolean running;
    private volatile boolean loopStarted;
    private final FanLoop loop = new FanLoop();

    static void start(Context c) {
        if (c == null) return;
        FanControl.cancelPendingRelease();
        Intent i = new Intent(c, FanCurveService.class).setAction(ACTION_START);
        try {
            ServiceNotifications.start(c, i);
        } catch (Throwable ignored) {
        }
    }

    static void update(Context c) {
        if (c == null) return;
        FanControl.cancelPendingRelease();
        Intent i = new Intent(c, FanCurveService.class).setAction(ACTION_UPDATE);
        try {
            c.startService(i);
        } catch (Throwable t) {
            try {
                ServiceNotifications.start(c, i);
            } catch (Throwable ignored) {
            }
        }
    }

    static void stop(Context c) {
        if (c == null) return;
        Intent i = new Intent(c, FanCurveService.class).setAction(ACTION_STOP);
        try {
            c.startService(i);
        } catch (Throwable t) {
            try {
                c.stopService(new Intent(c, FanCurveService.class));
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        active = true;
        running = false;
        loopStarted = false;
        thread = new HandlerThread("PavoFanCurve");
        thread.start();
        handler = new Handler(thread.getLooper());
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, Loc.s(this, "Fan curve"),
                    NotificationManager.IMPORTANCE_MIN);
            ch.setDescription(Loc.s(this, "Temperature-based fan control is active"));
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private void stopLoopState() {
        running = false;
        loopStarted = false;
        FanControl.resetControlTemp();
        loop.stop(this);
        if (handler != null) handler.removeCallbacks(tick);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        Prefs prefs = new Prefs(this);
        boolean needsFg = ServiceNotifications.needsForeground(intent);
        if (needsFg) {
            // Satisfy startForegroundService() before any early stop below.
            startForeground(NOTIFICATION_ID, notification());
            ServiceNotifications.hideLaterIfHosted(this, NOTIFICATION_ID, 7000L);
        }
        if (ACTION_STOP.equals(action)) {
            stopLoopState();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_DISABLE.equals(action)) {
            // A real off switch: Smart is itself a managed mode that this
            // service drives, so selecting it would just restart the loop on the
            // next launch. Turn Pavo fan control off and hand the fan back.
            stopLoopState();
            prefs.setFanControlEnabled(false);
            FanControl.release(this);
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!prefs.fanControlEnabled() || prefs.autoPerfEnabled()
                || !FanControl.hasFan(this)) {
            stopLoopState();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        int appMode = prefs.fanAppMode();
        if (!FanProfile.isLoopMode(prefs, appMode)) {
            // STOCK (FAN_SMART) hands the fan to the system; retired CURVE
            // migrates to STOCK and never starts this service.
            stopLoopState();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (loopStarted && running) {
            // A repeated start/update while the service is already driving the
            // fan must not reset the controller or its warm-up.
            return START_STICKY;
        }
        running = true;
        loopStarted = true;
        loop.begin(this);
        if (handler != null) {
            handler.removeCallbacks(tick);
            handler.post(tick);
        }
        // Sticky: if the system reclaims the process the loop must come back,
        // otherwise the blower stays at whatever duty was written last.
        return START_STICKY;
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            Prefs prefs = new Prefs(FanCurveService.this);
            if (prefs.autoPerfEnabled() || !prefs.fanControlEnabled()
                    || !FanControl.hasFan(FanCurveService.this)) {
                stopLoopState();
                try { stopForeground(true); } catch (Throwable ignored) {}
                stopSelf();
                return;
            }
            int appMode = prefs.fanAppMode();
            if (!FanProfile.isLoopMode(prefs, appMode)) {
                stopLoopState();
                try { stopForeground(true); } catch (Throwable ignored) {}
                stopSelf();
                return;
            }
            boolean high = appMode == PerfTuner.FAN_HIGH;
            boolean hold = appMode == FanActivity.MODE_HOLD;
            String curve = FanCurve.managedCurve(prefs, appMode);
            if (curve == null) {
                stopLoopState();
                try { stopForeground(true); } catch (Throwable ignored) {}
                stopSelf();
                return;
            }
            long next = loop.step(FanCurveService.this, prefs, curve, high, hold);
            if (!running || next < 0L) return;
            Handler h = handler;
            if (h != null) h.postDelayed(this, next);
        }
    };

    private Notification notification() {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, FanActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent disable = PendingIntent.getService(this, 1,
                new Intent(this, FanCurveService.class).setAction(ACTION_DISABLE),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_perf)
                .setContentTitle(Loc.s(this, "Pavo fan curve"))
                .setContentText(Loc.s(this, "Temperature-based fan control is active"))
                .setContentIntent(open)
                .setOngoing(true).setGroup("pavo_services")
                .setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_perf),
                        Loc.s(this, "FAN OFF"), disable).build())
                .build();
    }

    @Override
    public void onDestroy() {
        active = false;
        stopLoopState();
        if (thread != null) thread.quitSafely();
        // Release after a short grace period so a host handoff or explicit
        // static mode (OFF/LOW/MANUAL) wins; force-pending hand-backs are kept.
        FanControl.scheduleReleaseFromLoop(getApplicationContext(), 500L);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
