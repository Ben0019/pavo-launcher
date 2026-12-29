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
import android.os.SystemClock;

/** Applies the user's fan curve while the Fan Control app is closed. */
public final class FanCurveService extends Service {
    static final String ACTION_START = "com.ben.pavo.FAN_CURVE_START";
    static final String ACTION_UPDATE = "com.ben.pavo.FAN_CURVE_UPDATE";
    static final String ACTION_STOP = "com.ben.pavo.FAN_CURVE_STOP";
    static final String ACTION_DISABLE = "com.ben.pavo.FAN_CURVE_DISABLE";
    private static final String CHANNEL = "aurora_fan_curve";
    private static final int NOTIFICATION_ID = 202;

    private static volatile boolean active;

    static boolean isActive() { return active; }

    private HandlerThread thread;
    private Handler handler;
    private volatile boolean running;
    private boolean loopStarted;
    private int lastDuty = -1;
    private String lastCurve = "";
    private final FanCurveController controller = new FanCurveController();
    private final FanTempGuard tempGuard = new FanTempGuard();
    private boolean manualHeld;
    private boolean modeNormalized;
    private boolean yieldedToExternal;
    private long startedAt;

    static void start(Context c) {
        if (c == null) return;
        Intent i = new Intent(c, FanCurveService.class).setAction(ACTION_START);
        try {
            ServiceNotifications.start(c, i);
        } catch (Throwable ignored) {
        }
    }

