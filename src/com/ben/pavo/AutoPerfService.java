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
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

/**
 * Global Auto performance mode. Leaves UI/non-game apps uncapped for instant
 * responsiveness, adapts CPU/GPU ceilings during games from utilization,
 * real display refresh rate, and a smooth thermal envelope, and drives the
 * fan through Pavo's shared {@link FanCurveController}. Yields to Winplay or
 * the system whenever they claim a part.
 */
public final class AutoPerfService extends Service {
    private static final String CHANNEL = "aurora_auto_performance";
    private static final int NOTIFICATION_ID = ServiceNotifications.AUTO;
    private static final long DRIFT_CHECK_MS = 2000L;

    private static volatile boolean running;

    private final AutoPerfTuner tuner = new AutoPerfTuner();
    private final AutoPerfTuner.Input input = new AutoPerfTuner.Input();
    private final AutoPerfDevice device = new AutoPerfDevice();
    private HandlerThread thread;
    private Handler handler;
    private boolean loopStarted;
    private boolean deviceReady;
    private boolean watchdogArmed;
    private boolean wasExternalClocks;
    private boolean wasExternalFan;
    private boolean forceFanWrite;
    private boolean fanNormalized;
    private boolean manualHeld;
    private long lastDriftCheckMs;

    static boolean isRunning() {
        return running;
    }

    static void start(Context context) {
        if (context == null) return;
        if (!new Prefs(context).autoPerfEnabled()) return;
        try {
            ServiceNotifications.start(context,
                    new Intent(context, AutoPerfService.class));
        } catch (Throwable ignored) {
        }
    }

