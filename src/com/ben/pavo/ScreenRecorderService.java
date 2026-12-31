package com.ben.pavo;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.util.Locale;

/** Foreground service that owns the MediaProjection session and recording engine. */
public final class ScreenRecorderService extends Service {
    static final String ACTION_START = "com.ben.pavo.action.SR_START";
    static final String ACTION_STOP = "com.ben.pavo.action.SR_STOP";
    static final String EXTRA_RESULT_CODE = "sr_result_code";
    static final String EXTRA_RESULT_DATA = "sr_result_data";
    static final String EXTRA_CONFIG = "sr_config";

    private static final String CHANNEL_ID = "aurora_screen_record";
    private static final String TOUCH_PREFS = "screen_recorder_touch";
    private static final String TAG = "PavoRecorderService";
    private static final int NOTIFICATION_ID = 4301;
    private static final int COLOR = 0xFFFF3D3D;

    private static volatile boolean recording;
    private static volatile boolean saving;
    private static volatile long startedAt;
    private static volatile String lastSavedPath;
    private static volatile String lastError;
    private static volatile String activePath;
    private volatile String targetPackage;
    private volatile String targetLabel;

    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile ScreenRecorderEngine engine;
    private volatile MediaProjection projection;
    private MediaProjection.Callback projectionCallback;
    private volatile ScreenRecorderConfig config;
    private String notificationText = "Preparing\u2026";
    private int previousShowTouches = -1;
    private boolean touchesChanged;
    private ScreenRecorderOverlay overlay;
    private boolean overlayUnavailable;
    private boolean paused;
    private long pausedAt;
    private long pausedTotal;
    private boolean deviceAudioOn;
    private boolean micAudioOn;
    private boolean started;
    private boolean stopping;
    private volatile boolean destroyed;

    static boolean isRecording() {
        return recording;
    }

    static boolean isSaving() {
        return saving;
    }

    static long recordingStartedAt() {
        return startedAt;
    }

    static String lastSavedPath() {
        return lastSavedPath;
    }

    static String lastError() {
        return lastError;
    }

    /** Absolute path of the file currently being recorded or saved, or null. */
    static String activePath() {
        return activePath;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        // If a previous process died mid-recording, put the user's touch-dot
        // setting back before starting a new session.
        restoreTouchDots();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopRecording(true);
            return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(action)) return START_NOT_STICKY;
        if (started) return START_NOT_STICKY;

