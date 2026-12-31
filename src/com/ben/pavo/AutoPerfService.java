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
 * fan through AutoPerfTuner's damper. Yields to Winplay or the system whenever
 * they claim a part.
 */
public final class AutoPerfService extends Service {
    private static final String CHANNEL = "aurora_auto_performance";
    private static final int NOTIFICATION_ID = ServiceNotifications.AUTO;
    private static final long DRIFT_CHECK_MS = 2000L;

    private static volatile boolean running;
    private static volatile boolean cleanupPending;

    private final AutoPerfTuner tuner = new AutoPerfTuner();
    private final AutoPerfTuner.Input input = new AutoPerfTuner.Input();
    private final AutoPerfDevice device = new AutoPerfDevice();
    private HandlerThread thread;
    private Handler handler;
    private final FanWakeLock wakeLock = new FanWakeLock();
    private boolean loopStarted;
    private boolean deviceReady;
    private boolean wasExternalClocks;
    private boolean wasExternalFan;
    private boolean forceFanWrite;
    private volatile boolean lastPacingOn;
    private volatile boolean lastBusBoostOn;
    private long lastPacingCheckMs;
    private long lastDriftCheckMs;
    private long lastFanDriftMs;
    private int lastFanDuty = -1;
    private boolean fanTouched;
    private volatile boolean wakeHeld;
    private int deviceFailures;
    private int lastTargetEff = -1;
    private int lastTargetPerf = -1;
    private int lastTargetGpu = -1;
    private int lastTargetGpuMin = -1;
    private long lastCapWriteAt;
    private volatile boolean fanNormalized;
    private volatile boolean manualHeld;
    private volatile boolean watchdogArmed;