    static void disable(Context context) {
        if (context == null) return;
        context.stopService(new Intent(context, AutoPerfService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        thread = new HandlerThread("PavoAutoPerf");
        thread.start();
        handler = new Handler(thread.getLooper());
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL,
                    Loc.s(this, "Performance"), NotificationManager.IMPORTANCE_MIN);
            ch.setDescription(Loc.s(this, "Auto") + " " + Loc.s(this, "Performance"));
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (ServiceNotifications.needsForeground(intent)) {
            startForeground(NOTIFICATION_ID, notification());
            ServiceNotifications.hideLaterIfHosted(this, NOTIFICATION_ID, 7000L);
        }
        Prefs prefs = new Prefs(this);
        if (!prefs.autoPerfEnabled()) {
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!loopStarted) {
            loopStarted = true;
            if (handler != null) {
                handler.removeCallbacks(tick);
                handler.post(tick);
            }
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        loopStarted = false;
        if (handler != null) handler.removeCallbacksAndMessages(null);
        if (thread != null) thread.quitSafely();
        if (watchdogArmed && !new Prefs(this).autoPerfEnabled()
                && !FanEngine.isRunning() && !FanCurveService.isActive()
                && !PerAppFanService.isRunning()) {
            FanWatchdog.disarm(this);
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            Prefs prefs = new Prefs(AutoPerfService.this);
            if (!prefs.autoPerfEnabled()) {
                stopForeground(true);
                stopSelf();
                return;
            }
            if (!deviceReady) deviceReady = device.init();
            if (!deviceReady) {
                schedule(1000L);
                return;
            }
            boolean extClocks = ExternalTuner.ownsClocks(AutoPerfService.this);
            boolean extFan = ExternalTuner.ownsFan(AutoPerfService.this);
            if (extClocks && !wasExternalClocks) tuner.reset();
            wasExternalClocks = extClocks;
            if (extFan != wasExternalFan) {
                if (extFan) {
                    if (watchdogArmed) {
                        FanWatchdog.disarm(AutoPerfService.this);
                        watchdogArmed = false;
                    }
                    forceFanWrite = true;
                }
                wasExternalFan = extFan;
            }
            if (!extFan) {
                if (!watchdogArmed) {
                    FanWatchdog.arm(AutoPerfService.this);
                    watchdogArmed = true;
                }
                FanWatchdog.beat(AutoPerfService.this);
            }

            AutoPerfTuner.Sample sample = device.sample(AutoPerfService.this);
            if (sample == null) {
                schedule(1000L);
                return;
            }
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            input.liveFps = device.liveFps;
            input.liveFpsDeci = device.liveFpsDeci;
            input.low1Fps = device.low1Fps;
            input.targetFps = 0; // use displayRefreshHz with auto lower-cap detection
            input.displayRefreshHz = device.displayRefreshHz;
            input.foregroundGame = device.foregroundGame;
            input.effLoad = device.effLoad;
            input.perfLoad = device.perfLoad;
            input.effMaxCoreLoad = device.effMax;
            input.perfMaxCoreLoad = device.perfMax;
            input.gpuBusy = device.gpuBusy;
            input.guardedTemp = device.guardedTemp;
            input.tempFailsafe = device.tempFailsafe;
            input.tempDegraded = device.tempDegraded;
            input.batteryTemp = device.batteryTemp;
            input.charging = device.charging;
            input.screenOn = pm == null || pm.isInteractive();
            if (Build.VERSION.SDK_INT >= 29 && pm != null) {
                input.thermalStatus = pm.getCurrentThermalStatus();
            } else {
                input.thermalStatus = -1;
            }
            input.effCeilingKhz = 0;
            input.perfCeilingKhz = 0;
            input.gpuCeilingHz = 0;
            input.tdpBudget = AutoPerfTuner.DEFAULT_TDP_BUDGET;
            input.initialTdpBudget = 0f;
            input.startEffKhz = 0;
            input.startPerfKhz = 0;
            input.startGpuHz = 0;
            input.frameGenActive = false;
            input.presentedFps = 0;
            input.fanBias = prefs.autoPerfFanBias();
            input.fanResponse = prefs.fanResponse();
            input.ecoMode = false;
            input.bypassSoftThrottle = false;
            input.bypassHardLimit = false;

            long now = SystemClock.uptimeMillis();
            AutoPerfTuner.Decision d = tuner.step(device.tables, sample, input, now);
            if (!running || !prefs.autoPerfEnabled()) return;
            if (!extClocks) applyClocks(device.lastState, d, now);
            if (!extFan) {
                if (!fanNormalized) {
                    fanNormalized = true;
                    PerfTuner.setFanMode(AutoPerfService.this, PerfTuner.FAN_SMART);
                }
                if (forceFanWrite) {
                    forceFanWrite = false;
                    writeFan(d.fanTargetDuty);
                } else if (d.fanDuty >= 0) {
                    writeFan(d.fanDuty);
                }
            }
            long delay = d.gameMode
                    ? (d.clockChanged || d.fanChanged ? 300L : 500L)
                    : (d.clockChanged || d.fanChanged ? 500L : 1000L);
            schedule(delay);
        }
    };

    private void schedule(long delayMs) {
        if (!running || handler == null) return;
        handler.removeCallbacks(tick);
        handler.postDelayed(tick, Math.max(100L, delayMs));
    }

    private void applyClocks(PerfTuner.State st, AutoPerfTuner.Decision d, long now) {
        if (st == null || d == null) return;
        boolean checkDrift = d.clockChanged || now - lastDriftCheckMs >= DRIFT_CHECK_MS;
        if (checkDrift) lastDriftCheckMs = now;

        if (st.efficiency != null && st.efficiency.freqs.length > 0 && d.effCapKhz > 0) {
            boolean need = st.efficiency.max != d.effCapKhz;
            if (!need && checkDrift && d.effCapKhz < st.efficiency.freqs[st.efficiency.freqs.length - 1]) {
                need = PerfTuner.capsDrifted(st.efficiency, d.effCapKhz,
                        st.efficiency.freqs[0], null);
            }
            if (need) PerfTuner.setCpu(st.efficiency, d.effCapKhz, 0, null);
        }
        if (st.performance != null && st.performance.freqs.length > 0 && d.perfCapKhz > 0) {
            boolean need = st.performance.max != d.perfCapKhz;
            if (!need && checkDrift && d.perfCapKhz < st.performance.freqs[st.performance.freqs.length - 1]) {
                need = PerfTuner.capsDrifted(st.performance, d.perfCapKhz,
                        st.performance.freqs[0], null);
            }
            if (need) PerfTuner.setCpu(st.performance, d.perfCapKhz, 0, null);
        }
        if (st.gpu != null && st.gpu.freqs.length > 0 && d.gpuCapHz > 0) {
            boolean need = st.gpu.max != d.gpuCapHz || st.gpu.min != d.gpuMinHz;
            if (!need && checkDrift) {
                need = PerfTuner.gpuCapsDrifted(st.gpu, d.gpuCapHz, d.gpuMinHz);
            }
            if (need) PerfTuner.setGpu(st.gpu, d.gpuCapHz, d.gpuMinHz);
        }
    }

    private void writeFan(int duty) {
        if (duty < 0) return;
        if (!VendorFan.setPercent(duty)) {
            if (manualHeld) {
                PerfTuner.setFanDuty(duty);
            } else {
                PerfTuner.setFanManual(duty);
                manualHeld = true;
            }
        }
    }

    private Notification notification() {
        PendingIntent open = PendingIntent.getActivity(this, 42,
                new Intent(this, PerformanceTunerActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return b.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Pavo · " + Loc.s(this, "Auto") + " " + Loc.s(this, "Performance"))
                .setContentText(Loc.s(this, "Performance") + " · " + Loc.s(this, "Fan"))
                .setContentIntent(open)
                .setOngoing(true).setGroup("pavo_services")
                .setCategory(Notification.CATEGORY_SERVICE)
                .setPriority(Notification.PRIORITY_MIN)
                .build();
    }
}