        Intent configIntent = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableExtra(EXTRA_CONFIG, Intent.class)
                : intent.getParcelableExtra(EXTRA_CONFIG);
        config = ScreenRecorderConfig.fromIntent(configIntent);
        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent data = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent.class)
                : intent.getParcelableExtra(EXTRA_RESULT_DATA);
        if (config == null || data == null) {
            fail("The screen recording permission was not returned.");
            return START_NOT_STICKY;
        }

        destroyed = false;
        ScreenRecorderCompactor.resetCancel();
        started = true;
        stopping = false;
        recording = true;
        saving = false;
        overlayUnavailable = false;
        activePath = null;
        targetPackage = null;
        targetLabel = null;
        startedAt = System.currentTimeMillis();
        lastSavedPath = null;
        lastError = null;
        previousShowTouches = -1;
        touchesChanged = false;
        paused = false;
        pausedAt = 0L;
        pausedTotal = 0L;
        try {
            boolean micFgsAllowed = startForegroundCompat();
            if (!micFgsAllowed && config.micAudio) {
                config = new ScreenRecorderConfig(config.mode, config.quality,
                        config.resolution, config.format, config.fps, config.bitrateKbps,
                        config.deviceAudio, false, config.showTouches,
                        config.hideControls, config.compactAfterSave,
                        config.width, config.height, config.densityDpi);
                LToast.makeText(this,
                        "Microphone is unavailable while recording in the background.",
                        Toast.LENGTH_LONG).show();
            }
            MediaProjectionManager manager =
                    (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            projection = manager == null ? null
                    : manager.getMediaProjection(resultCode, data);
            if (projection == null) throw new IllegalStateException("Projection unavailable");
            projectionCallback = new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    main.post(new Runnable() {
                        @Override public void run() { stopRecording(false); }
                    });
                }
                @Override
                public void onCapturedContentResize(int width, int height) {
                    ScreenRecorderEngine current = engine;
                    if (current != null) current.onCapturedContentResize(width, height);
                }
            };
            projection.registerCallback(projectionCallback, main);

            resolveRecordingTarget();
            if (config.showTouches) applyTouchDots(true);
            else applyTouchDots(false);
            engine = new ScreenRecorderEngine(this, config, projection,
                    new ScreenRecorderEngine.Listener() {
                        @Override public void onInfo(String message) {
                            main.post(new Runnable() {
                                @Override public void run() {
                                    if (message != null && !message.isEmpty()) {
                                        LToast.makeText(ScreenRecorderService.this, message,
                                                Toast.LENGTH_LONG).show();
                                    }
                                }
                            });
                        }
                        @Override public void onError(final String message) {
                            main.post(new Runnable() {
                                @Override public void run() {
                                    if (destroyed || stopping) return;
                                    fail(message);
                                }
                            });
                        }
                    });
            engine.start();
            activePath = engine.outputFile() == null ? null
                    : engine.outputFile().getAbsolutePath();
            deviceAudioOn = config.deviceAudio && engine.hasDeviceAudio();
            micAudioOn = config.micAudio && engine.hasMicAudio();
            overlay = new ScreenRecorderOverlay(this);
            final ScreenRecorderOverlay.Listener overlayListener =
                    new ScreenRecorderOverlay.Listener() {
                        @Override public void onPauseResume() { togglePause(); }
                        @Override public void onStop() { stopRecording(true); }
                        @Override public void onToggleDevice() { toggleDeviceAudio(); }
                        @Override public void onToggleMic() { toggleMicAudio(); }
                        @Override public void onScreenshot() { takeScreenshot(); }
                        @Override public void onControlsVisibilityUnsupported() {
                            LToast.makeText(ScreenRecorderService.this,
                                    "Controls may appear in this recording on this device.",
                                    Toast.LENGTH_LONG).show();
                        }
                    };
            boolean overlayShown = false;
            try {
                overlayShown = overlay.show(overlayListener, deviceAudioOn, micAudioOn,
                        config.hideControls);
            } catch (Throwable t) {
                Log.w(TAG, "Overlay creation failed", t);
            }
            if (!overlayShown) {
                Log.w(TAG, "Overlay permission missing; controls available from notification");
                overlay = null;
                overlayUnavailable = true;
                LToast.makeText(this,
                        "Overlay controls unavailable; use the notification to stop recording.",
                        Toast.LENGTH_LONG).show();
            }
            notificationText = "Recording";
            updateNotification();
            main.removeCallbacks(ticker);
            main.post(ticker);
        } catch (Throwable t) {
            fail(t.getMessage() == null ? "Could not start recording." : t.getMessage());
        }
        return START_NOT_STICKY;
    }

    /**
     * Starts the foreground service. Returns false if the microphone FGS type
     * was refused and the service had to continue with projection-only type.
     */
    private boolean startForegroundCompat() {
        Notification n = buildNotification("Preparing\u2026");
        int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
        boolean wantsMic = config != null && config.micAudio
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                        == PackageManager.PERMISSION_GRANTED;
        if (wantsMic) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        try {
            startForeground(NOTIFICATION_ID, n, type);
            return true;
        } catch (Throwable first) {
            Log.w(TAG, "Could not start foreground with microphone type", first);
            if (wantsMic) {
                try {
                    startForeground(NOTIFICATION_ID, n,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
                    return false;
                } catch (Throwable second) {
                    throw new IllegalStateException(
                            "Could not start foreground recording service.", second);
                }
            }
            throw new IllegalStateException(
                    "Could not start foreground recording service.", first);
        }
    }

    private void switchToSavingForeground() {
        try {
            startForeground(NOTIFICATION_ID,
                    buildNotification(Loc.s(this, "Saving recording\u2026")),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } catch (Throwable t) {
            Log.w(TAG, "Could not switch to dataSync foreground type", t);
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                "Screen recording", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Pavo screen recording status and stop control");
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, ScreenRecorderActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 10, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, ScreenRecorderService.class);
        stop.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 11, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_stat_recording)
                .setContentTitle(Loc.s(this, "Pavo screen recording"))
                .setContentText(Loc.s(this, text))
                .setContentIntent(content)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setColor(COLOR)
                .addAction(android.R.drawable.ic_media_pause,
                        Loc.s(this, "STOP"), stopPi);
        return b.build();
    }

    private void updateNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        String text = notificationText;
        if (recording) {
            ScreenRecorderEngine current = engine;
            if (current != null) {
                // Keep the overlay toggles truthful if a source failed at runtime.
                if (deviceAudioOn && !current.hasDeviceAudio()) deviceAudioOn = false;
                if (micAudioOn && !current.hasMicAudio()) micAudioOn = false;
            }
            long secs = elapsedSeconds();
            String clock = String.format(Locale.US, "%02d:%02d",
                    secs / 60L, secs % 60L);
            if (paused) {
                text = String.format(Locale.US, Loc.s(this, "PAUSED %1$s"), clock);
            } else {
                text = String.format(Locale.US, "%s  %s",
                        Loc.s(this, "Recording"), clock);
            }
            if (overlayUnavailable) text += "  \u00b7  " + Loc.s(this, "No overlay");
            if (overlay != null) {
                overlay.update(paused, deviceAudioOn, micAudioOn, secs);
            }
        }
        try {
            nm.notify(NOTIFICATION_ID, buildNotification(text));
        } catch (Throwable t) {
            Log.w(TAG, "Could not update recording notification", t);
        }
    }

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (recording) {
                updateNotification();
                main.postDelayed(this, 1000L);
            }
        }
    };

    private int readShowTouches() {
        try {
            return Settings.System.getInt(getContentResolver(), "show_touches", 0);
        } catch (Throwable t) {
            return 0;
        }
    }

    private boolean writeShowTouches(int value) {
        try {
            if (PServer.available()
                    && PServer.run("settings put system show_touches " + value)) {
                return true;
            }
        } catch (Throwable ignored) {}
        try {
            return Settings.System.putInt(getContentResolver(), "show_touches", value);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private synchronized void applyTouchDots(boolean enable) {
        try {
            if (previousShowTouches < 0) previousShowTouches = readShowTouches();
            int target = enable ? 1 : 0;
            if (previousShowTouches == target && !touchesChanged) return;
            if (writeShowTouches(target)) {
                boolean changed = previousShowTouches != target;
                touchesChanged = changed;
                SharedPreferences sp = getSharedPreferences(TOUCH_PREFS, MODE_PRIVATE);
                if (changed) {
                    sp.edit().putBoolean("pending", true)
                            .putInt("previous", previousShowTouches).apply();
                } else {
                    sp.edit().putBoolean("pending", false).remove("previous").apply();
                }
            }
        } catch (Throwable ignored) {}
    }

    /** Put the user's original "show touches" setting back when recording ends. */
    private synchronized void restoreTouchDots() {
        int previous = previousShowTouches;
        boolean changed = touchesChanged;
        try {
            SharedPreferences sp = getSharedPreferences(TOUCH_PREFS, MODE_PRIVATE);
            if (!changed && sp.getBoolean("pending", false)) {
                previous = sp.getInt("previous", 0);
                changed = true;
            }
            if (!changed) {
                touchesChanged = false;
                previousShowTouches = -1;
                return;
            }
            if (previous < 0) previous = 0;
            if (writeShowTouches(previous)) {
                touchesChanged = false;
                previousShowTouches = -1;
                sp.edit().putBoolean("pending", false).remove("previous").apply();
            } else {
                // Keep the pending restore persisted so the next service start
                // can try again instead of silently losing the user's setting.
                touchesChanged = true;
                previousShowTouches = previous;
            }
        } catch (Throwable ignored) {
            if (changed) {
                touchesChanged = true;
                if (previous >= 0) previousShowTouches = previous;
            }
        }
    }

    /** The launcher keeps touch dots off unless a recorder session is running. */
    static void forceTouchDotsOff(Context context) {
        try {
            if (PServer.available()) {
                if (PServer.run("settings put system show_touches 0")) return;
            }
            Settings.System.putInt(context.getContentResolver(), "show_touches", 0);
        } catch (Throwable ignored) {}
    }

    private long elapsedSeconds() {
        long elapsed = System.currentTimeMillis() - startedAt - pausedTotal;
        if (paused && pausedAt > 0L) elapsed -= System.currentTimeMillis() - pausedAt;
        return Math.max(0L, elapsed / 1000L);
    }

    private void togglePause() {
        if (!recording || engine == null) return;
        if (!paused) {
            paused = true;
            pausedAt = System.currentTimeMillis();
            engine.setPaused(true);
        } else {
            if (pausedAt > 0L) pausedTotal += System.currentTimeMillis() - pausedAt;
            pausedAt = 0L;
            paused = false;
            engine.setPaused(false);
        }
        if (overlay != null) overlay.update(paused, deviceAudioOn, micAudioOn, elapsedSeconds());
        updateNotification();
        LToast.makeText(this, paused ? "Recording paused" : "Recording resumed",
                Toast.LENGTH_SHORT).show();
    }

    private void toggleDeviceAudio() {
        if (engine != null && !engine.hasDeviceAudio()) {
            LToast.makeText(this, "System audio is not active for this recording",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        deviceAudioOn = !deviceAudioOn;
        if (engine != null) engine.setDeviceAudioEnabled(deviceAudioOn);
        if (overlay != null) overlay.update(paused, deviceAudioOn, micAudioOn, elapsedSeconds());
        LToast.makeText(this, deviceAudioOn ? "System audio recording on"
                : "System audio recording off", Toast.LENGTH_SHORT).show();
    }

    private void toggleMicAudio() {
        if (engine != null && !engine.hasMicAudio()) {
            LToast.makeText(this, "Microphone is not active for this recording",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        micAudioOn = !micAudioOn;
        if (engine != null) engine.setMicAudioEnabled(micAudioOn);
        if (overlay != null) overlay.update(paused, deviceAudioOn, micAudioOn, elapsedSeconds());
        LToast.makeText(this, micAudioOn ? "Microphone recording on"
                : "Microphone recording off", Toast.LENGTH_SHORT).show();
    }

    private void takeScreenshot() {
        final File dir = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_PICTURES), "Pavo Screenshots");
        final String stamp = new java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS",
                Locale.US).format(new java.util.Date());
        final File file = new File(dir, "Aurora_" + stamp + ".png");
        final boolean[] hidden = {false};
        if (overlay != null) {
            overlay.setVisible(false);
            hidden[0] = true;
        }
        main.postDelayed(new Runnable() {
            @Override public void run() {
                boolean started = false;
                try {
                    if (!dir.exists()) dir.mkdirs();
                    String command = "screencap -p " + shellQuote(file.getAbsolutePath());
                    started = PServer.available() && PServer.run(command);
                } catch (Throwable ignored) {}
                final boolean ok = started;
                main.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (hidden[0] && overlay != null) overlay.setVisible(true);
                        if (ok && file.isFile() && file.length() > 0L) {
                            MediaScannerConnection.scanFile(ScreenRecorderService.this,
                                    new String[]{file.getAbsolutePath()},
                                    new String[]{"image/png"}, null);
                            LToast.makeText(ScreenRecorderService.this, "Screenshot saved",
                                    Toast.LENGTH_SHORT).show();
                        } else {
                            LToast.makeText(ScreenRecorderService.this,
                                    "Screenshot needs PServer/root", Toast.LENGTH_SHORT).show();
                        }
                    }
                }, 900L);
            }
        }, 160L);
    }

    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static void deleteQuietly(File file) {
        if (file == null) return;
        try {
            if (file.isFile()) file.delete();
        } catch (Throwable ignored) {}
    }

    private void fail(String message) {
        if (destroyed) return;
        main.removeCallbacksAndMessages(null);
        if (overlay != null) { overlay.hide(); overlay = null; }
        lastError = message == null ? "Recording failed." : message;
        recording = false;
        saving = false;
        stopping = true;
        started = false;
        paused = false;
        pausedAt = 0L;
        pausedTotal = 0L;
        activePath = null;
        overlayUnavailable = false;
        notificationText = "Recording failed";
        LToast.makeText(this, lastError, Toast.LENGTH_LONG).show();
        final ScreenRecorderEngine current = engine;
        cleanup();
        if (current != null) {
            new Thread(new Runnable() {
                @Override public void run() {
                    File file = null;
                    try { file = current.stop(); } catch (Throwable ignored) {}
                    // A failed session must not leave a partial file behind.
                    if (file != null && file.isFile()) deleteQuietly(file);
                }
            }, "sr-fail-release").start();
        }
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
            else stopForeground(true);
        } catch (Throwable ignored) {}
        stopSelf();
    }

    private void stopRecording(boolean fromUser) {
        if (stopping) return;
        if (!started) {
            stopSelf();
            return;
        }
        stopping = true;
        recording = false;
        if (overlay != null) { overlay.hide(); overlay = null; }
        saving = true;
        notificationText = "Saving recording\u2026";
        main.removeCallbacks(ticker);
        updateNotification();
        final ScreenRecorderEngine current = engine;
        final ScreenRecorderConfig cfg = config;
        new Thread(new Runnable() {
            @Override public void run() {
                File result = null;
                String error = null;
                String notice = null;
                try {
                    if (current != null) result = current.stop();
                } catch (Throwable t) {
                    error = t.getMessage() == null ? "Could not save recording." : t.getMessage();
                }
                if (destroyed) return;
                try {
                    // Capture is over: release the projection, touch dots and
                    // foreground service type before the encoding pass begins.
                    releaseCaptureForSaving();
                    if (result == null && current != null) {
                        deleteQuietly(current.outputFile());
                    }
                    if (result == null) {
                        if (error == null) error = "No recording file was created.";
                    } else {
                        result = renameRecording(result, cfg);
                        if (result == null || !result.isFile() || result.length() <= 0L) {
                            deleteQuietly(result);
                            result = null;
                            if (error == null) error = "No recording file was created.";
                        } else {
                            activePath = result.getAbsolutePath();
                            lastSavedPath = activePath;
                            if (cfg == null || (cfg.compactAfterSave
                                    && !cfg.isWebm() && !cfg.isAvi())) {
                                final File raw = result;
                                main.post(new Runnable() {
                                    @Override public void run() {
                                        notificationText = "Compacting video\u2026";
                                        updateNotification();
                                    }
                                });
                                try {
                                    result = ScreenRecorderCompactor.compact(
                                            ScreenRecorderService.this, raw,
                                            new ScreenRecorderCompactor.Listener() {
                                                @Override public void onProgress(
                                                        final int percent) {
                                                    if (stopping) return;
                                                    main.post(new Runnable() {
                                                        @Override public void run() {
                                                            if (stopping) return;
                                                            notificationText = "Compacting "
                                                                    + Math.max(0,
                                                                    Math.min(100, percent)) + "%";
                                                            updateNotification();
                                                        }
                                                    });
                                                }
                                            });
                                } catch (Throwable t) {
                                    Log.w(TAG, "Compaction failed", t);
                                }
                                if (destroyed) return;
                                String outcome = ScreenRecorderCompactor.lastOutcome();
                                if (!"compacted".equals(outcome)
                                        && !"kept_original".equals(outcome)
                                        && !"skipped".equals(outcome)) {
                                    Log.w(TAG, "Compaction skipped: " + outcome);
                                    if ("failed".equals(outcome)
                                            || "timed_out".equals(outcome)
                                            || "unavailable".equals(outcome)) {
                                        notice = "Recording saved; compaction skipped.";
                                    }
                                }
                            }
                            if (result == null || !result.isFile() || result.length() <= 0L) {
                                if (error == null) error = "The recording file is empty.";
                            } else {
                                lastSavedPath = result.getAbsolutePath();
                                activePath = lastSavedPath;
                                try {
                                    MediaScannerConnection.scanFile(ScreenRecorderService.this,
                                            new String[]{result.getAbsolutePath()},
                                            new String[]{cfg == null ? "video/mp4"
                                                    : cfg.mimeType()}, null);
                                } catch (Throwable ignored) {}
                            }
                        }
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "Could not finish saving recording", t);
                    if (error == null) {
                        error = t.getMessage() == null
                                ? "Could not save recording." : t.getMessage();
                    }
                    if (result == null && current != null) {
                        deleteQuietly(current.outputFile());
                    }
                }
                if (destroyed) {
                    activePath = null;
                    return;
                }
                if (error != null) lastError = error;
                final String finalError = error;
                final String finalNotice = notice;
                main.post(new Runnable() {
                    @Override public void run() {
                        if (destroyed) return;
                        if (finalError != null) {
                            LToast.makeText(ScreenRecorderService.this, finalError,
                                    Toast.LENGTH_LONG).show();
                        } else if (finalNotice != null) {
                            LToast.makeText(ScreenRecorderService.this, finalNotice,
                                    Toast.LENGTH_LONG).show();
                        } else {
                            LToast.makeText(ScreenRecorderService.this,
                                    "Recording saved", Toast.LENGTH_SHORT).show();
                        }
                        finishService();
                    }
                });
            }
        }, "sr-stop").start();
    }

    private void releaseProjection() {
        MediaProjection p = projection;
        projection = null;
        MediaProjection.Callback cb = projectionCallback;
        projectionCallback = null;
        if (p != null) {
            if (cb != null) {
                try { p.unregisterCallback(cb); } catch (Throwable ignored) {}
            }
            try { p.stop(); } catch (Throwable ignored) {}
        }
    }

    private void releaseCaptureForSaving() {
        restoreTouchDots();
        releaseProjection();
        engine = null;
        switchToSavingForeground();
    }

    private void resolveRecordingTarget() {
        if (config == null || config.mode != ScreenRecorderConfig.MODE_SINGLE_APP) return;
        for (int i = 1; i <= 6; i++) {
            main.postDelayed(new Runnable() {
                @Override public void run() {
                    if (!recording || destroyed || targetPackage != null) return;
                    ForegroundApp.request(ScreenRecorderService.this);
                    String pkg = ForegroundApp.read(ScreenRecorderService.this);
                    if (pkg == null || pkg.isEmpty()
                            || pkg.equals(getPackageName())
                            || pkg.equals("com.android.systemui")
                            || pkg.equals("android")) return;
                    targetPackage = pkg;
                    try {
                        android.content.pm.PackageManager pm = getPackageManager();
                        android.content.pm.ApplicationInfo info =
                                pm.getApplicationInfo(pkg, 0);
                        CharSequence label = pm.getApplicationLabel(info);
                        if (label != null) targetLabel = label.toString();
                    } catch (Throwable ignored) {
                    }
                }
            }, i * 1000L);
        }
    }

    private File renameRecording(File file, ScreenRecorderConfig cfg) {
        if (file == null || !file.isFile() || cfg == null) return file;
        File parent = file.getParentFile();
        if (parent == null) return file;
        String prefix;
        if (cfg.mode == ScreenRecorderConfig.MODE_SINGLE_APP) {
            prefix = targetLabel != null && !targetLabel.trim().isEmpty()
                    ? targetLabel : (targetPackage == null ? "app" : targetPackage);
        } else {
            prefix = "screen";
        }
        prefix = prefix.replaceAll("[\\\\/:*?\"<>|]", "_")
                .replaceAll("\\s+", "_").trim();
        if (prefix.isEmpty()) prefix = "app";
        if (prefix.length() > 42) prefix = prefix.substring(0, 42);
        String name = file.getName();
        String stamp = name.startsWith("Aurora_") ? name.substring(7) : name;
        File dest = new File(parent, prefix + "_" + stamp);
        int i = 2;
        while (dest.exists()) {
            dest = new File(parent, prefix + "_" + i + "_" + stamp);
            i++;
        }
        try {
            if (file.renameTo(dest)) return dest;
        } catch (Throwable ignored) {}
        return file;
    }

    private void cleanup() {
        if (overlay != null) { overlay.hide(); overlay = null; }
        restoreTouchDots();
        releaseProjection();
        engine = null;
        activePath = null;
    }

    private void finishService() {
        main.removeCallbacksAndMessages(null);
        recording = false;
        saving = false;
        stopping = false;
        started = false;
        paused = false;
        pausedAt = 0L;
        pausedTotal = 0L;
        activePath = null;
        overlayUnavailable = false;
        notificationText = "Saved";
        cleanup();
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
            else stopForeground(true);
        } catch (Throwable ignored) {}
        stopSelf();
    }

    @Override
    public void onTimeout(int startId) {
        handleForegroundTimeout();
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        handleForegroundTimeout();
    }

    private void handleForegroundTimeout() {
        ScreenRecorderCompactor.cancelActive();
        if (recording) {
            stopRecording(false);
            return;
        }
        if (saving) {
            // Let the save thread finish with the original file; the active
            // compaction process was cancelled above.
            stopping = true;
            return;
        }
        stopping = true;
        started = false;
        recording = false;
        saving = false;
        activePath = null;
        cleanup();
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
            else stopForeground(true);
        } catch (Throwable ignored) {}
        stopSelf();
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        main.removeCallbacksAndMessages(null);
        ScreenRecorderCompactor.cancelActive();
        final ScreenRecorderEngine current = engine;
        cleanup();
        if (current != null) {
            // Never join codec threads/muxer finalization on the main thread.
            new Thread(new Runnable() {
                @Override public void run() {
                    try { current.stop(); } catch (Throwable ignored) {}
                }
            }, "sr-destroy-release").start();
        }
        recording = false;
        saving = false;
        stopping = false;
        started = false;
        paused = false;
        pausedAt = 0L;
        pausedTotal = 0L;
        activePath = null;
        overlayUnavailable = false;
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
            else stopForeground(true);
        } catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
