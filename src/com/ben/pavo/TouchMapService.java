package com.ben.pavo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Watches the selected game, starts/stops the virtual touch daemon and draws the
 * non-interactive button guide while that game is in front.
 */
public final class TouchMapService extends Service {
    private static volatile TouchMapService instance;
    static final String ACTION_STOP = "com.ben.pavo.touchmap.STOP";
    static final String ACTION_REFRESH = "com.ben.pavo.touchmap.REFRESH";

    private static final String TAG = "AuroraTouchMap";
    private static final String CHANNEL = "aurora_touch_mapper";
    private static final int NOTIFICATION_ID = 0x544D4150; // "TMAP"
    private static final String SHORTCUT_SOCKET = "pavo-touchmap-shortcuts";
    private static final long INACTIVE_GRACE_MS = 150L;
    private static final long UNKNOWN_GRACE_MS = 1500L;
    private static final long MIN_START_BACKOFF_MS = 1000L;
    private static final long MAX_START_BACKOFF_MS = 10000L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Object stateLock = new Object();
    private final Object shortcutLock = new Object();

    private volatile TouchMapStore store;
    private WindowManager windowManager;
    private volatile TouchMapOverlayView overlay;
    private TouchMapFabView fab;
    private WindowManager.LayoutParams fabParams;
    private boolean fabShown;
    private volatile TouchMapOverlayEditor mapEditor;
    private volatile boolean editorOpen;
    private volatile boolean running;
    private volatile boolean stopping;
    private volatile boolean destroyed;
    private volatile boolean tickInFlight;
    private volatile boolean reconfigure;
    private volatile boolean helperActive;
    private volatile String helperTarget = "";
    private volatile String activeTarget = "";
    private volatile boolean screenInteractive = true;
    private BroadcastReceiver screenReceiver;
    private volatile boolean pausedForPerf;
    private volatile boolean perfOpenAtStart;
    private volatile long lastStartAttempt;
    private volatile int startFailures;
    private volatile long startBackoffMs = MIN_START_BACKOFF_MS;
    private volatile int pserverFailures;
    private String notificationText = "";
    private volatile String shownTarget = "";
    private volatile long inactiveSince;
    private volatile long unknownSince;
    private volatile String editorTarget = "";
    private volatile boolean overlayCaptureInFlight;
    private volatile String lastOverlayKey;
    private volatile LocalServerSocket shortcutServer;
    private Thread shortcutThread;

    static void start(Context context) {
        if (context == null) return;
        TouchMapStore store = new TouchMapStore(context);
        if (!store.enabled()) return;
        try {
            Intent intent = new Intent(context, TouchMapService.class);
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
            else context.startService(intent);
        } catch (Throwable ignored) {
        }
    }

    static void stop(Context context) {
        if (context == null) return;
        try {
            Intent intent = new Intent(context, TouchMapService.class);
            intent.setAction(ACTION_STOP);
            context.startService(intent);
        } catch (Throwable ignored) {
            try {
                context.stopService(new Intent(context, TouchMapService.class));
            } catch (Throwable ignored2) {
            }
        }
    }

    static void refresh(Context context) {
        if (context == null) return;
        try {
            Intent intent = new Intent(context, TouchMapService.class);
            intent.setAction(ACTION_REFRESH);
            context.startService(intent);
        } catch (Throwable ignored) {
        }
    }

    /**
     * True when the current foreground app has Touch Mapper enabled. This is the
     * signal used by the performance overlay and app drawer to decide whether they
     * must protect their input from the virtual mapper.
     */
    static boolean isMapperEnabledForForeground(Context c) {
        TouchMapService s = instance;
        if (c == null || s == null || !s.running || s.stopping) return false;
        TouchMapStore store = s.store;
        if (store == null) store = new TouchMapStore(c);
        String pkg = ForegroundApp.read(c);
        if (pkg == null || pkg.isEmpty()) return false;
        if (pkg.equals(c.getPackageName())
                || pkg.equals("com.android.systemui")
                || pkg.equals("android")
                || pkg.equals("com.odin.gameassistant")
                || pkg.equals("com.android.launcher3")
                || pkg.equals("com.odin.odinlauncher")) {
            return false;
        }
        return store.enabled() && store.isAppEnabled(pkg);
    }

    /** True while the watcher service is alive and not shutting down. */
    static boolean isActive() {
        TouchMapService s = instance;
        return s != null && s.running && !s.stopping;
    }