    static boolean isRunning() {
        return running || cleanupPending;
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
        cleanupPending = false;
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
            if (!wakeHeld) {
                wakeLock.acquire(this, "auto");
                wakeHeld = true;
            }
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
        cleanupPending = true;
        final Context app = getApplicationContext();
        if (handler != null) handler.removeCallbacksAndMessages(null);
        if (thread != null) thread.quitSafely();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Prefs prefs = new Prefs(app);
                    boolean reenabled = prefs.autoPerfEnabled();
                    if (!reenabled && (prefs.fanPavoTouched() || fanNormalized || fanTouched)) {
                        FanControl.releaseFanForAuto(app);
                    }
                    if (!reenabled && watchdogArmed) {
                        FanWatchdog.disarm(app);
                    }
                    if (lastPacingOn || lastBusBoostOn) {
                        applyPacing(false, false, 0L, app);
                    }
                } catch (Throwable ignored) {
                } finally {
                    wakeLock.release();
                    wakeHeld = false;
                    cleanupPending = false;
                }
            }
        }, "PavoAutoCleanup").start();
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
            long nextDelay = 500L;
            boolean stopLoop = false;
            try {
                Prefs prefs = new Prefs(AutoPerfService.this);
                if (!prefs.autoPerfEnabled()) {
                    stopForeground(true);
                    stopSelf();
                    stopLoop = true;
                    return;
                }
                if (!deviceReady) {
                    deviceReady = device.init();
                    if (!deviceReady) {
                        deviceFailures++;
                        if (deviceFailures >= 30) {
                            stopSelf();
                            stopLoop = true;
                            return;
                        }
                        nextDelay = Math.min(10_000L, 1000L * deviceFailures);
                        return;
                    }
                    deviceFailures = 0;
                }
                boolean extClocks = ExternalTuner.ownsClocks(AutoPerfService.this);
                // Auto Mode owns the fan while enabled and the master fan switch is
                // on; yield to an external owner like Winplay or the kernel daemon.
                boolean extFan = ExternalTuner.ownsFan(AutoPerfService.this);
                boolean fanAllowed = prefs.fanControlEnabled()
                        && FanControl.hasFan(AutoPerfService.this) && !extFan;
                if (extClocks && !wasExternalClocks) tuner.reset();
                if (extClocks && (lastPacingOn || lastBusBoostOn)) {
                    applyPacing(false, false, SystemClock.uptimeMillis(), AutoPerfService.this);
                }
                wasExternalClocks = extClocks;
                if (extFan != wasExternalFan) {
                    if (extFan) {
                        if (watchdogArmed) {
                            FanWatchdog.disarm(AutoPerfService.this);
                            watchdogArmed = false;
                        }
                        fanNormalized = false;
                        manualHeld = false;
                        forceFanWrite = true;
                        lastFanDuty = -1;
                    }
                    wasExternalFan = extFan;
                }
                if (!fanAllowed) {
                    if (fanNormalized || manualHeld || fanTouched) {
                        if (!extFan) {
                            FanControl.releaseFanForAuto(AutoPerfService.this);
                        } else if (watchdogArmed) {
                            FanWatchdog.disarm(AutoPerfService.this);
                            watchdogArmed = false;
                        }
                        fanNormalized = false;
                        manualHeld = false;
                        fanTouched = false;
                        lastFanDuty = -1;
                        forceFanWrite = true;
                        if (!extFan && watchdogArmed) {
                            FanWatchdog.disarm(AutoPerfService.this);
                            watchdogArmed = false;
                        }
                    } else if (watchdogArmed && !extFan) {
                        FanWatchdog.disarm(AutoPerfService.this);
                        watchdogArmed = false;
                    }
                } else {
                    if (!watchdogArmed) {
                        FanWatchdog.arm(AutoPerfService.this);
                        watchdogArmed = true;
                    }
                    FanWatchdog.beat(AutoPerfService.this);
                }

                AutoPerfTuner.Sample sample = device.sample(AutoPerfService.this);
                if (sample == null) {
                    nextDelay = 1000L;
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
                // Keep the CPU awake only while the screen is on; screen-off
                // pocket sleep applies its caps and then lets the device sleep.
                if (input.screenOn) {
                    if (!wakeHeld) {
                        wakeLock.acquire(AutoPerfService.this, "auto");
                        wakeHeld = true;
                    }
                } else if (wakeHeld) {
                    wakeLock.release();
                    wakeHeld = false;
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
                if (!extClocks) {
                    synchronized (PerfTuner.CLOCK_LOCK) {
                        applyClocks(device.lastState, d, now);
                    }
                    applyPacing(d.pacingOn, d.busBoostOn, now, AutoPerfService.this);
                }
                if (!fanAllowed) {
                    // Covered above.
                } else if (!fanNormalized) {
                    fanNormalized = true;
                    forceFanWrite = false;
                    PerfTuner.setFanMode(AutoPerfService.this, PerfTuner.FAN_SMART);
                    int duty = d.fanDuty >= 0 ? d.fanDuty : d.fanTargetDuty;
                    writeFan(duty);
                    lastFanDuty = duty;
                } else if (forceFanWrite) {
                    forceFanWrite = false;
                    writeFan(d.fanTargetDuty);
                    lastFanDuty = d.fanTargetDuty;
                } else if (d.fanDuty >= 0) {
                    writeFan(d.fanDuty);
                    lastFanDuty = d.fanDuty;
                } else if (lastFanDuty >= 0 && now - lastFanDriftMs >= DRIFT_CHECK_MS
                        && PerfTuner.fanManualDrifted(AutoPerfService.this, lastFanDuty)) {
                    lastFanDriftMs = now;
                    writeFan(lastFanDuty);
                }
                nextDelay = d.gameMode ? 350L : 500L;
            } catch (Throwable ignored) {
                nextDelay = 1000L;
            } finally {
                if (!stopLoop && running) schedule(nextDelay);
            }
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
        long t = SystemClock.uptimeMillis();

        if (st.efficiency != null && st.efficiency.freqs.length > 0
                && d.effCapKhz > 0) {
            int want = PerfTuner.snapMax(st.efficiency.freqs, d.effCapKhz);
            int live = st.efficiency.max;
            boolean targetChanged = lastTargetEff > 0 && want != lastTargetEff;
            boolean thermalOk = !d.thermalLimited && d.tempC < 80f;
            boolean need = live > want
                    || (live != want && lastTargetEff <= 0 && thermalOk)
                    || (live != want && targetChanged && thermalOk)
                    || (live < want && thermalOk && t - lastCapWriteAt >= 5000L);
            if (need) {
                if (PerfTuner.setCpu(st.efficiency, want, 0, null)) {
                    lastTargetEff = want;
                    lastCapWriteAt = t;
                }
            } else if (live == want) {
                lastTargetEff = want;
            }
        }
        if (st.performance != null && st.performance.freqs.length > 0
                && d.perfCapKhz > 0) {
            int want = PerfTuner.snapMax(st.performance.freqs, d.perfCapKhz);
            int live = st.performance.max;
            boolean targetChanged = lastTargetPerf > 0 && want != lastTargetPerf;
            boolean thermalOk = !d.thermalLimited && d.tempC < 80f;
            boolean need = live > want
                    || (live != want && lastTargetPerf <= 0 && thermalOk)
                    || (live != want && targetChanged && thermalOk)
                    || (live < want && thermalOk && t - lastCapWriteAt >= 5000L);
            if (need) {
                if (PerfTuner.setCpu(st.performance, want, 0, null)) {
                    lastTargetPerf = want;
                    lastCapWriteAt = t;
                }
            } else if (live == want) {
                lastTargetPerf = want;
            }
        }
        if (st.gpu != null && st.gpu.freqs.length > 0 && d.gpuCapHz > 0) {
            int want = PerfTuner.snapMax(st.gpu.freqs, d.gpuCapHz);
            int wantMin = PerfTuner.snapMin(st.gpu.freqs, d.gpuMinHz > 0
                    ? d.gpuMinHz : st.gpu.freqs[0]);
            if (wantMin > want) wantMin = want;
            int liveMax = st.gpu.max;
            int liveMin = st.gpu.min;
            boolean targetChanged = lastTargetGpu > 0
                    && (want != lastTargetGpu || wantMin != lastTargetGpuMin);
            boolean thermalOk = !d.thermalLimited && d.tempC < 80f;
            boolean need = liveMax > want || liveMin > wantMin
                    || ((liveMax != want || liveMin != wantMin)
                    && (lastTargetGpu <= 0 || targetChanged) && thermalOk)
                    || ((liveMax < want || liveMin < wantMin) && thermalOk
                    && t - lastCapWriteAt >= 5000L);
            if (need) {
                if (PerfTuner.setGpu(st.gpu, want, wantMin)) {
                    lastTargetGpu = want;
                    lastTargetGpuMin = wantMin;
                    lastCapWriteAt = t;
                }
            } else if (liveMax == want && liveMin == wantMin) {
                lastTargetGpu = want;
                lastTargetGpuMin = wantMin;
            }
        }
    }

    private static final String[] PACING_PATHS = {
            "/sys/devices/system/cpu/cpufreq/policy0/walt/down_rate_limit_us",
            "/sys/devices/system/cpu/cpufreq/policy6/walt/down_rate_limit_us",
            "/proc/sys/walt/sched_upmigrate",
            "/proc/sys/walt/sched_downmigrate",
            "/sys/class/kgsl/kgsl-3d0/idle_timer",
            "/sys/devices/system/cpu/bus_dcvs/LLCC/soc:qcom,memlat:llcc:gold/min_freq",
            "/sys/devices/system/cpu/bus_dcvs/LLCC/soc:qcom,memlat:llcc:prime/min_freq",
            "/sys/devices/system/cpu/bus_dcvs/DDR/soc:qcom,memlat:ddr:prime/min_freq"
    };
    private static final String[] PACING_ON = {
            "20000", "20000", "85", "70", "120", "600000", "600000", "1555000"
    };
    private static final String[] PACING_OFF_FALLBACK = {
            "5000", "5000", "80", "70", "80", "350000", "350000", "547000"
    };
    private static String[] pacingOriginals(Context context) {
        Prefs prefs = new Prefs(context);
        String raw = prefs.perfPacingOriginals();
        String[] vals = new String[PACING_PATHS.length];
        if (raw == null || raw.isEmpty()) {
            for (int i = 0; i < vals.length; i++) {
                String v = PerfTuner.readSysText(PACING_PATHS[i]);
                vals[i] = v == null || v.isEmpty() ? "-" : v;
            }
            prefs.setPerfPacingOriginals(String.join("|", vals));
        } else {
            String[] parsed = raw.split("\\|", -1);
            for (int i = 0; i < vals.length; i++) {
                vals[i] = i < parsed.length && !parsed[i].isEmpty() ? parsed[i] : "-";
            }
        }
        return vals;
    }

    private void applyPacing(boolean pacingOn, boolean busBoostOn, long now,
                             Context context) {
        boolean pacingChanged = pacingOn != lastPacingOn
                || (pacingOn && now > 0L && now - lastPacingCheckMs >= 10_000L);
        boolean busChanged = busBoostOn != lastBusBoostOn;
        if (!pacingChanged && !busChanged) return;
        String[] orig = pacingOriginals(context);
        StringBuilder cmd = new StringBuilder();
        if (pacingChanged) {
            for (int i = 0; i < 5; i++) {
                String value = pacingOn ? PACING_ON[i]
                        : ("-".equals(orig[i]) ? PACING_OFF_FALLBACK[i] : orig[i]);
                if (cmd.length() > 0) cmd.append("; ");
                cmd.append("echo ").append(value).append(" > ")
                        .append(PACING_PATHS[i]).append(" 2>/dev/null");
            }
        }
        if (busChanged) {
            for (int i = 5; i < 8; i++) {
                String value = busBoostOn ? PACING_ON[i]
                        : ("-".equals(orig[i]) ? PACING_OFF_FALLBACK[i] : orig[i]);
                if (cmd.length() > 0) cmd.append("; ");
                cmd.append("echo ").append(value).append(" > ")
                        .append(PACING_PATHS[i]).append(" 2>/dev/null");
            }
        }
        boolean ok = cmd.length() == 0 || PerfTuner.Root.writeOk(cmd.toString());
        if (ok) {
            if (pacingChanged) {
                lastPacingOn = pacingOn;
                lastPacingCheckMs = now;
            }
            if (busChanged) lastBusBoostOn = busBoostOn;
        }
    }

    private void writeFan(int duty) {
        if (duty < 0) return;
        if (!fanTouched) {
            new Prefs(this).setFanPavoTouched(true);
            fanTouched = true;
        }
        if (VendorFan.setPercent(duty)) {
            if (manualHeld) {
                PerfTuner.setFanMode(this, PerfTuner.FAN_SMART);
                manualHeld = false;
            }
        } else if (manualHeld) {
            PerfTuner.setFanDuty(duty);
        } else {
            PerfTuner.setFanManual(duty);
            manualHeld = true;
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