    static void update(Context c) {
        if (c == null) return;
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
        running = true;
        thread = new HandlerThread("PavoFanCurve");
        thread.start();
        handler = new Handler(thread.getLooper());
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, Loc.s(this, "Fan curve"),
                    NotificationManager.IMPORTANCE_MIN);
            ch.setDescription("Temperature-based fan curve");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        Prefs prefs = new Prefs(this);
        // Satisfy startForegroundService() before any early stop below.
        startForeground(NOTIFICATION_ID, notification(prefs));
        ServiceNotifications.hideLaterIfHosted(this, NOTIFICATION_ID, 7000L);
        if (ACTION_STOP.equals(action)) {
            loopStarted = false;
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_DISABLE.equals(action)) {
            // A real off switch: Smart is itself a managed mode that this
            // service drives, so selecting it would just restart the loop on the
            // next launch. Turn Pavo fan control off and hand the fan back.
            loopStarted = false;
            prefs.setFanControlEnabled(false);
            FanControl.release(this);
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!prefs.fanControlEnabled() || prefs.autoPerfEnabled()) {
            loopStarted = false;
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        int appMode = prefs.fanAppMode();
        if (!FanProfile.isLoopMode(appMode)) {
            // STOCK (FAN_SMART) hands the fan to the system; retired CURVE
            // migrates to STOCK and never starts this service.
            loopStarted = false;
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (loopStarted && running) {
            // A repeated start/update while the service is already driving the
            // fan must not reset the controller or its warm-up.
            return START_STICKY;
        }
        loopStarted = true;
        startedAt = SystemClock.uptimeMillis();
        FanWatchdog.arm(this);
        lastDuty = -1;
        manualHeld = false;
        modeNormalized = false;
        yieldedToExternal = false;
        lastCurve = "";
        controller.reset();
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
            if (prefs.autoPerfEnabled()) {
                running = false;
                loopStarted = false;
                stopForeground(true);
                stopSelf();
                return;
            }
            if (!prefs.fanControlEnabled()) {
                running = false;
                loopStarted = false;
                if (!FanEngine.isRunning() && !PerAppFanService.isRunning()) {
                    FanWatchdog.disarm(FanCurveService.this);
                }
                try { stopForeground(true); } catch (Throwable ignored) {}
                stopSelf();
                return;
            }
            FanWatchdog.beat(FanCurveService.this);
            if (ExternalTuner.ownsFan(FanCurveService.this)) {
                // A game in the Winlator fork drives the fan: writing our curve too makes the
                // two loops take turns, which is the audible up/down. Take it back afresh after.
                yieldedToExternal = true;
                lastCurve = "";
                manualHeld = false;
                modeNormalized = false;
                Handler h = handler;
                if (h != null) h.postDelayed(this, 1000L);
                return;
            }
            boolean resumedFromExternal = yieldedToExternal;
            if (resumedFromExternal) {
                yieldedToExternal = false;
                lastCurve = "";
                manualHeld = false;
                modeNormalized = false;
                controller.reset();
            }
            int appMode = prefs.fanAppMode();
            if (!FanProfile.isLoopMode(appMode)) {
                stopForeground(true);
                stopSelf();
                return;
            }
            boolean high = appMode == PerfTuner.FAN_HIGH;
            boolean hold = appMode == FanActivity.MODE_HOLD;
            String preset = FanCurve.presetCurve(prefs, appMode);
            if (!modeNormalized) {
                modeNormalized = true;
                // Leave the firmware on a sane preset. Our duty writes below
                // override its curve and cancel its loop; if this service is
                // ever reclaimed, the vendor curve keeps the blower running
                // instead of leaving it at whatever the last mode was.
                PerfTuner.setFanMode(FanCurveService.this, PerfTuner.FAN_SMART);
            }
            float[] temps = PerfTuner.readTemperaturesRaw();
            float hal = FanCurve.sourceTemp(temps[0], temps[1], prefs.fanTempSource());
            float temp = Math.max(hal, 0f);
            boolean warmup = SystemClock.uptimeMillis() - startedAt < 3000L;
            temp = tempGuard.resolve(temp);
            // High is always full speed, driven by the same controller so it
            // holds a flat duty instead of being re-written every tick.
            String curve = high ? FanCurve.flat(100)
                    : hold ? FanCurve.holdServiceCurve(prefs, prefs.fanHoldTargetC(), prefs.fanHoldDuty())
                    : preset;
            if (!curve.equals(lastCurve)) {
                lastCurve = curve;
                controller.reset();
                // Keep the fan where it is and ease from there, unless we are
                // taking back from an external tuner (its duty may be 100%).
                if (!resumedFromExternal) {
                    controller.seed(PerfTuner.fanPercent(FanCurveService.this));
                }
            }
            // High is a hard maximum: do not ease into it or let the curve
            // controller round it down.
            controller.setResponse(prefs.fanResponse());
            int duty = high ? 100
                    : controller.next(curve, temp, SystemClock.uptimeMillis(), false, hold);
            if (warmup) duty = -1;  // start silently, keep the current speed
            if (duty >= 0) {
                lastDuty = duty;
                // The vendor provider cancels its own four second curve and
                // writes the duty node directly, so the requested duty holds
                // without the 4<->6 mode fight that made the fan step audibly.
                if (!VendorFan.setPercent(duty)) {
                    // Fallback for builds without the provider: take manual
                    // control once, then move only the duty.
                    if (manualHeld) {
                        PerfTuner.setFanDuty(duty);
                    } else {
                        PerfTuner.setFanManual(duty);
                        manualHeld = true;
                    }
                }
            } else if (!warmup
                    && PerfTuner.fanManualDrifted(FanCurveService.this,
                            controller.applied())) {
                // A preset or the game panel moved the fan away from the
                // curve; re-assert it instead of waiting for the temperature.
                if (!VendorFan.setPercent(controller.applied())) {
                    PerfTuner.setFanManual(controller.applied());
                }
            }
            handler.postDelayed(this, high ? 750L : hold ? 1000L : 500L);
        }
    };

    private Notification notification(Prefs prefs) {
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
        running = false;
        loopStarted = false;
        // Hand the blower back to the firmware curve on the way out, unless the
        // accessibility engine took over the loop or the user picked a mode
        // (OFF/LOW/MANUAL) that is applied separately.
        final Context app = getApplicationContext();
        // The watchdog stays armed when another Pavo loop took over.
        if (!FanEngine.isRunning() && !PerAppFanService.isRunning()
                && !new Prefs(app).autoPerfEnabled()) {
            FanWatchdog.disarm(app);
        }
        Prefs prefs = new Prefs(app);
        int selected = prefs.fanAppMode();
        boolean managed = FanProfile.isLoopMode(selected);
        if (managed && prefs.fanControlEnabled() && !FanEngine.isRunning()
                && !PerAppFanService.isRunning()) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(500L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    // A new host may have taken over; don't clobber its duty.
                    if (FanEngine.isRunning() || FanCurveService.isActive()
                            || PerAppFanService.isRunning()
                            || new Prefs(app).autoPerfEnabled()
                            || ExternalTuner.ownsFan(app)) return;
                    PerfTuner.releaseFanToFirmware(app);
                }
            }, "PavoFanRelease").start();
        }
        if (handler != null) handler.removeCallbacksAndMessages(null);
        if (thread != null) thread.quitSafely();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