    /** Nudge the watcher so it pauses or resumes mapping as soon as a modal overlay changes. */
    static void notifyModalOverlayChanged() {
        final TouchMapService s = instance;
        if (s == null) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (!s.destroyed) s.schedule(0L);
            }
        });
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        running = true;
        destroyed = false;
        stopping = false;
        store = new TouchMapStore(this);
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        screenInteractive = pm == null || pm.isInteractive();
        registerScreenReceiver();
        createChannel();
        startForeground(NOTIFICATION_ID, notification("Touch Mapper ready"));
        startShortcutBridge();
    }

    private void registerScreenReceiver() {
        screenReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || intent.getAction() == null) return;
                if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                    screenInteractive = false;
                    schedule(0L);
                } else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                    screenInteractive = true;
                    schedule(0L);
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screenReceiver, filter);
            }
        } catch (Throwable t) {
            Log.w(TAG, "screen receiver unavailable", t);
        }
    }

    private void unregisterScreenReceiver() {
        if (screenReceiver == null) return;
        try {
            unregisterReceiver(screenReceiver);
        } catch (Throwable ignored) {
        }
        screenReceiver = null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            TouchMapStore store = this.store;
            if (store != null) store.disableAllApps();
            requestControlledStop();
            return START_NOT_STICKY;
        }
        TouchMapStore store = this.store;
        if (store == null || !store.enabled()) {
            requestControlledStop();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_REFRESH.equals(intent.getAction())) {
            reconfigure = true;
            lastStartAttempt = 0L;
            startFailures = 0;
        }
        schedule(0L);
        return START_NOT_STICKY;
    }

    private void requestControlledStop() {
        stopping = true;
        main.removeCallbacksAndMessages(null);
        io.execute(new Runnable() {
            @Override
            public void run() {
                cleanupBlocking();
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        cleanupViewsMain();
                        if (!destroyed) stopSelf();
                    }
                });
            }
        });
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        requestControlledStop();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running = false;
        destroyed = true;
        stopping = true;
        if (instance == this) instance = null;
        main.removeCallbacksAndMessages(null);
        unregisterScreenReceiver();
        cleanupViewsMain();
        io.execute(new Runnable() {
            @Override
            public void run() {
                cleanupBlocking();
            }
        });
        io.shutdown();
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void schedule(long delay) {
        if (!running || destroyed || stopping) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            main.removeCallbacks(tick);
            main.postDelayed(tick, Math.max(0L, delay));
        } else {
            final long when = Math.max(0L, delay);
            main.post(new Runnable() {
                @Override
                public void run() {
                    if (running && !destroyed && !stopping) {
                        main.removeCallbacks(tick);
                        main.postDelayed(tick, when);
                    }
                }
            });
        }
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running || destroyed || stopping || tickInFlight) return;
            tickInFlight = true;
            io.execute(new Runnable() {
                @Override
                public void run() {
                    long delay;
                    try {
                        delay = processOnce();
                    } catch (Throwable t) {
                        Log.w(TAG, "poll failed", t);
                        delay = 2000L;
                    }
                    final long nextDelay = delay;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            tickInFlight = false;
                            if (!running || destroyed || stopping) return;
                            if (nextDelay < 0L) {
                                io.execute(new Runnable() {
                                    @Override
                                    public void run() {
                                        cleanupBlocking();
                                        main.post(new Runnable() {
                                            @Override
                                            public void run() {
                                                cleanupViewsMain();
                                                if (!destroyed && !stopping) stopSelf();
                                            }
                                        });
                                    }
                                });
                            } else {
                                schedule(nextDelay);
                            }
                        }
                    });
                }
            });
        }
    };

    private boolean isInteractive() {
        if (!screenInteractive) return false;
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm == null || pm.isInteractive();
        } catch (Throwable ignored) {
            return true;
        }
    }

    /** @return millis until the next poll, or negative to stop the service. */
    private long processOnce() {
        if (stopping || destroyed) return -1L;
        TouchMapStore store = this.store;
        if (store == null || !store.enabled()) return -1L;
        if (!isInteractive()) {
            pauseForInactive("Paused · screen off");
            return 5000L;
        }
        if (!PServer.available()) {
            long delay = Math.min(8000L, 1000L << Math.min(3, pserverFailures));
            if (pserverFailures < 8) pserverFailures++;
            if (!TouchMapManager.isRunning(this)) {
                helperActive = false;
                helperTarget = "";
                hideOverlay();
                hideFab();
            }
            setNotification("PServerBinder unavailable · retrying");
            return delay;
        }
        pserverFailures = 0;
        if (shortcutServer == null) startShortcutBridge();
        boolean canDraw = Settings.canDrawOverlays(this);
        boolean canA11y = PavoA11yService.hasAccessibility();
        if (!canDraw && !canA11y) {
            if (helperActive || TouchMapManager.isRunning(this)) pauseHelper();
            hideOverlay();
            hideFab();
            setNotification("Allow overlay or accessibility permission for Touch Mapper");
            return 2000L;
        }
        String rawPkg = foregroundPackage();
        boolean snapshotKnown = rawPkg != null && !rawPkg.isEmpty();
        if (!snapshotKnown) {
            long now = System.currentTimeMillis();
            if (unknownSince == 0L) unknownSince = now;
            if (now - unknownSince < UNKNOWN_GRACE_MS) return 300L;
            pauseForInactive("Paused · foreground unknown");
            return 700L;
        }
        unknownSince = 0L;
        String pkg = usablePackage(rawPkg);
        boolean active = pkg != null && store.isAppEnabled(pkg);
        if (!rawPkg.equals(lastForegroundLog)) {
            lastForegroundLog = rawPkg;
            Log.i(TAG, "foreground " + rawPkg + " active=" + active);
        }
        if (active) {
            inactiveSince = 0L;
            activeTarget = pkg;
            if (editorOpen && !pkg.equals(editorTarget)) {
                discardEditor();
            }
            boolean perfPanel = PerfOverlayService.isOverlayPanelVisible();
            boolean drawerOpen = PavoA11yService.isFloatingDrawerVisible()
                    || PavoInputService.isFloatingDrawerVisible();
            boolean quickOpen = QuickPanelHost.isVisible();
            boolean regionOpen = RegionCapture.isVisible();
            boolean perfInput = PerfOverlayService.isInputModal();
            boolean perfMenu = PerfOverlayService.isMenuOpen()
                    || PerfOverlayService.isEditMode();
            boolean perfDetail = PerfOverlayService.isDetailOpen()
                    || (PerfOverlayService.hasAnyOverlayVisible()
                    && !PerfOverlayService.isOverlayPanelVisible()
                    && !perfPanel);
            boolean modalOverlay = perfMenu || perfInput || perfDetail
                    || drawerOpen || quickOpen || regionOpen;
            if (modalOverlay) {
                pauseHelper();
                hideFab();
                hideOverlay();
                pausedForPerf = false;
                setNotification("Mapping paused · overlay open");
                return 500L;
            }
            showFab();
            if (editorOpen) {
                hideOverlay();
                setNotification("Editing " + appLabel(pkg));
                return 1000L;
            }
            if (perfPanel) {
                boolean mapping = helperActive || TouchMapManager.isRunning(this);
                if (!pausedForPerf && mapping && !perfOpenAtStart) {
                    pausedForPerf = true;
                    hideFab();
                    hideOverlay();
                    pauseHelper();
                    setNotification("Mapping paused · overlay open");
                    return 500L;
                }
                if (pausedForPerf) {
                    hideFab();
                    hideOverlay();
                    return 500L;
                }
                hideOverlay();
            } else {
                pausedForPerf = false;
                perfOpenAtStart = false;
            }
            if (!pkg.equals(helperTarget)) {
                if (helperActive || TouchMapManager.isRunning(this)) pauseHelper();
                helperActive = false;
                helperTarget = "";
                lastStartAttempt = 0L;
                startFailures = 0;
                startBackoffMs = MIN_START_BACKOFF_MS;
            }
            if (reconfigure) {
                reconfigure = false;
                pauseHelper();
                helperActive = false;
                helperTarget = "";
                lastStartAttempt = 0L;
                startFailures = 0;
                startBackoffMs = MIN_START_BACKOFF_MS;
            }
            List<TouchTarget> layout = store.layout(pkg);
            boolean useStick = store.stickEnabled(pkg);
            TouchStick stick = store.stick(pkg);
            int rightMode = store.rightMode(pkg);
            RightStick right = new RightStick(rightMode, store.rightZone(pkg, rightMode));
            boolean rightHold = store.rightHold(pkg);
            List<TouchCombo> combos = store.combos(pkg);
            boolean buttonsHidden = store.buttonsHidden(pkg);
            if (helperActive && !TouchMapManager.isRunning(this)) {
                helperActive = false;
                helperTarget = "";
                lastStartAttempt = 0L;
            }
            long now = System.currentTimeMillis();
            if (stopping || destroyed) return -1L;
            if (!helperActive && now - lastStartAttempt >= startBackoffMs) {
                lastStartAttempt = now;
                Log.i(TAG, "start helper for " + pkg);
                perfOpenAtStart = perfPanel;
                setNotification("Starting touch map for " + appLabel(pkg) + "…");
                helperActive = TouchMapManager.start(this, layout, stick, useStick, right,
                        combos, rightHold, false);
                if (helperActive) {
                    helperTarget = pkg;
                    startFailures = 0;
                    startBackoffMs = MIN_START_BACKOFF_MS;
                } else {
                    startFailures++;
                    startBackoffMs = Math.min(MAX_START_BACKOFF_MS,
                            MIN_START_BACKOFF_MS << Math.min(4, startFailures));
                    // Manager restores the remapper on failure too; keep this as
                    // a second safety net if start failed before handoff.
                    ControllerRemapManager.ensureInputDaemon(this);
                }
            }
            if (helperActive) {
                if (!perfPanel) {
                    showOverlay(pkg, layout, stick, useStick, right, combos, buttonsHidden);
                }
                setNotification("Mapping " + appLabel(pkg)
                        + " · " + RightStick.label(right.mode));
            } else {
                hideOverlay();
                String error = TouchMapManager.lastError();
                boolean waiting = now - lastStartAttempt < startBackoffMs;
                if (waiting && error.isEmpty()) {
                    setNotification("Touch map starting for " + appLabel(pkg) + "…");
                } else {
                    setNotification("Touch map unavailable"
                            + (error.isEmpty() ? " · check PServer" : " · " + error));
                }
            }
            return Math.max(500L, Math.min(1000L, startBackoffMs));
        }

        long now = System.currentTimeMillis();
        if (inactiveSince == 0L) inactiveSince = now;
        if (now - inactiveSince < INACTIVE_GRACE_MS) return 120L;
        pauseForInactive("Waiting for the enabled app");
        int count = store.enabledCount();
        setNotification(count == 1
                ? "Waiting for the enabled app"
                : "Waiting for " + count + " enabled apps");
        return 1000L;
    }

    private String lastForegroundLog = "";

    private void pauseForInactive(String text) {
        inactiveSince = 0L;
        unknownSince = 0L;
        pausedForPerf = false;
        perfOpenAtStart = false;
        hideOverlay();
        hideFab();
        if (editorOpen) discardEditor();
        pauseHelper();
        activeTarget = "";
        helperActive = false;
        helperTarget = "";
        lastStartAttempt = 0L;
        startFailures = 0;
        startBackoffMs = MIN_START_BACKOFF_MS;
        shownTarget = "";
        setNotification(text);
    }

    private void pauseHelper() {
        if (helperActive || TouchMapManager.isRunning(this)) {
            TouchMapManager.stop(this);
        }
        helperActive = false;
        helperTarget = "";
        ControllerRemapManager.ensureInputDaemon(this);
    }

    private void startShortcutBridge() {
        synchronized (shortcutLock) {
            if (shortcutServer != null) return;
            try {
                final LocalServerSocket server = new LocalServerSocket(SHORTCUT_SOCKET);
                shortcutServer = server;
                Thread thread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        while (running && !destroyed && shortcutServer == server) {
                            LocalSocket client = null;
                            try {
                                client = server.accept();
                                android.net.Credentials cred = client.getPeerCredentials();
                                if (cred == null || cred.getUid() != 0) {
                                    try { client.close(); } catch (Throwable ignored) {}
                                    client = null;
                                    continue;
                                }
                                BufferedReader reader = new BufferedReader(new InputStreamReader(
                                        client.getInputStream(), StandardCharsets.UTF_8));
                                String line;
                                while (running && (line = reader.readLine()) != null) {
                                    handleShortcutLine(line);
                                }
                            } catch (Throwable ignored) {
                            } finally {
                                if (client != null) {
                                    try { client.close(); } catch (Throwable ignored) {}
                                }
                            }
                        }
                    }
                }, "touchmap-shortcuts");
                thread.setDaemon(true);
                thread.start();
                shortcutThread = thread;
                Log.i(TAG, "shortcut bridge listening");
            } catch (Throwable t) {
                // Retried from the poll loop; a name left over by a dying process
                // must not disable the controller shortcuts for the whole session.
                Log.w(TAG, "shortcut bridge unavailable", t);
                shortcutServer = null;
            }
        }
    }

    private void stopShortcutBridge() {
        LocalServerSocket server;
        synchronized (shortcutLock) {
            server = shortcutServer;
            shortcutServer = null;
            shortcutThread = null;
        }
        if (server != null) {
            try {
                server.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void handleShortcutLine(String line) {
        if (line == null) return;
        String[] parts = line.trim().split("\\s+");
        if (parts.length != 3 || !"K".equals(parts[0])) return;
        try {
            final int code = Integer.parseInt(parts[1]);
            final int value = Integer.parseInt(parts[2]);
            main.post(new Runnable() {
                @Override
                public void run() {
                    if (!destroyed) handleShortcutKey(code, value);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private void handleShortcutKey(int code, int value) {
        // Route controller shortcuts through the normal pass-through handler so
        // they behave exactly as they do when Touch Mapper is not active.
        PavoInputService.handleRawKeyFromMapper(this, code, value);
        if (value == 1 && running && !destroyed) schedule(0L);
    }

    private String foregroundPackage() {
        String cached = ForegroundApp.read(this);
        ForegroundApp.request(this);
        return cached == null || cached.isEmpty() ? null : cached;
    }

    private String usablePackage(String pkg) {
        if (pkg == null) return null;
        if (pkg.equals(getPackageName())) return null;
        if (pkg.equals("com.android.systemui")) return null;
        if (pkg.equals("android")) return null;
        if (pkg.equals("com.odin.gameassistant")) return null;
        if (pkg.equals("com.android.launcher3")) return null;
        if (pkg.equals("com.odin.odinlauncher")) return null;
        return pkg;
    }

    private void showOverlay(final String target, final List<TouchTarget> layout,
                             final TouchStick stick, final boolean useStick,
                             final RightStick right, final List<TouchCombo> combos,
                             final boolean buttonsHidden) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (!running || destroyed || stopping || editorOpen
                        || !Settings.canDrawOverlays(TouchMapService.this)) return;
                if (overlay == null) {
                    if (overlayCaptureInFlight) return;
                    overlayCaptureInFlight = true;
                    new Thread(new Runnable() {
                        @Override public void run() {
                            Backdrop captured = null;
                            try {
                                captured = ScreenCaptureBackdrop.capture(TouchMapService.this);
                            } catch (Throwable ignored) {
                            }
                            final Backdrop guideBackdrop = captured;
                            main.post(new Runnable() {
                                @Override public void run() {
                                    overlayCaptureInFlight = false;
                                    if (!running || destroyed || stopping || editorOpen
                                            || overlay != null
                                            || !Settings.canDrawOverlays(TouchMapService.this)) {
                                        if (guideBackdrop != null
                                                && guideBackdrop.bitmap != null) {
                                            guideBackdrop.bitmap.recycle();
                                        }
                                        return;
                                    }
                                    TouchMapOverlayView view =
                                            new TouchMapOverlayView(TouchMapService.this);
                                    if (guideBackdrop != null) view.setBackdrop(guideBackdrop);
                                    WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                                            WindowManager.LayoutParams.MATCH_PARENT,
                                            WindowManager.LayoutParams.MATCH_PARENT,
                                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                                    | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                                            PixelFormat.TRANSLUCENT);
                                    lp.gravity = Gravity.TOP | Gravity.START;
                                    lp.setTitle("Pavo touch guide");
                                    try {
                                        windowManager.addView(view, lp);
                                    } catch (Throwable t) {
                                        view.releaseBackdrop();
                                        return;
                                    }
                                    overlay = view;
                                    lastOverlayKey = null;
                                    applyOverlayState(target, layout, stick, useStick, right,
                                            combos, buttonsHidden);
                                }
                            });
                        }
                    }, "touchmap-backdrop").start();
                    return;
                }
                applyOverlayState(target, layout, stick, useStick, right, combos, buttonsHidden);
            }
        });
    }

    private void applyOverlayState(String target, List<TouchTarget> layout, TouchStick stick,
                                   boolean useStick, RightStick right, List<TouchCombo> combos,
                                   boolean buttonsHidden) {
        TouchMapOverlayView view = overlay;
        if (view == null) return;
        TouchMapStore store = this.store;
        if (store == null) return;
        boolean leftHidden = store.leftJoyHidden(target);
        float leftAlpha = store.leftJoyAlpha(target);
        boolean rightHidden = store.rightJoyHidden(target);
        float rightAlpha = store.rightJoyAlpha(target);
        StringBuilder key = new StringBuilder(128);
        key.append(target).append('|').append(useStick).append('|').append(buttonsHidden)
                .append('|').append(leftHidden).append('|').append(leftAlpha)
                .append('|').append(rightHidden).append('|').append(rightAlpha);
        if (stick != null) {
            key.append('|').append(stick.x).append(',').append(stick.y)
                    .append(',').append(stick.radius);
        }
        if (right != null) {
            key.append('|').append(right.mode);
            if (right.zone != null) {
                key.append(',').append(right.zone.x).append(',').append(right.zone.y)
                        .append(',').append(right.zone.radius);
            }
        }
        if (layout != null) {
            for (TouchTarget t : layout) {
                if (t == null) continue;
                key.append('|').append(t.code).append(',').append(t.x).append(',')
                        .append(t.y).append(',').append(t.radius).append(',')
                        .append(t.alpha).append(',').append(t.hidden);
            }
        }
        if (combos != null) {
            for (TouchCombo c : combos) {
                if (c == null) continue;
                key.append('|').append(c.modifier).append(',').append(c.button).append(',')
                        .append(c.x).append(',').append(c.y).append(',')
                        .append(c.radius).append(',').append(c.alpha).append(',')
                        .append(c.hidden);
            }
        }
        String nextKey = key.toString();
        if (nextKey.equals(lastOverlayKey)) {
            if (!target.equals(shownTarget)) {
                view.bringToFront();
                shownTarget = target;
            }
            return;
        }
        lastOverlayKey = nextKey;
        view.setLayout(layout, stick, useStick, right, combos);
        view.setButtonsHidden(buttonsHidden);
        view.setJoystickAppearance(leftHidden, leftAlpha, rightHidden, rightAlpha);
        view.bringToFront();
        shownTarget = target;
    }

    private int[] screenSize() {
        try {
            if (Build.VERSION.SDK_INT >= 30 && windowManager != null) {
                Rect bounds = windowManager.getMaximumWindowMetrics().getBounds();
                if (bounds.width() > 0 && bounds.height() > 0) {
                    return new int[]{bounds.width(), bounds.height()};
                }
            }
        } catch (Throwable ignored) {
        }
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        return new int[]{Math.max(1, dm.widthPixels), Math.max(1, dm.heightPixels)};
    }

    private void showFab() {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (!running || destroyed || stopping || editorOpen
                        || !Settings.canDrawOverlays(TouchMapService.this)) return;
                final int[] screen = screenSize();
                final int width = screen[0];
                final int height = screen[1];
                final int size = Ui.dp(TouchMapService.this, 48);
                if (fab == null) {
                    fab = new TouchMapFabView(TouchMapService.this);
                    int fx = store.fabX();
                    int fy = store.fabY();
                    if (fx == Integer.MIN_VALUE) fx = (width - size) / 2;
                    if (fy == Integer.MIN_VALUE) fy = Ui.dp(TouchMapService.this, 10);
                    fx = Math.max(0, Math.min(Math.max(0, width - size), fx));
                    fy = Math.max(0, Math.min(Math.max(0, height - size), fy));
                    fabParams = new WindowManager.LayoutParams(
                            size, size,
                            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                            PixelFormat.TRANSLUCENT);
                    fabParams.gravity = Gravity.TOP | Gravity.START;
                    fabParams.x = fx;
                    fabParams.y = fy;
                    fabParams.setTitle("Pavo touch map handle");
                    fab.setOnTouchListener(new View.OnTouchListener() {
                        private int activePointer = MotionEvent.INVALID_POINTER_ID;
                        private float downRawX;
                        private float downRawY;
                        private int startX;
                        private int startY;
                        private boolean moved;

                        @Override
                        public boolean onTouch(View v, MotionEvent e) {
                            switch (e.getActionMasked()) {
                                case MotionEvent.ACTION_DOWN:
                                    activePointer = e.getPointerId(0);
                                    downRawX = e.getRawX();
                                    downRawY = e.getRawY();
                                    startX = fabParams.x;
                                    startY = fabParams.y;
                                    moved = false;
                                    Haptics.tick(v);
                                    return true;
                                case MotionEvent.ACTION_MOVE: {
                                    if (activePointer == MotionEvent.INVALID_POINTER_ID) {
                                        return true;
                                    }
                                    int index = e.findPointerIndex(activePointer);
                                    if (index < 0) return true;
                                    float dx = e.getRawX() - downRawX;
                                    float dy = e.getRawY() - downRawY;
                                    if (Math.abs(dx) > Ui.dp(TouchMapService.this, 4)
                                            || Math.abs(dy) > Ui.dp(TouchMapService.this, 4)) {
                                        moved = true;
                                    }
                                    int[] bounds = screenSize();
                                    int maxX = Math.max(0, bounds[0] - size);
                                    int maxY = Math.max(0, bounds[1] - size);
                                    fabParams.x = Math.max(0, Math.min(maxX,
                                            Math.round(startX + dx)));
                                    fabParams.y = Math.max(0, Math.min(maxY,
                                            Math.round(startY + dy)));
                                    try {
                                        windowManager.updateViewLayout(fab, fabParams);
                                    } catch (Throwable ignored) {
                                    }
                                    return true;
                                }
                                case MotionEvent.ACTION_POINTER_UP:
                                    if (e.getPointerId(e.getActionIndex()) != activePointer) {
                                        return true;
                                    }
                                    // fall through to finish the active pointer
                                case MotionEvent.ACTION_UP:
                                case MotionEvent.ACTION_CANCEL: {
                                    int pointerIndex = e.getActionIndex();
                                    if (e.getActionMasked() == MotionEvent.ACTION_POINTER_UP
                                            && e.getPointerId(pointerIndex) != activePointer) {
                                        return true;
                                    }
                                    activePointer = MotionEvent.INVALID_POINTER_ID;
                                    if (e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                                        fabParams.x = startX;
                                        fabParams.y = startY;
                                        try {
                                            windowManager.updateViewLayout(fab, fabParams);
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                    store.saveFabPosition(fabParams.x, fabParams.y);
                                    if (!moved && e.getActionMasked() == MotionEvent.ACTION_UP) {
                                        Haptics.click(fab);
                                        toggleEditor();
                                    }
                                    return true;
                                }
                                default:
                                    return false;
                            }
                        }
                    });
                }
                if (fab != null && fabParams != null) {
                    int sx = store.fabX();
                    int sy = store.fabY();
                    if (sx != Integer.MIN_VALUE && sy != Integer.MIN_VALUE) {
                        int maxX = Math.max(0, width - size);
                        int maxY = Math.max(0, height - size);
                        int cx = Math.max(0, Math.min(maxX, sx));
                        int cy = Math.max(0, Math.min(maxY, sy));
                        if (cx != sx || cy != sy) {
                            store.saveFabPosition(cx, cy);
                        }
                        fabParams.x = cx;
                        fabParams.y = cy;
                    } else {
                        fabParams.x = Math.max(0, Math.min(Math.max(0, width - size),
                                fabParams.x));
                        fabParams.y = Math.max(0, Math.min(Math.max(0, height - size),
                                fabParams.y));
                    }
                    fabParams.width = size;
                    fabParams.height = size;
                    if (fabShown) {
                        try {
                            windowManager.updateViewLayout(fab, fabParams);
                        } catch (Throwable ignored) {
                        }
                    }
                }
                fab.setEditing(editorOpen);
                if (!fabShown) {
                    try {
                        windowManager.addView(fab, fabParams);
                        fabShown = true;
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    private void hideFab() {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (fab == null || !fabShown) return;
                try {
                    windowManager.removeView(fab);
                } catch (Throwable ignored) {
                }
                fabShown = false;
            }
        });
    }

    private void toggleEditor() {
        if (fabParams != null && fab != null) {
            store.saveFabPosition(fabParams.x, fabParams.y);
        }
        if (editorOpen) closeEditor();
        else openEditor();
    }

    private void openEditor() {
        if (editorOpen || destroyed || stopping || !Settings.canDrawOverlays(this)) return;
        String target = !activeTarget.isEmpty() ? activeTarget : store.target();
        if (target.isEmpty() || !store.isAppEnabled(target)) return;
        editorOpen = true;
        editorTarget = target;
        hideOverlay();
        hideFab();
        io.execute(new Runnable() {
            @Override
            public void run() {
                TouchMapManager.stop(TouchMapService.this);
                helperActive = false;
                helperTarget = "";
                lastStartAttempt = 0L;
                ControllerRemapManager.ensureInputDaemon(TouchMapService.this);
            }
        });
        mapEditor = new TouchMapOverlayEditor(this, target, appLabel(target), store,
                new TouchMapOverlayEditor.Listener() {
                    @Override
                    public void onClose() {
                        closeEditor();
                    }
                });
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.setTitle("Pavo touch map editor");
        try {
            windowManager.addView(mapEditor, lp);
        } catch (Throwable t) {
            mapEditor = null;
            editorOpen = false;
            editorTarget = "";
            return;
        }
        setNotification("Editing " + appLabel(target));
    }

    private void closeEditor() {
        if (!editorOpen) return;
        editorOpen = false;
        editorTarget = "";
        TouchMapOverlayEditor editor = mapEditor;
        mapEditor = null;
        if (editor != null) {
            editor.save(false);
            try {
                windowManager.removeView(editor);
            } catch (Throwable ignored) {
            }
            editor.releaseBackdrop();
        }
        if (fab != null) fab.setEditing(false);
        showFab();
        helperActive = false;
        helperTarget = "";
        lastStartAttempt = 0L;
        startFailures = 0;
        startBackoffMs = MIN_START_BACKOFF_MS;
        setNotification("Applying touch map…");
        schedule(0L);
    }

    private void discardEditor() {
        if (!editorOpen && mapEditor == null) return;
        editorOpen = false;
        editorTarget = "";
        main.post(new Runnable() {
            @Override
            public void run() {
                TouchMapOverlayEditor editor = mapEditor;
                mapEditor = null;
                if (editor != null) {
                    editor.save(false);
                    try {
                        windowManager.removeView(editor);
                    } catch (Throwable ignored) {
                    }
                    editor.releaseBackdrop();
                }
                if (fab != null && !destroyed) fab.setEditing(false);
                if (!destroyed && running && !stopping) showFab();
            }
        });
    }

    private void hideOverlay() {
        main.post(new Runnable() {
            @Override
            public void run() {
                TouchMapOverlayView view = overlay;
                overlay = null;
                lastOverlayKey = null;
                if (view == null) return;
                try {
                    windowManager.removeView(view);
                } catch (Throwable ignored) {
                }
                view.releaseBackdrop();
            }
        });
    }

    /** Main-thread view cleanup, safe to call from onDestroy and before stopSelf. */
    private void cleanupViewsMain() {
        TouchMapOverlayView view = overlay;
        overlay = null;
        lastOverlayKey = null;
        if (view != null) {
            try {
                windowManager.removeView(view);
            } catch (Throwable ignored) {
            }
            view.releaseBackdrop();
        }
        if (fab != null && fabShown) {
            try {
                windowManager.removeView(fab);
            } catch (Throwable ignored) {
            }
            fabShown = false;
        }
        TouchMapOverlayEditor editor = mapEditor;
        mapEditor = null;
        editorOpen = false;
        editorTarget = "";
        if (editor != null) {
            try {
                windowManager.removeView(editor);
            } catch (Throwable ignored) {
            }
            editor.releaseBackdrop();
        }
    }

    /** Worker-thread cleanup: controller daemon, remapper handoff and socket. */
    private void cleanupBlocking() {
        stopShortcutBridge();
        TouchMapManager.stop(this);
        helperActive = false;
        helperTarget = "";
        activeTarget = "";
        editorOpen = false;
        editorTarget = "";
        pausedForPerf = false;
        perfOpenAtStart = false;
        inactiveSince = 0L;
        unknownSince = 0L;
        lastStartAttempt = 0L;
        startFailures = 0;
        startBackoffMs = MIN_START_BACKOFF_MS;
        ControllerRemapManager.ensureInputDaemon(this);
    }

    private String appLabel(String pkg) {
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Throwable ignored) {
            return pkg == null ? "game" : pkg;
        }
    }

    private void setNotification(String text) {
        String next = text == null ? "" : text;
        synchronized (stateLock) {
            if (next.equals(notificationText)) return;
            notificationText = next;
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            try {
                nm.notify(NOTIFICATION_ID, notification(next));
            } catch (Throwable ignored) {
            }
        }
    }

    private Notification notification(String text) {
        Intent open = new Intent(this, TouchMapperActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 84, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, TouchMapService.class);
        stop.setAction(ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(this, 85, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return b.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(Loc.s(this, "Touch Mapper"))
                .setContentText(Loc.s(this, text))
                .setContentIntent(content)
                .addAction(0, "DISABLE", stopIntent)
                .setOngoing(true)
                .setShowWhen(false)
                .setPriority(Notification.PRIORITY_LOW)
                .build();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL,
                "Touch Mapper", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Maps the controller to on-screen touch controls");
        channel.setShowBadge(false);
        nm.createNotificationChannel(channel);
    }
}
