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
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.provider.Settings;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;

/**
 * Foreground service that owns the draggable performance overlay. It works above other
 * apps because it uses a TYPE_APPLICATION_OVERLAY window and SYSTEM_ALERT_WINDOW.
 *
 * The panel is rendered at a fixed base size and then scaled inside its window. This lets
 * the same view handle pinch-to-resize without rebuilding the metric rows.
 */
public final class PerfOverlayService extends Service implements PerfOverlayMenuView.Listener {
    static final String ACTION_STOP = "com.ben.pavo.action.STOP_PERF_OVERLAY";
    private static final String CHANNEL_ID = "aurora_performance";
    private static final int NOTIFICATION_ID = 4211;
    private static final int BASE_WIDTH_DP = 300;

    private static volatile PerfOverlayService instance;
    private static volatile boolean quiet;
    private static volatile boolean pendingMenuFromShortcut;
    private static volatile boolean pendingEditFromShortcut;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = newDaemonExecutor("PerfOverlayWorker");
    private final ExecutorService sampleWorker = newDaemonExecutor("PerfOverlaySampler");
    private boolean foregroundStarted;
    private boolean hideLaterScheduled;
    private boolean screenReceiverRegistered;
    private boolean detailUpdatePosted;
    private volatile boolean destroyed;
    private Prefs prefs;
    private android.content.Context uiContext;
    private PerfSampler sampler;
    private PowerManager powerManager;
    private WindowManager windowManager;

    private volatile FrameLayout container;
    private PerfOverlayView panel;
    private volatile WindowManager.LayoutParams params;
    private volatile boolean editMode;
    private boolean shiftedForPanel;
    private int panelHomeX;
    private int panelHomeY;
    private boolean mapperMode;
    private boolean mapperCheckInFlight;
    private int baseWidthPx;
    private int baseHeightPx;
    private float scale = 1f;
    /** The user's requested size, before the layout guards cap the view. */
    private float desiredScale = 1f;

    private volatile PerfOverlayMenuView menu;
    private WindowManager.LayoutParams menuParams;
    private boolean menuOnAccessibility;

    private volatile PerfDetailView detail;
    private WindowManager.LayoutParams detailParams;
    private boolean detailOnAccessibility;
    private volatile boolean detailOpen;
    private static volatile boolean pendingDetail;

    private PerfStats lastStats;
    private String sessionPkg;
    private String sessionCls;
    private String sessionLabel;
    private String sessionGame;
    private String sessionEmulator;
    private long sessionStartMs;
    private int sessionStartBattery = -1;
    private long sessionStartChargeUah = -1;
    private int fpsSamples;
    private long fpsSum;
    private int fpsMin = Integer.MAX_VALUE;
    private int fpsMax;
    private float peakPowerW;
    private final ArrayDeque<Integer> fpsHistory = new ArrayDeque<>();

    private PerfLogStore logStore;
    private PerfLogEntry currentLog;
    private long lastLogSaveMs;
    private long lastLogCleanupMs;

    private volatile boolean running;
    private volatile boolean hiddenForBuiltinApp;
    private boolean sampling;
    private volatile PerfStats lastSample;
    private static volatile PerfStats recentSample;
    private static volatile long recentSampleAtMs;
    private boolean awaitingFirstSample;
    private long awaitingFpsSinceMs;
    private int awaitingFpsSamples;
    private int touchSlop;
    /** Lower threshold for starting a drag, so the panel answers the first few px. */
    private float dragSlop;
    private int lastPushX = Integer.MIN_VALUE;
    private int lastPushY = Integer.MIN_VALUE;
    private int lastPushW = Integer.MIN_VALUE;
    private int lastPushH = Integer.MIN_VALUE;
    private int lastPushFlags = Integer.MIN_VALUE;
    private float lastPushAlpha = -1f;

    private float downRawX, downRawY;
    private int downX, downY;
    private boolean moved, pinching, longPressed, gestureLocked;
    private boolean overlayLocked, lockWarned;
    private long lastTapUpMs;
    private float lastTapUpX, lastTapUpY;
    private int tapCount;
    /** Two taps this close count as double/triple; the settle lets a third arrive. */
    private static final int TAP_WINDOW_MS = 420;
    private static final int TAP_SETTLE_MS = 440;

    /** Fires only if a second tap is not followed by a third. */
    private final Runnable tapAction = new Runnable() {
        @Override
        public void run() {
            tapCount = 0;
            toggleOverlayMode();
        }
    };
    private float pinchStartSpan, pinchStartScale;
    private int pinchCenterX, pinchCenterY;
    private boolean downOnResizeCorner, cornerResizing, scaleFromTopLeft;
    private float resizeStartDist, resizeStartScale;
    private int resizeAnchorX, resizeAnchorY;
    private boolean modeSwapping;
    private float targetScale;
    private boolean scaleTickerRunning;
    private boolean interacting;
    private boolean scaleSettleSave;

    private final Runnable longPress = new Runnable() {
        @Override
        public void run() {
            if (!running || menu != null || pinching || moved || longPressed) return;
            longPressed = true;
            tapCount = 0;
            main.removeCallbacks(tapAction);
            openMenu();
        }
    };

    private final Runnable scaleTicker = new Runnable() {
        @Override
        public void run() {
            if (!running || container == null) {
                scaleTickerRunning = false;
                return;
            }
            float diff = targetScale - scale;
            if (Math.abs(diff) < 0.0015f) {
                scale = targetScale;
                if (scaleFromTopLeft) {
                    applyScaleFromTopLeft(scale, resizeAnchorX, resizeAnchorY);
                } else {
                    applyScaleAt(scale, pinchCenterX, pinchCenterY);
                }
                scaleTickerRunning = false;
                scaleFromTopLeft = false;
                // Commit the detail level only once the gesture settles, so the
                // card scales smoothly instead of dropping rows mid-pinch.
                applyScaleGeometry(!cornerResizing);
                if (scaleSettleSave) {
                    scaleSettleSave = false;
                    saveGeometry();
                }
                return;
            }
            // Gentle approach so the card glides to the finger position instead
            // of snapping; 0.24 at 60 fps feels crisp and fluid.
            scale += diff * 0.24f;
            if (scaleFromTopLeft) {
                applyScaleFromTopLeft(scale, resizeAnchorX, resizeAnchorY);
            } else {
                applyScaleAt(scale, pinchCenterX, pinchCenterY);
            }
            main.postDelayed(this, 16);
        }
    };

    /**
     * Mapper-mode polling is deliberately independent of the metric refresh and
     * the burn-in quiet window.  Closing a game with the system back gesture must
     * return the overlay to touch mode even when stats redraws are paused.
     */
    private final Runnable mapperTick = new Runnable() {
        @Override
        public void run() {
            if (!running || destroyed) return;
            if (powerManager != null && !powerManager.isInteractive()) {
                main.postDelayed(this, 3000L);
                return;
            }
            if (menu != null || detailOpen || detail != null || hiddenForBuiltinApp) {
                main.postDelayed(this, 1500L);
                return;
            }
            syncMapperMode();
            main.postDelayed(this, 1500L);
        }
    };

    private static ExecutorService newDaemonExecutor(final String name) {
        return Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, name);
                t.setDaemon(true);
                return t;
            }
        });
    }

    private boolean submit(ExecutorService executor, Runnable task) {
        if (destroyed || executor == null || executor.isShutdown()) return false;
        try {
            executor.execute(task);
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }

    private static void clearPendingShortcutFlags() {
        pendingMenuFromShortcut = false;
        pendingEditFromShortcut = false;
        pendingDetail = false;
    }

    private void ensureForeground(Intent intent) {
        boolean need = intent != null ? ServiceNotifications.needsForeground(intent)
                : !ServiceNotifications.hosted();
        if (!need) return;
        // Re-issue startForeground() even when this instance was already in the
        // foreground before: a later startForegroundService() (for example when
        // accessibility disconnects) requires a fresh call in its contract window.
        try {
            startForeground(NOTIFICATION_ID, buildNotification());
            foregroundStarted = true;
        } catch (Throwable ignored) {
        }
        if (!hideLaterScheduled) {
            hideLaterScheduled = true;
            ServiceNotifications.hideLater(this, NOTIFICATION_ID);
        }
    }

    private Rect currentWindowBounds() {
        Rect r = new Rect();
        if (windowManager != null) {
            try {
                r.set(windowManager.getCurrentWindowMetrics().getBounds());
            } catch (Throwable ignored) {
            }
        }
        if (r.width() <= 0 || r.height() <= 0) {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            r.set(0, 0, Math.max(1, dm.widthPixels), Math.max(1, dm.heightPixels));
        }
        return r;
    }

    /** Safe insets for the current window orientation: left, top, right, bottom. */
    private int[] safeInsetsPx() {
        int[] out = new int[4];
        if (windowManager != null) {
            try {
                WindowInsets insets = windowManager.getCurrentWindowMetrics().getWindowInsets();
                android.graphics.Insets i = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                out[0] = Math.max(0, i.left);
                out[1] = Math.max(0, i.top);
                out[2] = Math.max(0, i.right);
                out[3] = Math.max(0, i.bottom);
                return out;
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private boolean pushWindowLayout(boolean force) {
        if (destroyed || container == null || params == null || windowManager == null) return false;
        if (!force && params.x == lastPushX && params.y == lastPushY
                && params.width == lastPushW && params.height == lastPushH
                && params.flags == lastPushFlags && params.alpha == lastPushAlpha) {
            return false;
        }
        try {
            windowManager.updateViewLayout(container, params);
            lastPushX = params.x;
            lastPushY = params.y;
            lastPushW = params.width;
            lastPushH = params.height;
            lastPushFlags = params.flags;
            lastPushAlpha = params.alpha;
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void resetPushedLayout() {
        lastPushX = Integer.MIN_VALUE;
        lastPushY = Integer.MIN_VALUE;
        lastPushW = Integer.MIN_VALUE;
        lastPushH = Integer.MIN_VALUE;
        lastPushFlags = Integer.MIN_VALUE;
        lastPushAlpha = -1f;
    }

    private void endSessionForScreenOff() {
        if (currentLog != null || sessionStartMs > 0L || sessionPkg != null) {
            finalizeCurrentLog();
            resetSessionState();
        }
    }

    private void resetSessionState() {
        sessionPkg = null;
        sessionCls = null;
        sessionLabel = null;
        sessionGame = null;
        sessionEmulator = null;
        sessionStartMs = 0L;
        sessionStartBattery = -1;
        sessionStartChargeUah = -1L;
        fpsSamples = 0;
        fpsSum = 0L;
        fpsMin = Integer.MAX_VALUE;
        fpsMax = 0;
        peakPowerW = 0f;
        fpsHistory.clear();
    }

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        endSessionForScreenOff();
                        clearOverlayDim();
                        pauseLoopsForHidden();
                        if (panel != null) {
                            panel.animate().cancel();
                            panel.setTranslationX(0f);
                            panel.setTranslationY(0f);
                        }
                    }
                });
            } else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        resumeLoopsIfActive();
                    }
                });
            }
        }
    };

    /** True while one of Pavo's own activities is the resumed foreground UI. */
    private boolean ownAppForeground() {
        if (MainActivity.isResumedVisible()) return true;
        if (PavoA11yService.isConnected()) {
            String fg = PavoA11yService.foregroundPackage();
            if (fg != null) return fg.equals(getPackageName());
        }
        String cached = ForegroundApp.read(this);
        return cached != null && cached.equals(getPackageName());
    }

    private final Runnable detailUpdateRunnable = new Runnable() {
        @Override
        public void run() {
            detailUpdatePosted = false;
            if (destroyed || !running || !detailOpen || detail == null) return;
            detail.update(buildDetail());
        }
    };

    private void scheduleDetailUpdate() {
        if (destroyed || !running || !detailOpen || detail == null) return;
        if (detailUpdatePosted) return;
        detailUpdatePosted = true;
        main.post(detailUpdateRunnable);
    }

    private final Runnable sampleTick = new Runnable() {
        @Override
        public void run() {
            if (!running || destroyed || quiet) return;
            if (interacting) {
                // Dragging and pinching must not compete with a root dump.
                main.postDelayed(this, prefs.perfRefreshMs());
                return;
            }
            cleanupOldLogsIfDue();
            if (powerManager != null && !powerManager.isInteractive()) {
                endSessionForScreenOff();
                main.postDelayed(this, Math.max(1000, prefs.perfRefreshMs()));
                return;
            }
            if (hiddenForBuiltinApp || container == null
                    || (container.getVisibility() != View.VISIBLE
                        && !awaitingFirstSample)) {
                // Do not burn CPU (and PServer dumps) while our own UI hides the HUD.
                main.postDelayed(this, Math.max(1500, prefs.perfRefreshMs()));
                return;
            }
            if (!sampling) {
                sampling = true;
                // The FPS path spawns a PServer dump of SurfaceFlinger every
                // sample. On our own launcher there is no game to measure, so
                // skip it: that dump was the main idle cost on the home screen.
                final boolean ownApp = ownAppForeground();
                final boolean wantFps = !ownApp && (prefs.perfFps() || prefs.perfFpsGraph()
                        || detailOpen || detail != null || prefs.perfLogging());
                boolean submitted = submit(sampleWorker, new Runnable() {
                    @Override
                    public void run() {
                        PerfStats stats = null;
                        try {
                            stats = sampler.sample(PerfOverlayService.this, wantFps);
                            if (stats != null && ownApp) {
                                stats.targetPkg = getPackageName();
                                stats.targetCls = "";
                            }
                        } catch (Throwable t) {
                            android.util.Log.w("AuroraPerf", "sample failed", t);
                        } finally {
                            final PerfStats result = stats;
                            main.post(new Runnable() {
                                @Override
                                public void run() {
                                    // Always clear the in-flight guard, even
                                    // when the sample failed or the service
                                    // was destroyed while working.
                                    sampling = false;
                                    if (destroyed || !running) return;
                                    if (result == null) return;
                                    lastSample = result;
                                    if (sampleReadyForDisplay(result)) {
                                        recentSample = result;
                                        recentSampleAtMs = SystemClock.uptimeMillis();
                                    }
                                    updateSession(result);
                                    boolean awaiting = awaitingFirstSample;
                                    boolean ownAppNow = ownAppForeground();
                                    boolean ready = true;
                                    if (awaiting) {
                                        if (ownAppNow) {
                                            awaitingFpsSinceMs = 0L;
                                            awaitingFpsSamples = 0;
                                            ready = false;
                                        } else {
                                            long now = SystemClock.uptimeMillis();
                                            if (awaitingFpsSinceMs <= 0L) {
                                                awaitingFpsSinceMs = now;
                                            }
                                            boolean fpsWanted = prefs != null
                                                    && prefs.perfFps();
                                            boolean graphWanted = fpsWanted
                                                    && prefs.perfFpsGraph();
                                            if (fpsWanted && result.fpsValid) {
                                                awaitingFpsSamples++;
                                            } else if (fpsWanted) {
                                                awaitingFpsSamples = 0;
                                            }
                                            ready = !fpsWanted
                                                    || (result.fpsValid
                                                        && (!graphWanted
                                                            || awaitingFpsSamples >= 2))
                                                    || now - awaitingFpsSinceMs >= 3500L;
                                        }
                                    }
                                    if (!destroyed && running && panel != null
                                            && container != null
                                            && !hiddenForBuiltinApp
                                            && !(awaiting && ownAppNow)
                                            && (container.getVisibility() == View.VISIBLE
                                                || awaiting)
                                            && !interacting && menu == null) {
                                        if (awaiting) {
                                            // Feed the hidden panel so its short
                                            // history is ready before the first
                                            // visible frame.
                                            panel.update(result);
                                            if (ready) {
                                                measurePanel();
                                                applyScaleGeometry(true);
                                                awaitingFirstSample = false;
                                                awaitingFpsSinceMs = 0L;
                                                awaitingFpsSamples = 0;
                                                container.setVisibility(View.VISIBLE);
                                                applyCardTouchability();
                                            } else {
                                                // FPS is collected by a two-tick PServer
                                                // script; poll quickly so the first frame
                                                // appears complete instead of half-filled.
                                                main.removeCallbacks(sampleTick);
                                                main.postDelayed(sampleTick, 180L);
                                            }
                                        } else {
                                            panel.update(result);
                                            if (panel.consumeContentSizeChanged()) {
                                                measurePanel();
                                                applyScaleGeometry(true);
                                            }
                                        }
                                    }
                                    if (detailOpen && detail != null) {
                                        scheduleDetailUpdate();
                                    }
                                }
                            });
                        }
                    }
                });
                if (!submitted) sampling = false;
            }
            if (running && !destroyed) main.postDelayed(this, prefs.perfRefreshMs());
        }
    };

    static void start(Context c) {
        if (c == null) return;
        if (!Settings.canDrawOverlays(c)) {
            clearPendingShortcutFlags();
            return;
        }
        Intent i = new Intent(c, PerfOverlayService.class);
        try {
            ServiceNotifications.start(c, i);
        } catch (Throwable t) {
            clearPendingShortcutFlags();
        }
    }

    static void stop(Context c) {
        clearPendingShortcutFlags();
        SHORTCUT_HANDLER.removeCallbacks(shortcutToggle);
        if (c == null) return;
        try {
            c.stopService(new Intent(c, PerfOverlayService.class));
        } catch (Throwable ignored) {
        }
    }

    static void refreshIfRunning() {
        final PerfOverlayService s = instance;
        if (s != null && !s.destroyed) {
            s.main.post(new Runnable() {
                @Override
                public void run() {
                    if (!s.destroyed) s.applyPrefs();
                }
            });
        }
    }

    static boolean isRunning() {
        return instance != null;
    }

    /** Latest smoothed CPU usage from the overlay sampler, or -1 when unavailable. */
    static float latestCpuPercent() {
        PerfOverlayService s = instance;
        if (s == null) return -1f;
        PerfStats st = s.lastSample;
        return st != null && st.cpuUsageKnown ? st.cpuUsage : -1f;
    }

    /** Freeze overlay redraws while the launcher is giving the system pixel shifter a quiet window. */
    static void setQuiet(boolean value) {
        quiet = value;
        final PerfOverlayService s = instance;
        if (s == null || s.destroyed) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.destroyed) return;
                s.main.removeCallbacks(s.sampleTick);
                if (!quiet && s.running && !s.hiddenForBuiltinApp) {
                    if (!s.main.hasCallbacks(s.sampleTick)) s.main.post(s.sampleTick);
                    if (!s.main.hasCallbacks(s.mapperTick)) s.main.post(s.mapperTick);
                    if (!s.main.hasCallbacks(s.burnInTick)) {
                        s.main.postDelayed(s.burnInTick, 60000L);
                    }
                    if (!s.main.hasCallbacks(s.dimTick)) s.scheduleOverlayDim();
                }
            }
        });
    }

    static boolean isMenuOpen() {
        PerfOverlayService s = instance;
        return s != null && s.menu != null;
    }

    static boolean isDetailOpen() {
        PerfOverlayService s = instance;
        return s != null && (s.detailOpen || s.detail != null);
    }

    /** Any modal performance surface that must swallow controller input. */
    static boolean isInputModal() {
        PerfOverlayService s = instance;
        return s != null && (s.menu != null || s.detailOpen
                || s.detail != null || s.editMode);
    }

    /** Route raw controller buttons to the open overlay control menu. */
    static void handleMenuDirection(final int dir) {
        final PerfOverlayService s = instance;
        if (s == null || s.destroyed) return;
        if (s.menu == null && !s.detailOpen) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.destroyed) return;
                if (s.menu != null) s.menu.handleControllerDirection(dir);
                else if (s.detail != null) {
                    s.detail.handleControllerKey(dir < 0 ? "BTN_DPAD_UP" : "BTN_DPAD_DOWN",
                            false);
                }
            }
        });
    }

    static boolean handleMenuControllerKey(String key, boolean down, boolean up,
                                           boolean repeat) {
        final PerfOverlayService s = instance;
        if (s == null || s.destroyed) return false;
        if (s.menu == null && !s.detailOpen) return false;
        boolean nav = "BTN_DPAD_UP".equals(key) || "BTN_DPAD_DOWN".equals(key)
                || "BTN_DPAD_LEFT".equals(key) || "BTN_DPAD_RIGHT".equals(key)
                || "KEY_UP".equals(key) || "KEY_DOWN".equals(key)
                || "KEY_LEFT".equals(key) || "KEY_RIGHT".equals(key);
        boolean select = "BTN_SOUTH".equals(key) || "BTN_GAMEPAD".equals(key)
                || "KEY_ENTER".equals(key);
        boolean back = "BTN_EAST".equals(key) || "KEY_BACK".equals(key);
        if (!nav && !select && !back) return false;
        if (down || repeat) {
            if (repeat && (select || back)) return true;
            final String raw = key;
            final boolean isRepeat = repeat;
            s.main.post(new Runnable() {
                @Override
                public void run() {
                    if (s.destroyed) return;
                    if (s.menu != null) s.menu.handleControllerKey(raw, isRepeat);
                    else if (s.detailOpen && s.detail != null) {
                        s.detail.handleControllerKey(raw, isRepeat);
                    }
                }
            });
        }
        return true;
    }

    static void resetPosition() {
        final PerfOverlayService s = instance;
        if (s == null || s.destroyed) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.destroyed || s.params == null) return;
                if (s.overlayLocked) {
                    Haptics.longPress(s.container);
                    LToast.makeText(s, "Performance overlay is locked",
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                s.params.x = -1;
                s.params.y = -1;
                s.clampPosition(false);
            }
        });
    }

    /** True while the floating panel is actually on screen. */
    static boolean isPanelVisible() {
        PerfOverlayService s = instance;
        return s != null && s.container != null
                && s.container.getVisibility() == View.VISIBLE;
    }

    /** True when the service is not running yet, or its panel is visible. */
    static boolean showsPanel() {
        PerfOverlayService s = instance;
        return s == null || s.hiddenForBuiltinApp
                || (s.container != null
                    && (s.container.getVisibility() == View.VISIBLE
                        || s.awaitingFirstSample));
    }

    private static final android.os.Handler SHORTCUT_HANDLER =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private static final long SHORTCUT_DOUBLE_MS = 300L;
    private static long lastShortcutTapAt;
    private static Context shortcutContext;

    private static final Runnable shortcutToggle = new Runnable() {
        @Override
        public void run() {
            final Context c = shortcutContext;
            if (c == null) return;
            PerfOverlayService s = instance;
            Prefs prefs = new Prefs(c);
            if (!prefs.perfOverlay()) {
                // The shortcut hide stores the overlay as off so an update or
                // restart keeps it hidden. The next press brings it back.
                Haptics.click(c);
                prefs.setPerfOverlay(true);
                start(c);
                if (s != null) {
                    s.main.post(new Runnable() {
                        @Override
                        public void run() {
                            s.ensureOverlayShown();
                        }
                    });
                }
                return;
            }
            if (s == null) {
                Haptics.click(c);
                start(c);
                return;
            }
            s.main.post(new Runnable() {
                @Override
                public void run() {
                    s.toggleOverlayPanel();
                }
            });
        }
    };

    /**
     * One short press shows or hides the overlay; a second press within the
     * window switches between the panel and the strip instead. Detection lives
     * here so every input source (daemon, accessibility, mapper) behaves the same.
     */
    static void toggleOverlayFromShortcut(Context c) {
        if (c == null) return;
        final Context app = c.getApplicationContext();
        long now = SystemClock.uptimeMillis();
        boolean doubled = now - lastShortcutTapAt <= SHORTCUT_DOUBLE_MS;
        lastShortcutTapAt = doubled ? 0L : now;
        SHORTCUT_HANDLER.removeCallbacks(shortcutToggle);
        if (doubled) {
            Haptics.click(app);
            toggleModeFromShortcut(app);
            return;
        }
        shortcutContext = app;
        SHORTCUT_HANDLER.postDelayed(shortcutToggle, SHORTCUT_DOUBLE_MS);
    }

    static void flushCurrentSession() {
        final PerfOverlayService s = instance;
        if (s == null || s.destroyed) return;
        Runnable r = new Runnable() {
            @Override
            public void run() {
                if (s.destroyed) return;
                // Persist a snapshot for the log list without ending the live
                // session, so opening Perf Log does not split it in two.
                s.persistCurrentLog(false);
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else s.main.post(r);
    }

    static void showDetailFromShortcut(Context c) {
        final PerfOverlayService s = instance;
        if (s == null) {
            if (!Settings.canDrawOverlays(c)) {
                LToast.makeText(c, "Display over other apps permission is required",
                        Toast.LENGTH_LONG).show();
                return;
            }
            new Prefs(c).setPerfOverlay(true);
            pendingDetail = true;
            start(c);
            return;
        }
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.destroyed) return;
                s.prefs.setPerfOverlay(true);
                s.openDetail();
            }
        });
    }

    static void enterEditModeFromShortcut(Context c) {
        if (c == null) return;
        final PerfOverlayService s = instance;
        if (s == null) {
            Haptics.longPress(c);
            new Prefs(c).setPerfOverlay(true);
            pendingEditFromShortcut = true;
            start(c);
            return;
        }
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.destroyed) return;
                s.prefs.setPerfOverlay(true);
                s.enterEditMode();
            }
        });
    }

    static void showMenuFromShortcut(Context c) {
        final PerfOverlayService s = instance;
        if (s == null) {
            Haptics.longPress(c);
            new Prefs(c).setPerfOverlay(true);
            pendingMenuFromShortcut = true;
            start(c);
            return;
        }
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.destroyed) return;
                if (s.menu != null) {
                    // Menu is open. A long press closes both surfaces, unless the
                    // performance panel was already hidden.
                    boolean panelVisible = s.container != null
                            && s.container.getVisibility() == View.VISIBLE;
                    s.closeMenu();
                    if (panelVisible) s.hideOverlayPanel();
                } else {
                    s.ensureOverlayShown();
                    s.openMenu();
                }
            }
        });
    }

    private void toggleOverlayPanel() {
        if (container == null) {
            // The service can be restarted by the system without its window
            // (for example after the launcher process was killed). Rebuild it
            // so the controller shortcut still opens the panel.
            addOverlay();
            if (container == null) return;
            if (!running) {
                running = true;
                resumeLoopsIfActive();
            }
            ensureOverlayShown();
            return;
        }
        if (menu != null) {
            // While the popup is open a short press only dismisses the popup.
            closeMenu();
            return;
        }
        boolean visible = container.getVisibility() == View.VISIBLE;
        if (visible) hideOverlayPanel();
        else showOverlayPanel();
    }

    private void showOverlayPanel() {
        if (container == null) return;
        prefs.setPerfOverlay(true);
        hiddenForBuiltinApp = false;
        Haptics.key(container);
        refreshPanelFromLastSample();
        resumeLoopsIfActive();
    }

    private void hideOverlayPanel() {
        if (container == null) return;
        hiddenForBuiltinApp = false;
        if (editMode) exitEditMode();
        Haptics.key(container);
        setOverlayTouchable(false);
        clearOverlayDim();
        container.setVisibility(View.INVISIBLE);
        // Remember the hidden state so a process restart or app update does
        // not bring the overlay back; the shortcut/settings can re-enable it.
        prefs.setPerfOverlay(false);
        if (menu != null) closeMenu();
        if (detail != null) closeDetail();
        stopSelf();
    }

    private void toggleOverlayLock() {
        overlayLocked = !overlayLocked;
        prefs.setPerfOverlayLocked(overlayLocked);
        if (panel != null) panel.setLocked(overlayLocked);
        if (menu != null) menu.setOverlayLocked(overlayLocked);
        if (overlayLocked) saveGeometry();
        Haptics.longPress(container);
        LToast.makeText(this, overlayLocked
                ? "Performance overlay locked"
                : "Performance overlay unlocked", Toast.LENGTH_SHORT).show();
    }

    /** Controller shortcut (double press) swaps panel and strip. */
    static void toggleModeFromShortcut(Context c) {
        final PerfOverlayService s = instance;
        Prefs prefs = new Prefs(c);
        if (s == null || !prefs.perfOverlay()) {
            Haptics.click(c);
            prefs.setPerfOverlay(true);
            prefs.setPerfOverlayHorizontal(!prefs.perfOverlayHorizontal());
            start(c);
            if (s != null) {
                s.main.post(new Runnable() {
                    @Override
                    public void run() {
                        s.ensureOverlayShown();
                    }
                });
            }
            return;
        }
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.destroyed) return;
                s.toggleOverlayMode();
            }
        });
    }

    private static final String[] PRESET_CYCLE = {
            PerfProfiles.SMALL, PerfProfiles.MEDIUM, PerfProfiles.LARGE,
            PerfProfiles.STOCK, "CUSTOM"
    };

    /** Tapping the title walks through the tuner presets and applies each one. */
    private void cyclePreset() {
        boolean submitted = submit(worker, new Runnable() {
            @Override
            public void run() {
                if (destroyed || !running) return;
                final Context app = getApplicationContext();
                final Prefs p = new Prefs(app);
                if (p.autoPerfEnabled() || AutoPerfService.isRunning()) {
                    postToast(Loc.s(app, "Auto mode is active"));
                    return;
                }
                if (ExternalTuner.ownsClocks(app)) {
                    postToast(Loc.s(app, "Another app is controlling performance"));
                    return;
                }
                final TuneStore store = new TuneStore(app);
                TuneConfig current = store.global();
                String profile = current == null || current.profile == null
                        || current.profile.isEmpty()
                        ? PerfProfiles.CUSTOM
                        : current.profile.toUpperCase(java.util.Locale.US);
                int index = PRESET_CYCLE.length - 1;
                for (int i = 0; i < PRESET_CYCLE.length; i++) {
                    if (PRESET_CYCLE[i].equals(profile)) {
                        index = i;
                        break;
                    }
                }
                // Remember a hand-tuned setup before walking away from it.
                if (PerfProfiles.CUSTOM.equals(profile) && current != null
                        && current.isUsable()) {
                    store.setCustom(current);
                }
                final String next = PRESET_CYCLE[(index + 1) % PRESET_CYCLE.length];

                PerfTuner.State state = PerfTuner.readState(app);
                if (state == null) {
                    postToast(Loc.s(app, "Presets need PServer"));
                    return;
                }

                if (PerfProfiles.STOCK.equals(next)) {
                    // STOCK hands CPU/GPU/governors back to the system. Save the
                    // system defaults atomically, then let TuneControl release
                    // clocks through the coordinated owner path.
                    if (p.autoPerfEnabled() || AutoPerfService.isRunning()) {
                        postToast(Loc.s(app, "Auto mode is active"));
                        return;
                    }
                    if (ExternalTuner.ownsClocks(app)) {
                        postToast(Loc.s(app, "Another app is controlling performance"));
                        return;
                    }
                    TuneConfig old = store.global();
                    TuneConfig stock = TuneConfig.systemDefaults(state,
                            old != null ? old.fanMode : p.fanAppMode(),
                            old != null ? old.fanPct : p.fanManualPercent(),
                            old != null ? old.performanceMode : 0,
                            PerfProfiles.STOCK);
                    if (old != null) stock.fanSpeed = old.fanSpeed;
                    stock.profile = PerfProfiles.STOCK;
                    if (!stock.normalizeForState(state) || !stock.isUsable()) {
                        postToast(Loc.s(app, "Could not apply the preset"));
                        return;
                    }
                    if (!store.saveContextConfig(null, PerfProfiles.STOCK, stock)) {
                        postToast(Loc.s(app, "Could not apply the preset"));
                        return;
                    }
                    p.setPerfHoldEnabled(false);
                    p.clearTuneTargets();
                    TuneControl.reconcile(app);
                    postPresetApplied(next);
                    return;
                }

                if (p.autoPerfEnabled() || AutoPerfService.isRunning()) {
                    postToast(Loc.s(app, "Auto mode is active"));
                    return;
                }
                if (ExternalTuner.ownsClocks(app)) {
                    postToast(Loc.s(app, "Another app is controlling performance"));
                    return;
                }

                TuneConfig config;
                if (PerfProfiles.CUSTOM.equals(next)) {
                    TuneConfig custom = store.custom();
                    if (custom == null) custom = current;
                    if (custom == null) custom = TuneConfig.fromState(state);
                    config = custom.copy();
                    config.profile = PerfProfiles.CUSTOM;
                } else {
                    TuneConfig presetConfig = store.preset(next);
                    if (presetConfig != null && presetConfig.isUsable()) {
                        config = presetConfig.copy();
                        config.profile = next;
                    } else {
                        PerfProfiles.Spec spec = PerfProfiles.get(next, state);
                        if (spec == null) {
                            postToast(Loc.s(app, "Presets need PServer"));
                            return;
                        }
                        config = current != null
                                ? current.copy() : TuneConfig.fromState(state);
                        config.p0Max = spec.p0Max;
                        config.p0Min = spec.p0Min;
                        config.p0Gov = spec.p0Gov;
                        config.p6Max = spec.p6Max;
                        config.p6Min = spec.p6Min;
                        config.p6Gov = spec.p6Gov;
                        config.gpuMax = spec.gpuMax;
                        config.gpuMin = spec.gpuMin;
                        config.performanceMode = spec.performanceMode;
                        config.profile = next;
                    }
                }
                if (!config.normalizeForState(state) || !config.isUsable()) {
                    postToast(Loc.s(app, "Could not apply the preset"));
                    return;
                }
                // Apply through the coordinator so Auto/external ownership is
                // checked again under the clock lock.
                boolean applied = TuneControl.applyOnce(app, config);
                if (!applied) {
                    boolean auto = p.autoPerfEnabled() || AutoPerfService.isRunning();
                    boolean external = ExternalTuner.ownsClocks(app);
                    postToast(Loc.s(app, auto ? "Auto mode is active"
                            : external ? "Another app is controlling performance"
                            : "Presets need PServer"));
                    return;
                }
                if (!store.saveContextConfig(null, next, config)) {
                    postToast(Loc.s(app, "Could not apply the preset"));
                    return;
                }

                // Applying a preset from the overlay is an explicit opt-in to
                // the background hold, like Quick Controls.
                p.setTunerServicesEnabled(true);
                p.setPerfHoldEnabled(true);
                p.setTuneTargets(config.p0Max, config.p0Min, config.p0Gov,
                        config.p6Max, config.p6Min, config.p6Gov,
                        config.gpuMax, config.gpuMin);
                p.setHoldMode(PerfTuner.currentMode(app));
                TuneControl.reconcile(app);
                postPresetApplied(next);
            }
        });
        if (!submitted && container != null) {
            LToast.makeText(this, Loc.s(this, "Presets need PServer"),
                    Toast.LENGTH_SHORT).show();
        }
    }

    private void postPresetApplied(final String profile) {
        final String text = String.format(Loc.displayLocale(this),
                Loc.s(this, "%s applied"), Loc.s(this, profile));
        main.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) return;
                if (container != null) Haptics.key(container);
                if (panel != null) panel.invalidatePreset();
                // LToast coalesces rapid taps into the final message.
                LToast.makeText(PerfOverlayService.this, text, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void postToast(final String text) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) return;
                LToast.makeText(PerfOverlayService.this, text, Toast.LENGTH_SHORT).show();
            }
        });
    }

    /** Double tap swaps between the vertical panel and the horizontal strip. */
    private void toggleOverlayMode() {
        boolean horizontal = !prefs.perfOverlayHorizontal();
        prefs.setPerfOverlayHorizontal(horizontal);
        Haptics.longPress(container);
        LToast.makeText(this, horizontal ? "Strip overlay" : "Panel overlay",
                Toast.LENGTH_SHORT).show();
        applyPrefs();
    }

    private void ensureOverlayShown() {
        if (container == null) return;
        prefs.setPerfOverlay(true);
        hiddenForBuiltinApp = false;
        refreshPanelFromLastSample();
        resumeLoopsIfActive();
    }

    static boolean isEditMode() {
        PerfOverlayService s = instance;
        return s != null && s.editMode;
    }

    private void notifyModalHost() {
        PavoInputService.notifyPerfModalChanged(this);
        TouchMapService.notifyModalOverlayChanged();
    }

    private void enterEditMode() {
        if (destroyed || !running || container == null || panel == null) return;
        if (!mapperMode) {
            editMode = false;
            applyCardTouchability();
            return;
        }
        if (menu != null) closeMenu();
        if (overlayLocked) {
            // Entering placement editing unlocks the panel automatically.
            overlayLocked = false;
            prefs.setPerfOverlayLocked(false);
            panel.setLocked(false);
        }
        clearOverlayDim();
        editMode = true;
        container.setVisibility(View.VISIBLE);
        panel.setEditMode(true, new Runnable() {
            @Override
            public void run() {
                exitEditMode();
            }
        });
        measurePanel();
        applyScaleGeometry(false);
        applyCardTouchability();
        Haptics.longPress(container);
        notifyModalHost();
    }

    private void exitEditMode() {
        if (!editMode) return;
        editMode = false;
        if (panel != null) {
            panel.setEditMode(false, null);
            measurePanel();
            applyScaleGeometry(false);
        }
        applyCardTouchability();
        saveGeometry();
        restartOverlayDimIfIdle();
        Haptics.key(container);
        notifyModalHost();
    }

    private void syncMapperMode() {
        if (mapperCheckInFlight || destroyed) return;
        mapperCheckInFlight = true;
        boolean submitted = submit(worker, new Runnable() {
            @Override
            public void run() {
                boolean enabled = false;
                try {
                    // Only ask PServer/ForegroundApp when Touch Mapper actually
                    // has enabled apps; otherwise this poll stays permission/base-free.
                    TouchMapStore store = new TouchMapStore(PerfOverlayService.this);
                    boolean configured = store.enabled();
                    if (configured) {
                        // Use the cached foreground package first; querying the
                        // accessibility root window every poll is expensive binder work.
                        String foreground = PavoA11yService.foregroundPackage();
                        if (foreground == null) {
                            ForegroundApp.request(PerfOverlayService.this);
                        }
                        enabled = TouchMapService.isMapperEnabledForForeground(
                                PerfOverlayService.this);
                    }
                } catch (Throwable ignored) {
                }
                final boolean now = enabled;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        mapperCheckInFlight = false;
                        if (!running || destroyed) return;
                        applyMapperMode(now);
                    }
                });
            }
        });
        if (!submitted) mapperCheckInFlight = false;
    }

    private void applyMapperMode(boolean now) {
        if (destroyed) return;
        // While a modal card is open the focused package is Aurora, not the
        // game behind it. Keep the panel's mapper state stable until it closes.
        if (menu != null || detailOpen || detail != null) return;
        if (now == mapperMode) return;
        mapperMode = now;
        if (mapperMode) clearOverlayDim();
        if (!mapperMode && editMode) {
            exitEditMode();
        } else {
            applyCardTouchability();
        }
    }

    private void applyCardTouchability() {
        if (container == null || params == null) return;
        params.alpha = 1f;
        boolean touchable = inputTouchableRequest && (editMode || !mapperMode)
                && menu == null && detail == null && !hiddenForBuiltinApp
                && container.getVisibility() == View.VISIBLE;
        if (touchable) {
            params.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        } else {
            params.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        }
        pushWindowLayout(false);
    }

    static boolean isOverlayPanelVisible() {
        PerfOverlayService s = instance;
        return s != null && s.container != null
                && s.container.getVisibility() == View.VISIBLE;
    }

    static boolean hasAnyOverlayVisible() {
        PerfOverlayService s = instance;
        return s != null && ((s.container != null
                && (s.container.getVisibility() == View.VISIBLE
                    || s.awaitingFirstSample))
                || s.menu != null || s.detail != null);
    }

    /** Close every performance overlay surface before an inbuilt app shows. */
    static void hideForApp() {
        final PerfOverlayService s = instance;
        if (s == null || s.destroyed) return;
        // Remember that the overlay is only hidden for a built-in app's own
        // screen, so Overlay & Drawer reads it as enabled rather than OFF.
        s.hiddenForBuiltinApp = true;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.destroyed) return;
                s.pauseLoopsForHidden();
                if (s.menu != null) s.closeMenu();
                if (s.detail != null) s.closeDetail();
                if (s.container != null) {
                    if (s.editMode) s.exitEditMode();
                    s.container.setVisibility(View.INVISIBLE);
                    s.applyCardTouchability();
                }
                s.clearOverlayDim();
                s.endSessionForScreenOff();
            }
        });
    }

    static void setOverlayVisible(final boolean visible) {
        final PerfOverlayService s = instance;
        if (s == null || s.destroyed) return;
        if (visible) s.hiddenForBuiltinApp = false;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.destroyed) return;
                if (visible) s.hiddenForBuiltinApp = false;
                if (s.container != null) {
                    if (!visible && s.editMode) s.exitEditMode();
                    if (!visible) s.container.setVisibility(View.INVISIBLE);
                }
                if (visible) {
                    s.refreshPanelFromLastSample();
                    s.resumeLoopsIfActive();
                } else {
                    s.applyCardTouchability();
                    s.pauseLoopsForHidden();
                    s.clearOverlayDim();
                    s.endSessionForScreenOff();
                }
            }
        });
    }

    /**
     * Slide the panel out of the quick controls card's way while that menu is
     * open, then put it back where the user had it.
     */
    static void shiftForQuickPanel(final boolean open, final int reservedPx) {
        final PerfOverlayService s = instance;
        if (s == null || s.destroyed) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.destroyed || s.container == null || s.params == null) return;
                float density = s.getResources().getDisplayMetrics().density;
                Rect bounds = s.currentWindowBounds();
                int[] insets = s.safeInsetsPx();
                int limit = bounds.width() - insets[2] - reservedPx
                        - Math.round(8 * density);
                if (open) {
                    if (s.shiftedForPanel) return;
                    if (s.params.x + s.params.width <= limit) return;
                    s.panelHomeX = s.params.x;
                    s.panelHomeY = s.params.y;
                    s.shiftedForPanel = true;
                    s.params.x = Math.max(insets[0], limit - s.params.width);
                    s.pushWindowLayout(false);
                } else if (s.shiftedForPanel) {
                    s.shiftedForPanel = false;
                    s.params.x = s.panelHomeX;
                    s.params.y = s.panelHomeY;
                    s.pushWindowLayout(false);
                }
            }
        });
    }

    private boolean inputTouchableRequest = true;

    static void setOverlayTouchable(final boolean touchable) {
        final PerfOverlayService s = instance;
        if (s == null || s.destroyed) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.destroyed) return;
                s.inputTouchableRequest = touchable;
                s.applyCardTouchability();
            }
        });
    }

    static void setOverlayLocked(final boolean locked) {
        final PerfOverlayService s = instance;
        if (s == null || s.destroyed) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.destroyed) return;
                s.overlayLocked = locked;
                s.prefs.setPerfOverlayLocked(locked);
                if (s.panel != null) s.panel.setLocked(locked);
                if (s.menu != null) s.menu.setOverlayLocked(locked);
            }
        });
    }

    static void setOverlayScale(final float requested) {
        final PerfOverlayService s = instance;
        if (s == null || s.destroyed) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.destroyed) return;
                s.desiredScale = s.clampScale(requested);
                s.scale = s.desiredScale;
                s.targetScale = s.desiredScale;
                s.scaleTickerRunning = false;
                s.scaleSettleSave = false;
                s.main.removeCallbacks(s.scaleTicker);
                s.applyScaleGeometry(true);
                s.prefs.setPerfOverlayScale(s.desiredScale);
                if (s.menu != null) s.menu.setSizeLabel(s.sizeLabel());
            }
        });
    }

    private Backdrop lastPanelBackdrop;
    private int burnInIndex;
    private final java.util.Random burnInRandom = new java.util.Random();
    private final Runnable burnInTick = new Runnable() {
        @Override
        public void run() {
            if (!running || destroyed || panel == null || container == null
                    || container.getVisibility() != View.VISIBLE
                    || hiddenForBuiltinApp || menu != null || detail != null || editMode
                    || (powerManager != null && !powerManager.isInteractive())) {
                if (running && !destroyed && !hiddenForBuiltinApp) main.postDelayed(this, 60000L);
                return;
            }
            burnInIndex = (burnInIndex + 1) % BurnInShift.OFFSETS.length;
            int[] offset = BurnInShift.OFFSETS[burnInIndex];
            panel.animate().translationX(offset[0]).translationY(offset[1])
                    .setDuration(450L).start();
            long jitter = (long) ((burnInRandom.nextDouble() * 2.0 - 1.0) * 15000L);
            main.postDelayed(this, 120000L + jitter);
        }
    };

    private View dimOverlay;
    private final Runnable dimTick = new Runnable() {
        @Override
        public void run() {
            if (!running || destroyed || dimOverlay == null || container == null
                    || container.getVisibility() != View.VISIBLE
                    || hiddenForBuiltinApp || menu != null || detail != null || editMode
                    || mapperMode || (powerManager != null && !powerManager.isInteractive())) {
                if (dimOverlay != null) {
                    dimOverlay.animate().cancel();
                    dimOverlay.setAlpha(0f);
                }
                if (running && !destroyed && !hiddenForBuiltinApp) {
                    main.postDelayed(this, 30000L);
                }
                return;
            }
            dimOverlay.animate().cancel();
            dimOverlay.animate().alpha(0.10f).setDuration(1200L).start();
        }
    };

    private void scheduleOverlayDim() {
        main.removeCallbacks(dimTick);
        main.postDelayed(dimTick, 5L * 60L * 1000L);
    }

    private void clearOverlayDim() {
        main.removeCallbacks(dimTick);
        if (dimOverlay != null) {
            dimOverlay.animate().cancel();
            if (destroyed) dimOverlay.setAlpha(0f);
            else dimOverlay.animate().alpha(0f).setDuration(150L).start();
        }
    }

    private void restartOverlayDimIfIdle() {
        if (!running || destroyed || container == null
                || container.getVisibility() != View.VISIBLE
                || hiddenForBuiltinApp || menu != null || detail != null || editMode
                || mapperMode || (powerManager != null && !powerManager.isInteractive())) {
            return;
        }
        scheduleOverlayDim();
    }

    private void pauseLoopsForHidden() {
        main.removeCallbacks(sampleTick);
        main.removeCallbacks(mapperTick);
        main.removeCallbacks(burnInTick);
        main.removeCallbacks(dimTick);
    }

    private void resumeLoopsIfActive() {
        if (!running || destroyed || quiet || hiddenForBuiltinApp) return;
        if (powerManager != null && !powerManager.isInteractive()) return;
        main.removeCallbacks(sampleTick);
        main.post(sampleTick);
        main.removeCallbacks(mapperTick);
        main.post(mapperTick);
        main.removeCallbacks(burnInTick);
        main.postDelayed(burnInTick, 60000L);
        scheduleOverlayDim();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        prefs = new Prefs(this);
        uiContext = Ui.adaptiveContext(this);
        PerfSampler.cleanupCache(this);
        sampler = new PerfSampler();
        logStore = PerfLogStore.get(this);
        powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        dragSlop = Math.max(Ui.dp(uiContext, 3), touchSlop * 0.3f);

        createChannel();
        ensureForeground(null);
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screenReceiver, filter);
            }
            screenReceiverRegistered = true;
        } catch (Throwable ignored) {
        }

        if (!Settings.canDrawOverlays(this) || !prefs.perfOverlay()) {
            prefs.setPerfOverlay(false);
            clearPendingShortcutFlags();
            stopSelf();
            return;
        }
        addOverlay();
        if (container == null) {
            clearPendingShortcutFlags();
            stopSelf();
            return;
        }
        running = true;
        resumeLoopsIfActive();
        if (pendingMenuFromShortcut) {
            pendingMenuFromShortcut = false;
            main.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!destroyed) openMenu();
                }
            }, 300);
        }
        if (pendingEditFromShortcut) {
            pendingEditFromShortcut = false;
            main.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!destroyed) enterEditMode();
                }
            }, 300);
        }
        if (pendingDetail) {
            pendingDetail = false;
            main.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!destroyed) openDetail();
                }
            }, 450);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ensureForeground(intent);
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            clearPendingShortcutFlags();
            prefs.setPerfOverlay(false);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (prefs != null && !prefs.perfOverlay()) {
            clearPendingShortcutFlags();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (container == null && Settings.canDrawOverlays(this)) {
            addOverlay();
            if (container == null) {
                clearPendingShortcutFlags();
                stopSelf();
                return START_NOT_STICKY;
            }
            running = true;
            resumeLoopsIfActive();
        } else if (container != null && !hiddenForBuiltinApp) {
            applyPrefs();
            running = true;
            resumeLoopsIfActive();
        } else if (!Settings.canDrawOverlays(this)) {
            clearPendingShortcutFlags();
            prefs.setPerfOverlay(false);
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        quiet = false;
        destroyed = true;
        main.removeCallbacksAndMessages(null);
        if (screenReceiverRegistered) {
            try {
                unregisterReceiver(screenReceiver);
            } catch (Throwable ignored) {
            }
            screenReceiverRegistered = false;
        }
        if (container != null) container.animate().cancel();
        if (panel != null) panel.animate().cancel();
        if (dimOverlay != null) dimOverlay.animate().cancel();
        if (scaleTickerRunning) {
            main.removeCallbacks(scaleTicker);
            scaleTickerRunning = false;
        }
        finalizeCurrentLog();
        closeMenu();
        closeDetail();
        if (worker != null) worker.shutdown();
        if (sampleWorker != null) sampleWorker.shutdown();
        if (container != null && windowManager != null) {
            try {
                windowManager.removeView(container);
            } catch (Throwable ignored) {
            }
        }
        container = null;
        panel = null;
        awaitingFirstSample = false;
        awaitingFpsSinceMs = 0L;
        awaitingFpsSamples = 0;
        params = null;
        menuParams = null;
        detailParams = null;
        dimOverlay = null;
        currentLog = null;
        resetPushedLayout();
        clearPendingShortcutFlags();
        SHORTCUT_HANDLER.removeCallbacks(shortcutToggle);
        shortcutContext = null;
        if (instance == this) instance = null;
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        main.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) return;
                if (menu != null) menu.onConfigurationChangedGeometry();
                if (detail != null) detail.onConfigurationChangedGeometry();
                if (panel != null && container != null) {
                    measurePanel();
                    applyScaleGeometry(panel.horizontal());
                    clampPosition(false);
                }
            }
        });
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, Loc.s(this, "Performance overlay"),
                NotificationManager.IMPORTANCE_MIN);
        ch.setDescription("Live CPU, GPU, FPS and battery stats above other apps");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openIntent = PendingIntent.getActivity(this, 10, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stop = new Intent(this, PerfOverlayService.class).setAction(ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(this, 11, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_perf)
                .setContentTitle(Loc.s(this, "Pavo performance overlay"))
                .setContentText(Loc.s(this, "CPU, GPU, FPS and battery live above other apps"))
                .setContentIntent(openIntent)
                .setOngoing(true).setGroup("pavo_services")
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent);
        return b.build();
    }

    private void addOverlay() {
        if (container != null || destroyed) return;
        if (lastSample == null && recentSample != null) {
            long age = SystemClock.uptimeMillis() - recentSampleAtMs;
            if (age >= 0L && age <= 3000L
                    && sampleReadyForDisplay(recentSample)) {
                lastSample = recentSample;
            }
        }
        container = new FrameLayout(uiContext);
        container.setClipChildren(false);
        container.setClipToPadding(false);
        container.setClickable(true);
        container.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                return overlayTouch(e);
            }
        });

        panel = new PerfOverlayView(uiContext);
        overlayLocked = prefs.perfOverlayLocked();
        panel.applyPrefs(prefs);
        // Show the stats we already have instead of an empty card until the
        // next sample lands (mode switches rebuild the panel from scratch).
        if (lastSample != null) panel.update(lastSample);
        panel.setLocked(overlayLocked);
        panel.setPanelAlpha(prefs.perfOverlayAlpha());
        panel.setPivotX(0f);
        panel.setPivotY(0f);
        measurePanel();
        desiredScale = clampScale(prefs.perfOverlayScale());
        scale = desiredScale;
        targetScale = desiredScale;
        int[] size = scaledWindowSize();
        final float render = size[2] / 1000f;
        panel.setScaleX(render);
        panel.setScaleY(render);
        container.addView(panel, new FrameLayout.LayoutParams(baseWidthPx, baseHeightPx));
        dimOverlay = new View(uiContext);
        dimOverlay.setBackgroundColor(0xFF000000);
        dimOverlay.setAlpha(0f);
        dimOverlay.setClickable(false);
        dimOverlay.setFocusable(false);
        container.addView(dimOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mapperMode = TouchMapService.isMapperEnabledForForeground(this);

        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        params = new WindowManager.LayoutParams(
                size[0], size[1], type, flags, PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.alpha = 1f;
        params.setTitle("Pavo performance overlay");
        if (Build.VERSION.SDK_INT >= 28) {
            params.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        Rect bounds = currentWindowBounds();
        int[] insets = safeInsetsPx();
        if (panel.horizontal()) {
            // A strip is wide; start it centred at the top so nothing is cut
            // off by the position saved for the vertical panel.
            params.x = insets[0] + Math.max(0,
                    (bounds.width() - insets[0] - insets[2] - params.width) / 2);
            params.y = insets[1] + Ui.dp(uiContext, 8);
        } else {
            int sx = prefs.perfOverlayX();
            int sy = prefs.perfOverlayY();
            if (sx >= 0 && sy >= 0) {
                params.x = sx;
                params.y = sy;
            } else {
                params.x = Math.max(insets[0], bounds.width() - insets[2]
                        - params.width - Ui.dp(uiContext, 16));
                params.y = insets[1] + Ui.dp(uiContext, 90);
            }
        }
        clampPositionValues();
        resetPushedLayout();
        awaitingFirstSample = lastSample == null;
        awaitingFpsSinceMs = 0L;
        awaitingFpsSamples = 0;
        if (awaitingFirstSample) container.setVisibility(View.INVISIBLE);
        try {
            windowManager.addView(container, params);
        } catch (Throwable t) {
            android.util.Log.w("AuroraPerf", "addOverlay failed", t);
            clearPendingShortcutFlags();
            container = null;
            panel = null;
            params = null;
            dimOverlay = null;
            awaitingFirstSample = false;
            return;
        }
        lastPushX = params.x;
        lastPushY = params.y;
        lastPushW = params.width;
        lastPushH = params.height;
        lastPushFlags = params.flags;
        lastPushAlpha = params.alpha;
        applyCardTouchability();
    }

    private boolean sampleReadyForDisplay(PerfStats s) {
        if (s == null) return false;
        if (prefs == null) return true;
        if (!prefs.perfFps()) return true;
        // Cached samples carry no graph history; wait for live history so the
        // first frame has its final height.
        if (prefs.perfFpsGraph()) return false;
        return s.fpsValid;
    }

    private void refreshPanelFromLastSample() {
        if (panel == null) return;
        clearOverlayDim();
        if (lastSample != null) {
            boolean wasAwaiting = awaitingFirstSample;
            boolean ownSample = getPackageName().equals(lastSample.targetPkg);
            boolean fpsWanted = prefs != null && prefs.perfFps();
            boolean graphWanted = fpsWanted && prefs.perfFpsGraph();
            boolean ready = !wasAwaiting
                    || (!ownSample
                        && (!fpsWanted
                            || (lastSample.fpsValid
                                && (!graphWanted || awaitingFpsSamples >= 2))));
            if (ready) {
                panel.update(lastSample);
                if (wasAwaiting || panel.consumeContentSizeChanged()) {
                    measurePanel();
                    applyScaleGeometry(true);
                }
                awaitingFirstSample = false;
                awaitingFpsSinceMs = 0L;
                awaitingFpsSamples = 0;
            }
        }
        if (container != null && !awaitingFirstSample && !hiddenForBuiltinApp) {
            if (container.getVisibility() != View.VISIBLE) {
                container.setVisibility(View.VISIBLE);
            }
        } else if (container != null && awaitingFirstSample) {
            if (container.getVisibility() != View.INVISIBLE) {
                container.setVisibility(View.INVISIBLE);
            }
        }
        applyCardTouchability();
    }

    private void measurePanel() {
        if (panel == null) return;
        // Visibility toggles change the strip width; make sure the measure pass
        // is not served from a cached layout.
        panel.forceLayout();
        if (panel.horizontal()) {
            Rect bounds = currentWindowBounds();
            int[] insets = safeInsetsPx();
            int maxW = Math.max(Ui.dp(uiContext, 160),
                    bounds.width() - insets[0] - insets[2] - Ui.dp(uiContext, 12));
            // First pass: natural width (single row). Second pass: AT_MOST the
            // current window width so Fusion can wrap/scale-fit without clipping.
            panel.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            panel.measure(View.MeasureSpec.makeMeasureSpec(maxW, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            baseWidthPx = Math.max(Ui.dp(uiContext, 120),
                    Math.min(maxW, panel.getMeasuredWidth()));
            baseHeightPx = Math.max(Ui.dp(uiContext, 34), panel.getMeasuredHeight());
        } else {
            panel.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            baseWidthPx = Math.max(Ui.dp(uiContext, 96), panel.getMeasuredWidth());
            baseHeightPx = Math.max(Ui.dp(uiContext, 80), panel.getMeasuredHeight());
        }
        FrameLayout.LayoutParams lp = panel.getLayoutParams() instanceof FrameLayout.LayoutParams
                ? (FrameLayout.LayoutParams) panel.getLayoutParams() : null;
        if (lp == null) {
            lp = new FrameLayout.LayoutParams(baseWidthPx, baseHeightPx);
            panel.setLayoutParams(lp);
        } else if (lp.width != baseWidthPx || lp.height != baseHeightPx) {
            lp.width = baseWidthPx;
            lp.height = baseHeightPx;
            panel.setLayoutParams(lp);
        }
        panel.consumeContentSizeChanged();
    }

    /** Current window size in the active orientation. */
    private int screenWidthPx() {
        return currentWindowBounds().width();
    }

    private int screenHeightPx() {
        return currentWindowBounds().height();
    }

    private float clampScale(float wanted) {
        Rect bounds = currentWindowBounds();
        int[] insets = safeInsetsPx();
        int sw = Math.max(1, bounds.width() - insets[0] - insets[2]);
        int sh = Math.max(1, bounds.height() - insets[1] - insets[3]);
        float maxW = (sw - Ui.dp(uiContext, 12)) / (float) Math.max(1, baseWidthPx);
        float maxH = (sh - Ui.dp(uiContext, 12)) / (float) Math.max(1, baseHeightPx);
        float max = Math.min(1.8f, Math.min(maxW, maxH));
        // The strip is a single row of small text; below ~75% it stops being
        // comfortably readable. The panel can go smaller because it is taller.
        boolean strip = panel != null ? panel.horizontal() : prefs.perfOverlayHorizontal();
        float min = strip ? 0.75f : 0.55f;
        max = Math.max(min, max);
        return Math.max(min, Math.min(max, wanted));
    }

    // The panel is a single adaptive module card. The old five size modes
    // are gone; scaling is the only size control.
    private String sizeLabel() {
        return Math.round(scale * 100f) + "%";
    }

    /**
     * The card keeps its natural adaptive layout; the whole panel is then
     * scaled uniformly, so resizing genuinely enlarges or shrinks it.
     */
    private int[] scaledWindowSize() {
        if (panel == null || panel.horizontal()) {
            scale = Math.max(0.75f, scale);
            return new int[]{Math.round(baseWidthPx * scale),
                    Math.round(baseHeightPx * scale), Math.round(scale * 1000f)};
        }
        int nw = Math.max(Ui.dp(uiContext, 96), baseWidthPx);
        int nh = Math.max(Ui.dp(uiContext, 40), baseHeightPx);
        // Keep the panel to a sensible share of a handheld display: wide
        // enough for the ledger, never so tall that it swallows the game.
        Rect bounds = currentWindowBounds();
        int[] insets = safeInsetsPx();
        float fitW = (Math.max(1, bounds.width() - insets[0] - insets[2]) * 0.42f)
                / (float) nw;
        float fitH = (Math.max(1, bounds.height() - insets[1] - insets[3]) * 0.70f)
                / (float) nh;
        float fit = Math.max(0.55f, Math.min(1.8f, Math.min(fitW, fitH)));
        if (scale > fit) scale = fit;
        return new int[]{Math.max(1, Math.round(nw * scale)),
                Math.max(1, Math.round(nh * scale)), Math.round(scale * 1000f)};
    }

    private void applyScaleGeometry(boolean keepCenter) {
        if (container == null || panel == null || params == null) return;
        scale = clampScale(scale);
        int[] size = scaledWindowSize();
        int newW = size[0];
        int newH = size[1];
        float render = size[2] / 1000f;
        int cx = params.x + params.width / 2;
        int cy = params.y + params.height / 2;
        params.width = newW;
        params.height = newH;
        if (panel.getScaleX() != render || panel.getScaleY() != render) {
            panel.setScaleX(render);
            panel.setScaleY(render);
        }
        if (keepCenter) {
            params.x = cx - newW / 2;
            params.y = cy - newH / 2;
        }
        clampPosition(false);
    }

    /**
     * Swaps the panel and the strip in the same window instead of destroying
     * and recreating it. The chosen Fusion mode and resize scale are applied
     * before the new view is shown, so returning to the panel keeps exactly the
     * mode you left it on, and the change fades instead of flashing.
     */
    private void swapPanelOrientation() {
        if (container == null || params == null || modeSwapping) return;
        modeSwapping = true;
        final PerfOverlayView oldPanel = panel;
        if (oldPanel != null && oldPanel.getWidth() > 0) {
            oldPanel.animate().cancel();
            oldPanel.setPivotX(oldPanel.getWidth() / 2f);
            oldPanel.setPivotY(oldPanel.getHeight() / 2f);
            oldPanel.animate()
                    .alpha(0f)
                    .scaleX(oldPanel.getScaleX() * 0.90f)
                    .scaleY(oldPanel.getScaleY() * 0.90f)
                    .setDuration(90L)
                    .setInterpolator(new android.view.animation.AccelerateInterpolator(1.5f))
                    .withEndAction(new Runnable() {
                        @Override
                        public void run() {
                            commitSwapPanelOrientation();
                        }
                    })
                    .start();
        } else {
            commitSwapPanelOrientation();
        }
    }

    private void commitSwapPanelOrientation() {
        modeSwapping = false;
        if (destroyed || !running || container == null || params == null) return;
        boolean toStrip = prefs.perfOverlayHorizontal();
        Rect bounds = currentWindowBounds();
        int[] insets = safeInsetsPx();
        int oldCx = params.x + params.width / 2;
        int oldCy = params.y + params.height / 2;
        if (panel != null) {
            panel.animate().cancel();
            container.removeView(panel);
            panel = null;
        }
        panel = new PerfOverlayView(uiContext);
        overlayLocked = prefs.perfOverlayLocked();
        panel.applyPrefs(prefs);
        if (lastSample != null) panel.update(lastSample);
        panel.setLocked(overlayLocked);
        panel.setPanelAlpha(prefs.perfOverlayAlpha());
        panel.setPivotX(0f);
        panel.setPivotY(0f);
        measurePanel();
        desiredScale = clampScale(prefs.perfOverlayScale());
        scale = desiredScale;
        targetScale = desiredScale;
        int[] size = scaledWindowSize();
        final float render = size[2] / 1000f;
        panel.setAlpha(0f);
        panel.setScaleX(render * 0.90f);
        panel.setScaleY(render * 0.90f);
        container.addView(panel, 0, new FrameLayout.LayoutParams(baseWidthPx, baseHeightPx));
        params.width = size[0];
        params.height = size[1];
        if (toStrip) {
            params.x = insets[0] + Math.max(0,
                    (bounds.width() - insets[0] - insets[2] - size[0]) / 2);
            params.y = insets[1] + Ui.dp(uiContext, 8);
        } else {
            int sx = prefs.perfOverlayX();
            int sy = prefs.perfOverlayY();
            if (sx >= 0 && sy >= 0) {
                params.x = sx;
                params.y = sy;
            } else {
                params.x = oldCx - size[0] / 2;
                params.y = oldCy - size[1] / 2;
            }
        }
        clampPositionValues();
        clearOverlayDim();
        pushWindowLayout(true);
        panel.animate()
                .alpha(1f)
                .scaleX(render)
                .scaleY(render)
                .setDuration(190L)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(2.2f))
                .start();
        applyCardTouchability();
    }

    private void applyPrefs() {
        if (panel == null) return;
        if (prefs.perfOverlayHorizontal() != panel.horizontal()) {
            swapPanelOrientation();
            return;
        }
        clearOverlayDim();
        panel.applyPrefs(prefs);
        panel.setPanelAlpha(prefs.perfOverlayAlpha());
        restartOverlayDimIfIdle();
        measurePanel();
        // In strip mode the width follows the visible metrics, so keep it centred
        // instead of leaving it pinned by its left edge.
        applyScaleGeometry(panel.horizontal());
        if (menu != null) {
            menu.setOverlayLocked(overlayLocked);
            menu.setSizeLabel(sizeLabel());
        }
    }

    private boolean overlayTouch(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (menu != null) return false;
                if (panel != null) {
                    panel.animate().cancel();
                    panel.setTranslationX(0f);
                    panel.setTranslationY(0f);
                }
                burnInIndex = 0;
                clearOverlayDim();
                scheduleOverlayDim();
                main.removeCallbacks(longPress);
                main.removeCallbacks(tapAction);
                // A pinch keeps easing after the fingers lift. Stop it here so
                // an immediate drag is not overridden by the settling ticker.
                if (scaleTickerRunning) {
                    main.removeCallbacks(scaleTicker);
                    scaleTickerRunning = false;
                    targetScale = scale;
                    if (scaleSettleSave) {
                        scaleSettleSave = false;
                        saveGeometry();
                    }
                }
                downRawX = e.getRawX();
                downRawY = e.getRawY();
                downX = params.x;
                downY = params.y;
                moved = false;
                pinching = false;
                cornerResizing = false;
                longPressed = false;
                gestureLocked = false;
                lockWarned = false;
                downOnResizeCorner = !overlayLocked && isResizeCorner(e.getX(), e.getY());
                interacting = true;
                main.postDelayed(longPress, ViewConfiguration.getLongPressTimeout());
                return true;

            case MotionEvent.ACTION_POINTER_DOWN:
                if (e.getPointerCount() < 2) return true;
                main.removeCallbacks(longPress);
                if (overlayLocked) {
                    gestureLocked = true;
                    moved = true;
                    longPressed = false;
                    if (!lockWarned) {
                        lockWarned = true;
                        Haptics.longPress(container);
                    }
                    return true;
                }
                pinching = true;
                cornerResizing = false;
                downOnResizeCorner = false;
                scaleFromTopLeft = false;
                gestureLocked = true;
                moved = true;
                tapCount = 0;
                longPressed = false;
                pinchStartSpan = span(e);
                pinchStartScale = scale;
                targetScale = scale;
                pinchCenterX = params.x + params.width / 2;
                pinchCenterY = params.y + params.height / 2;
                return true;

            case MotionEvent.ACTION_MOVE:
                if (gestureLocked) {
                    if (pinching && e.getPointerCount() >= 2) {
                        float s = span(e);
                        if (pinchStartSpan > 1f) {
                            float ratio = s / pinchStartSpan;
                            if (ratio > 0.98f && ratio < 1.02f) return true;
                            // Resize the selected mode: the whole card follows the
                            // finger span; the layout mode itself stays put.
                            float exponent = 0.85f;
                            float damped = (float) Math.pow(Math.max(0.01f, ratio), exponent);
                            targetScale = clampScale(pinchStartScale * damped);
                            desiredScale = targetScale;
                            if (!scaleTickerRunning) {
                                scaleTickerRunning = true;
                                main.post(scaleTicker);
                            }
                        }
                    }
                    return true;
                }
                float dx = e.getRawX() - downRawX;
                float dy = e.getRawY() - downRawY;
                if (Math.hypot(dx, dy) > dragSlop) {
                    moved = true;
                    tapCount = 0;
                    longPressed = false;
                    main.removeCallbacks(longPress);
                    if (overlayLocked) {
                        if (!lockWarned) {
                            lockWarned = true;
                            Haptics.longPress(container);
                        }
                        return true;
                    }
                    if (downOnResizeCorner && !cornerResizing) {
                        cornerResizing = true;
                        scaleFromTopLeft = true;
                        resizeAnchorX = params.x;
                        resizeAnchorY = params.y;
                        resizeStartScale = scale;
                        resizeStartDist = (float) Math.max(Ui.dp(uiContext, 20),
                                Math.hypot(Math.max(12f, downRawX - resizeAnchorX),
                                        Math.max(12f, downRawY - resizeAnchorY)));
                        Haptics.tick(container);
                    }
                }
                if (longPressed) return true;
                if (cornerResizing) {
                    float curDist = (float) Math.hypot(
                            Math.max(12f, e.getRawX() - resizeAnchorX),
                            Math.max(12f, e.getRawY() - resizeAnchorY));
                    float ratio = curDist / Math.max(1f, resizeStartDist);
                    targetScale = clampScale(resizeStartScale * ratio);
                    desiredScale = targetScale;
                    if (!scaleTickerRunning) {
                        scaleTickerRunning = true;
                        main.post(scaleTicker);
                    }
                    return true;
                }
                if (moved) {
                    moveTo(downX + Math.round(dx), downY + Math.round(dy));
                }
                return true;

            case MotionEvent.ACTION_POINTER_UP:
                if (pinching) {
                    pinching = false;
                    gestureLocked = true;
                    if (scaleTickerRunning) {
                        scaleSettleSave = true;
                    } else {
                        saveGeometry();
                    }
                }
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                main.removeCallbacks(longPress);
                boolean wasMoved = moved;
                boolean wasPinching = pinching || cornerResizing;
                boolean wasLongPressed = longPressed;
                if (wasMoved || wasPinching) {
                    if (scaleTickerRunning) {
                        scaleSettleSave = true;
                    } else {
                        saveGeometry();
                    }
                }
                if (e.getActionMasked() == MotionEvent.ACTION_UP
                        && !wasMoved && !wasPinching && !wasLongPressed) {
                    if (panel != null && params != null && scale > 0f
                            && panel.hitPresetLabel((e.getRawX() - params.x) / scale,
                                    (e.getRawY() - params.y) / scale)) {
                        tapCount = 0;
                        lastTapUpMs = 0L;
                        main.removeCallbacks(tapAction);
                        cyclePreset();
                        moved = false;
                        pinching = false;
                        longPressed = false;
                        gestureLocked = false;
                        endInteraction();
                        return true;
                    }
                    long now = SystemClock.uptimeMillis();
                    float tdx = e.getRawX() - lastTapUpX;
                    float tdy = e.getRawY() - lastTapUpY;
                    if (now - lastTapUpMs <= TAP_WINDOW_MS
                            && Math.hypot(tdx, tdy) <= touchSlop * 2f) {
                        tapCount++;
                    } else {
                        tapCount = 1;
                    }
                    lastTapUpMs = now;
                    lastTapUpX = e.getRawX();
                    lastTapUpY = e.getRawY();
                    main.removeCallbacks(tapAction);
                    if (tapCount == 2) {
                        // Switch immediately on double tap (no dead 3rd-tap wait).
                        tapCount = 0;
                        lastTapUpMs = 0L;
                        toggleOverlayMode();
                    }
                }
                moved = false;
                pinching = false;
                cornerResizing = false;
                downOnResizeCorner = false;
                longPressed = false;
                gestureLocked = false;
                endInteraction();
                return true;
        }
        return false;
    }

    private void endInteraction() {
        if (!interacting) return;
        interacting = false;
        main.removeCallbacks(sampleTick);
        main.post(sampleTick);
    }

    private float span(MotionEvent e) {
        if (e.getPointerCount() < 2) return 0f;
        float dx = e.getX(0) - e.getX(1);
        float dy = e.getY(0) - e.getY(1);
        return (float) Math.hypot(dx, dy);
    }

    /**
     * Live pinch frame: the level updates as the size crosses its threshold, but
     * the measured content size is cached so only that one frame re-lays out.
     */
    /** Generous bottom-right corner hit area so even tiny overlays resize with 1 finger. */
    private boolean isResizeCorner(float localX, float localY) {
        if (params == null || params.width <= 0 || params.height <= 0) return false;
        int hitW = Math.max(Ui.dp(uiContext, 26), Math.min(params.width / 3, Ui.dp(uiContext, 40)));
        int hitH = Math.max(Ui.dp(uiContext, 24), Math.min(params.height / 2, Ui.dp(uiContext, 36)));
        return localX >= params.width - hitW && localY >= params.height - hitH;
    }

    private void applyScaleFromTopLeft(float newScale, int anchorX, int anchorY) {
        if (params == null) return;
        scale = clampScale(newScale);
        int[] size = scaledWindowSize();
        params.width = size[0];
        params.height = size[1];
        params.x = anchorX;
        params.y = anchorY;
        if (panel != null) {
            float render = size[2] / 1000f;
            if (panel.getScaleX() != render) panel.setScaleX(render);
            if (panel.getScaleY() != render) panel.setScaleY(render);
        }
        clampPosition(false);
    }

    private void applyScaleAt(float newScale, int centerX, int centerY) {
        if (params == null) return;
        scale = clampScale(newScale);
        int[] size = scaledWindowSize();
        params.width = size[0];
        params.height = size[1];
        params.x = centerX - size[0] / 2;
        params.y = centerY - size[1] / 2;
        if (panel != null) {
            float render = size[2] / 1000f;
            if (panel.getScaleX() != render) panel.setScaleX(render);
            if (panel.getScaleY() != render) panel.setScaleY(render);
        }
        clampPosition(false);
    }

    private void saveGeometry() {
        if (params == null) return;
        prefs.setPerfOverlayScale(scaleTickerRunning ? targetScale : desiredScale);
        prefs.setPerfOverlayPosition(params.x, params.y);
    }

    private int pendingX;
    private int pendingY;
    private boolean moveScheduled;

    /** One window move per frame keeps finger tracking smooth. */
    private final Runnable applyMove = new Runnable() {
        @Override
        public void run() {
            moveScheduled = false;
            if (destroyed || container == null || params == null) return;
            params.x = pendingX;
            params.y = pendingY;
            pushWindowLayout(false);
        }
    };

    private void moveTo(int x, int y) {
        if (container == null || params == null) return;
        Rect bounds = currentWindowBounds();
        int[] insets = safeInsetsPx();
        int minX = insets[0];
        int maxX = Math.max(minX, bounds.width() - insets[2] - params.width);
        int minY = insets[1];
        int maxY = Math.max(minY, bounds.height() - insets[3] - params.height);
        pendingX = Math.max(minX, Math.min(x, maxX));
        pendingY = Math.max(minY, Math.min(y, maxY));
        if (!moveScheduled) {
            moveScheduled = true;
            main.post(applyMove);
        }
    }

    private void clampPositionValues() {
        if (params == null) return;
        Rect bounds = currentWindowBounds();
        int[] insets = safeInsetsPx();
        int minX = insets[0];
        int maxX = Math.max(minX, bounds.width() - insets[2] - params.width);
        int minY = insets[1];
        int maxY = Math.max(minY, bounds.height() - insets[3] - params.height);
        if (params.x < 0) {
            params.x = Math.max(minX, bounds.width() - insets[2]
                    - params.width - Ui.dp(uiContext, 16));
        }
        if (params.y < 0) params.y = insets[1] + Ui.dp(uiContext, 90);
        params.x = Math.max(minX, Math.min(params.x, maxX));
        params.y = Math.max(minY, Math.min(params.y, maxY));
    }

    private void clampPosition(boolean save) {
        if (container == null || params == null) return;
        clampPositionValues();
        pushWindowLayout(false);
        if (save) prefs.setPerfOverlayPosition(params.x, params.y);
    }

    private void startControlActivity() {
        try {
            android.content.Intent i = new android.content.Intent(this, PerfControlActivity.class);
            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                    | android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(i);
        } catch (Throwable t) {
            LToast.makeText(this, "Could not open overlay controls", Toast.LENGTH_SHORT).show();
        }
    }

    private void openMenu() {
        if (destroyed || menu != null || !running) return;
        if (editMode) exitEditMode();
        if (detail != null) closeDetail();
        PavoInputService.hideFloatingDrawerForModal();
        clearOverlayDim();
        Haptics.longPress(container);
        int mode = currentPerformanceMode();
        // Show the controls immediately with the neutral clear-glass card; the
        // live backdrop is attached asynchronously below. Capturing the screen
        // synchronously here blocked the menu for up to a second.
        menu = new PerfOverlayMenuView(uiContext, copyBackdrop(lastPanelBackdrop),
                prefs, mode, scale, this);
        captureMenuBackdrop(menu);
        menu.setMapperMode(mapperMode);
        menu.setOverlayLocked(overlayLocked);
        menu.setSizeLabel(sizeLabel());
        menu.blockTouchesFor(650);
        applyCardTouchability();
        int type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY;
        menuParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        menuParams.gravity = Gravity.TOP | Gravity.START;
        menuParams.setTitle("Pavo performance controls");
        if (Build.VERSION.SDK_INT >= 28) {
            menuParams.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        // The GlassPanel card samples a blurred backdrop itself; no window-wide blur.
        // Prefer the accessibility-overlay layer: it is trusted, sits above application
        // overlays and is not subject to other apps' hide/occlude-untrusted-overlays policy.
        final PerfOverlayMenuView menuRef = menu;
        menuOnAccessibility = PavoA11yService.addAccessibilityOverlay(menu, menuParams);
        if (!menuOnAccessibility) {
            menuParams.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            try {
                windowManager.addView(menu, menuParams);
            } catch (Throwable ignored) {
                menu = null;
                menuParams = null;
                menuRef.release();
            }
        }
        if (menu == null) {
            applyCardTouchability();
        } else {
            notifyModalHost();
            menu.post(new Runnable() {
                @Override
                public void run() {
                    if (menu != null) menu.requestFocus();
                }
            });
        }
    }

    private void closeMenu() {
        if (container != null) Haptics.key(container);
        PerfOverlayMenuView closing = menu;
        if (closing != null) {
            if (menuOnAccessibility) {
                PavoA11yService.removeAccessibilityOverlay(closing);
            } else if (windowManager != null) {
                try {
                    windowManager.removeView(closing);
                } catch (Throwable ignored) {
                }
            }
            closing.release();
            menu = null;
            menuParams = null;
            menuOnAccessibility = false;
        }
        applyCardTouchability();
        restartOverlayDimIfIdle();
        notifyModalHost();
    }

    private int currentPerformanceMode() {
        try {
            int v = Settings.System.getInt(getContentResolver(), "performance_mode", 0);
            return Math.max(0, Math.min(2, v));
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private void setPerformanceMode(final int mode) {
        if (menu != null) menu.setPerformanceMode(mode);
        boolean submitted = submit(worker, new Runnable() {
            @Override
            public void run() {
                if (destroyed) return;
                boolean ok = TuneControl.setPerformanceMode(
                        getApplicationContext(), mode);
                final boolean success = ok;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || !running) return;
                        if (success) {
                            LToast.makeText(PerfOverlayService.this,
                                    String.format(Loc.displayLocale(PerfOverlayService.this),
                                            Loc.s(PerfOverlayService.this,
                                                    "Performance mode: %s"),
                                            modeName(mode)),
                                    Toast.LENGTH_SHORT).show();
                            closeMenu();
                        } else {
                            if (menu != null) {
                                menu.setPerformanceMode(currentPerformanceMode());
                            }
                            LToast.makeText(PerfOverlayService.this,
                                    Loc.s(PerfOverlayService.this,
                                            "Performance mode needs PServer"),
                                    Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }
        });
        if (!submitted && menu != null) menu.setPerformanceMode(currentPerformanceMode());
    }

    private Backdrop copyBackdrop(Backdrop source) {
        if (source == null || source.bitmap == null || source.bitmap.isRecycled()) {
            return null;
        }
        try {
            Bitmap copy = source.bitmap.copy(Bitmap.Config.ARGB_8888, false);
            return copy == null ? null
                    : new Backdrop(copy, source.screenWidth, source.screenHeight);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Attach the app window behind the controls without blocking the menu. */
    private void captureMenuBackdrop(final PerfOverlayMenuView target) {
        PavoA11yService.captureApplicationWindow(
                new PavoA11yService.WindowCaptureCallback() {
                    @Override
                    public void onCaptured(Bitmap bitmap, Rect bounds) {
                        final Backdrop backdrop = ScreenCaptureBackdrop.fromWindow(
                                PerfOverlayService.this, bitmap, bounds);
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                if (destroyed || menu != target) {
                                    if (backdrop != null && backdrop.bitmap != null
                                            && !backdrop.bitmap.isRecycled()) {
                                        backdrop.bitmap.recycle();
                                    }
                                } else {
                                    target.setBackdrop(backdrop);
                                }
                            }
                        });
                    }

                    @Override
                    public void onFailed() {
                        // Keep the neutral clear-glass card.
                    }
                });
    }

    private void openDetail() {
        if (destroyed || detail != null || !running) return;
        if (menu != null) closeMenu();
        PavoInputService.hideFloatingDrawerForModal();
        clearOverlayDim();
        PerfDetailView view = new PerfDetailView(uiContext, new Runnable() {
            @Override
            public void run() {
                closeDetail();
            }
        });
        view.update(buildDetail());
        int type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY;
        detailParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        detailParams.gravity = Gravity.TOP | Gravity.START;
        detailParams.setTitle("Pavo performance details");
        if (Build.VERSION.SDK_INT >= 28) {
            detailParams.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        detail = view;
        detailOnAccessibility = PavoA11yService.addAccessibilityOverlay(detail, detailParams);
        if (!detailOnAccessibility) {
            detailParams.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            try {
                windowManager.addView(detail, detailParams);
            } catch (Throwable t) {
                detail = null;
                detailParams = null;
                detailOpen = false;
                view.release();
                LToast.makeText(this, "Could not open performance details",
                        Toast.LENGTH_SHORT).show();
                return;
            }
        }
        detailOpen = true;
        detailUpdatePosted = false;
        main.removeCallbacks(detailUpdateRunnable);
        updateSession(lastStats);
        detail.update(buildDetail());
        detail.post(new Runnable() {
            @Override
            public void run() {
                if (detail != null) detail.requestFocus();
            }
        });
        applyCardTouchability();
        notifyModalHost();
    }

    private void closeDetail() {
        main.removeCallbacks(detailUpdateRunnable);
        detailUpdatePosted = false;
        PerfDetailView closing = detail;
        if (closing != null) {
            if (detailOnAccessibility) {
                PavoA11yService.removeAccessibilityOverlay(closing);
            } else if (windowManager != null) {
                try {
                    windowManager.removeView(closing);
                } catch (Throwable ignored) {
                }
            }
            closing.release();
            detail = null;
            detailParams = null;
            detailOnAccessibility = false;
        }
        detailOpen = false;
        applyCardTouchability();
        restartOverlayDimIfIdle();
        notifyModalHost();
    }

    /** Keep roughly two minutes of FPS history, independent of the refresh interval. */
    private int historyCapacity() {
        int ms = Math.max(250, Math.min(10000, prefs.perfRefreshMs()));
        return Math.max(12, Math.min(480, Math.round(120_000f / ms)));
    }

    private void updateSession(PerfStats s) {
        if (s == null) return;
        String game = s.gameLabel == null ? "" : s.gameLabel.trim();
        if (game.isEmpty()) game = null;
        String pkg = s.targetPkg == null ? "" : s.targetPkg.trim();
        String cls = s.targetCls == null ? "" : s.targetCls.trim();
        boolean hasTarget = !pkg.isEmpty();
        boolean targetChanged = hasTarget
                && (!pkg.equals(sessionPkg) || !cls.equals(sessionCls));
        boolean gameChanged = game != null && !game.equals(sessionGame);
        if (targetChanged || gameChanged) {
            finalizeCurrentLog();
            clearOverlayDim();
            if (!hasTarget) {
                resetSessionState();
                lastStats = s;
                return;
            }
            sessionPkg = pkg;
            sessionCls = cls;
            sessionGame = game;
            sessionEmulator = sessionGame != null ? labelFor(pkg) : null;
            sessionLabel = sessionGame != null ? sessionGame : labelFor(pkg);
            sessionStartMs = SystemClock.elapsedRealtime();
            sessionStartBattery = s.battery;
            sessionStartChargeUah = s.chargeCounterUah;
            fpsSamples = 0;
            fpsSum = 0L;
            fpsMin = Integer.MAX_VALUE;
            fpsMax = 0;
            peakPowerW = 0f;
            fpsHistory.clear();
            restartOverlayDimIfIdle();
        } else if (hasTarget && sessionStartMs == 0L) {
            // Session was ended by a screen-off/hidden gap; start a fresh one.
            sessionPkg = pkg;
            sessionCls = cls;
            sessionGame = game;
            sessionEmulator = sessionGame != null ? labelFor(pkg) : null;
            sessionLabel = sessionGame != null ? sessionGame : labelFor(pkg);
            sessionStartMs = SystemClock.elapsedRealtime();
            sessionStartBattery = s.battery;
            sessionStartChargeUah = s.chargeCounterUah;
            fpsSamples = 0;
            fpsSum = 0L;
            fpsMin = Integer.MAX_VALUE;
            fpsMax = 0;
            peakPowerW = 0f;
            fpsHistory.clear();
        }
        if (hasTarget && sessionStartMs == 0L) {
            sessionStartMs = SystemClock.elapsedRealtime();
        }
        if (hasTarget && sessionStartBattery < 0 && s.battery >= 0) {
            sessionStartBattery = s.battery;
            sessionStartChargeUah = s.chargeCounterUah;
        }
        lastStats = s;
        if (s.fpsValid && s.fps > 0) {
            int fps = Math.max(1, Math.min(240, s.fps));
            fpsSamples++;
            fpsSum += fps;
            fpsMin = Math.min(fpsMin, fps);
            fpsMax = Math.max(fpsMax, fps);
            if (fpsHistory.size() >= historyCapacity()) fpsHistory.removeFirst();
            fpsHistory.addLast(fps);
        }
        if (s.powerW > peakPowerW) peakPowerW = s.powerW;

        if (currentLog == null && hasTarget && isLoggableTarget(pkg) && prefs.perfLogging()) {
            startLog(s);
        }
        if (currentLog != null) updateLog(s);
    }

    private boolean isOwnPackage(String pkg) {
        return pkg != null && pkg.equals(getPackageName());
    }

    /** Do not record the HUD, system UI, launchers or the keyguard as game sessions. */
    private boolean isLoggableTarget(String pkg) {
        if (pkg == null || pkg.isEmpty() || isOwnPackage(pkg)) return false;
        if ("android".equals(pkg) || "com.android.systemui".equals(pkg)) return false;
        String lower = pkg.toLowerCase(Locale.US);
        return !lower.contains("launcher") && !lower.contains("keyguard")
                && !lower.contains("systemui");
    }

    private void startLog(PerfStats s) {
        currentLog = new PerfLogEntry();
        currentLog.id = System.currentTimeMillis();
        currentLog.startMs = currentLog.id;
        currentLog.endMs = currentLog.id;
        currentLog.appLabel = sessionLabel == null ? s.targetPkg : sessionLabel;
        currentLog.pkg = sessionPkg == null ? "" : sessionPkg;
        currentLog.cls = sessionCls == null ? "" : sessionCls;
        currentLog.emulatorLabel = sessionEmulator == null ? "" : sessionEmulator;
        currentLog.batteryStart = s.battery;
        currentLog.batteryEnd = s.battery;
        currentLog.chargeStartUah = s.chargeCounterUah;
        currentLog.complete = false;
        lastLogSaveMs = 0L;
    }

    private void updateRunningAverages(PerfLogEntry e) {
        if (e == null) return;
        if (e.fpsSamples > 0) {
            e.avgFps = Math.round(e.fpsSum / (float) e.fpsSamples);
            e.minFps = e.minFps == 0 ? e.avgFps : e.minFps;
        } else {
            e.avgFps = 0;
            e.minFps = 0;
            e.maxFps = 0;
        }
        if (e.powerSamples > 0) {
            e.avgPowerW = e.powerSum / (float) e.powerSamples;
        }
        if (e.usageSamples > 0) {
            e.avgCpuUsage = Math.round(e.cpuUsageSum / (float) e.usageSamples);
            e.avgGpuUsage = Math.round(e.gpuUsageSum / (float) e.usageSamples);
        }
        if (e.fanSamples > 0) {
            e.avgFanDuty = Math.round(e.fanSum / (float) e.fanSamples);
        }
    }

    private void updateLog(PerfStats s) {
        if (currentLog == null) return;
        long now = System.currentTimeMillis();
        currentLog.endMs = now;
        currentLog.durationMs = Math.max(0L, now - currentLog.startMs);
        currentLog.samples++;
        if (s.fpsValid && s.fps > 0) {
            int fps = Math.max(1, Math.min(240, s.fps));
            currentLog.fpsSamples++;
            currentLog.fpsSum += fps;
            currentLog.minFps = currentLog.minFps == 0
                    ? fps : Math.min(currentLog.minFps, fps);
            currentLog.maxFps = Math.max(currentLog.maxFps, fps);
            if (currentLog.history.size() >= historyCapacity()) currentLog.history.remove(0);
            currentLog.history.add(fps);
        }
        if (s.powerW > 0) {
            currentLog.powerSum += s.powerW;
            currentLog.powerSamples++;
            currentLog.peakPowerW = Math.max(currentLog.peakPowerW, s.powerW);
        }
        currentLog.maxCpuTemp = Math.max(currentLog.maxCpuTemp, s.cpuTempC);
        currentLog.maxGpuTemp = Math.max(currentLog.maxGpuTemp, s.gpuTempC);
        currentLog.cpuTempHistory.add(Math.max(0, Math.round(s.cpuTempC)));
        currentLog.gpuTempHistory.add(Math.max(0, Math.round(s.gpuTempC)));
        currentLog.cpuUsageHistory.add(Math.max(0, Math.min(100, s.cpuUsage)));
        currentLog.gpuUsageHistory.add(Math.max(0, Math.min(100, s.gpuUsage)));
        int cap = Math.min(PerfLogEntry.MAX_HISTORY, historyCapacity());
        while (currentLog.cpuTempHistory.size() > cap) currentLog.cpuTempHistory.remove(0);
        while (currentLog.gpuTempHistory.size() > cap) currentLog.gpuTempHistory.remove(0);
        while (currentLog.cpuUsageHistory.size() > cap) currentLog.cpuUsageHistory.remove(0);
        while (currentLog.gpuUsageHistory.size() > cap) currentLog.gpuUsageHistory.remove(0);
        if (currentLog.history.size() > cap) {
            while (currentLog.history.size() > cap) currentLog.history.remove(0);
        }
        currentLog.cpuUsageSum += Math.max(0, Math.min(100, s.cpuUsage));
        currentLog.gpuUsageSum += Math.max(0, Math.min(100, s.gpuUsage));
        currentLog.usageSamples++;
        if (s.fanPercent >= 0) {
            int fan = Math.max(0, Math.min(100, s.fanPercent));
            currentLog.fanSamples++;
            currentLog.fanSum += fan;
            currentLog.maxFanDuty = Math.max(currentLog.maxFanDuty, fan);
            if (s.fanModeLabel != null && !s.fanModeLabel.isEmpty()) {
                currentLog.fanMode = s.fanModeLabel;
            }
        }
        if (throttleRank(s.throttle) > throttleRank(currentLog.throttle)) {
            currentLog.throttle = s.throttle;
        }
        if (currentLog.batteryStart < 0 && s.battery >= 0) {
            currentLog.batteryStart = s.battery;
            currentLog.chargeStartUah = s.chargeCounterUah;
        }
        currentLog.batteryEnd = s.battery;
        if (currentLog.batteryStart >= 0 && s.battery >= 0) {
            currentLog.batteryUsedPct = Math.max(0,
                    currentLog.batteryStart - s.battery);
        }
        if (currentLog.chargeStartUah <= 0 && s.chargeCounterUah > 0) {
            currentLog.chargeStartUah = s.chargeCounterUah;
        }
        if (currentLog.chargeStartUah > 0 && s.chargeCounterUah > 0) {
            currentLog.batteryUsedMah = Math.max(0f,
                    (currentLog.chargeStartUah - s.chargeCounterUah) / 1000f);
        }
        currentLog.appRamKb = Math.max(currentLog.appRamKb, s.appRamKb);
        currentLog.memPercent = Math.max(currentLog.memPercent, s.memPercent);

        if (now - lastLogSaveMs >= 15_000L) {
            lastLogSaveMs = now;
            if (logStore != null && currentLog.samples > 0) {
                // Intermediate rows carry live running averages and are marked
                // incomplete; the async store serializes a deep copy off-thread.
                updateRunningAverages(currentLog);
                currentLog.complete = false;
                logStore.addOrUpdate(currentLog);
            }
        }
    }

    private void cleanupOldLogsIfDue() {
        if (logStore == null || prefs == null) return;
        long now = System.currentTimeMillis();
        if (now - lastLogCleanupMs < 10L * 60L * 1000L) return;
        lastLogCleanupMs = now;
        logStore.cleanupAll(prefs.perfCleanupHours());
    }

    private void persistCurrentLog(boolean complete) {
        if (currentLog == null) return;
        long now = System.currentTimeMillis();
        currentLog.endMs = now;
        currentLog.durationMs = Math.max(0L, now - currentLog.startMs);
        updateRunningAverages(currentLog);
        currentLog.complete = complete;
        if (logStore != null && currentLog.samples > 0
                && (!complete || currentLog.durationMs >= 250L)) {
            logStore.addOrUpdate(currentLog);
            lastLogSaveMs = now;
        }
    }

    private void finalizeCurrentLog() {
        if (currentLog == null) return;
        long now = System.currentTimeMillis();
        currentLog.endMs = now;
        currentLog.durationMs = Math.max(0L, now - currentLog.startMs);
        if (currentLog.samples > 0 && currentLog.durationMs >= 250L) {
            updateRunningAverages(currentLog);
            currentLog.complete = true;
            if (logStore != null) logStore.addOrUpdate(currentLog);
        }
        currentLog = null;
    }

    private static int throttleRank(String value) {
        if ("THERMAL".equals(value)) return 3;
        if ("CPU CAP".equals(value) || "GPU CAP".equals(value)) return 2;
        return 0;
    }

    private final Map<String, String> labelCache = new HashMap<>();

    private String labelFor(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "No foreground app";
        String cached = labelCache.get(pkg);
        if (cached != null) return cached;
        String label = pkg;
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence value = pm.getApplicationLabel(ai);
            if (value != null && value.length() > 0) label = value.toString();
        } catch (Throwable ignored) {
        }
        if (labelCache.size() > 64) labelCache.clear();
        labelCache.put(pkg, label);
        return label;
    }

    private PerfDetailData buildDetail() {
        PerfDetailData d = new PerfDetailData();
        d.appLabel = sessionLabel == null ? "No foreground app" : sessionLabel;
        d.pkg = sessionPkg == null ? "" : sessionPkg;
        d.cls = sessionCls == null ? "" : sessionCls;
        d.emulatorLabel = sessionEmulator == null ? "" : sessionEmulator;
        PerfStats s = lastStats;
        if (s != null) {
            d.fps = s.fps;
            d.fpsValid = s.fpsValid;
            d.cpuTempC = s.cpuTempC;
            d.gpuTempC = s.gpuTempC;
            d.cpuUsage = s.cpuUsage;
            d.gpuUsage = s.gpuUsage;
            d.cpuUsageKnown = s.cpuUsageKnown;
            d.gpuUsageKnown = s.gpuUsageKnown;
            d.cpuHz = s.cpuHz;
            d.cpuMaxHz = s.cpuMaxHz;
            d.gpuHz = s.gpuHz;
            d.gpuMaxHz = s.gpuMaxHz;
            d.powerW = s.powerW;
            d.throttle = s.throttle;
            d.fanPercent = s.fanPercent;
            d.fanModeLabel = s.fanModeLabel == null ? "" : s.fanModeLabel;
            d.battery = s.battery;
            d.appRamKb = s.appRamKb;
            d.memTotalKb = s.memTotalKb;
            d.memAvailKb = s.memAvailKb;
            d.memPercent = s.memPercent;
        }
        d.avgFps = fpsSamples > 0 ? Math.round(fpsSum / (float) fpsSamples) : 0;
        d.minFps = fpsSamples > 0 ? fpsMin : 0;
        d.maxFps = fpsSamples > 0 ? fpsMax : 0;
        d.history = new int[fpsHistory.size()];
        int index = 0;
        for (Integer v : fpsHistory) d.history[index++] = v;
        d.peakPowerW = peakPowerW;
        d.runtimeMs = sessionStartMs > 0
                ? SystemClock.elapsedRealtime() - sessionStartMs : 0;
        d.batteryStart = sessionStartBattery;
        if (s != null && sessionStartBattery >= 0 && s.battery >= 0) {
            d.batteryUsedPct = Math.max(0, sessionStartBattery - s.battery);
            if (sessionStartChargeUah > 0 && s.chargeCounterUah > 0) {
                d.batteryUsedMah = Math.max(0f,
                        (sessionStartChargeUah - s.chargeCounterUah) / 1000f);
            }
        }
        return d;
    }

    private static String modeName(int mode) {
        if (mode == 1) return "Standard";
        if (mode == 2) return "High";
        return "Normal";
    }

    // PerfOverlayMenuView.Listener

    @Override
    public void onDismiss() {
        closeMenu();
    }

    @Override
    public void onOverlayEnabled(boolean enabled) {
        prefs.setPerfOverlay(enabled);
        if (enabled) {
            ensureOverlayShown();
            applyPrefs();
            return;
        }
        prefs.setPerfOverlay(false);
        closeMenu();
        closeDetail();
        pauseLoopsForHidden();
        stopSelf();
    }

    @Override
    public void onMetricsChanged() {
        applyPrefs();
    }

    @Override
    public void onRefreshChanged(int ms) {
        prefs.setPerfRefreshMs(ms);
        applyPrefs();
        main.removeCallbacks(sampleTick);
        if (running && !quiet) main.post(sampleTick);
    }

    @Override
    public void onOpacityChanged(int percent) {
        prefs.setPerfOverlayAlpha(percent);
        if (panel != null) panel.setPanelAlpha(percent);
        if (menu != null) menu.setCardAlpha(percent);
    }

    @Override
    public void onScaleChanged(float newScale) {
        desiredScale = clampScale(newScale);
        scale = desiredScale;
        targetScale = desiredScale;
        applyScaleGeometry(true);
        prefs.setPerfOverlayScale(desiredScale);
        if (menu != null) menu.setSizeLabel(sizeLabel());
    }

    @Override
    public void onSizeStep(int delta) {
        desiredScale = clampScale(desiredScale + delta * 0.10f);
        scale = desiredScale;
        targetScale = desiredScale;
        applyScaleGeometry(true);
        prefs.setPerfOverlayScale(desiredScale);
        if (menu != null) menu.setSizeLabel(sizeLabel());
    }

    @Override
    public void onOverlayLocked(boolean locked) {
        overlayLocked = locked;
        prefs.setPerfOverlayLocked(locked);
        if (panel != null) panel.setLocked(locked);
    }

    @Override
    public void onPerformanceMode(int mode) {
        setPerformanceMode(mode);
    }

    @Override
    public void onResetPosition() {
        prefs.setPerfOverlayPosition(-1, -1);
        if (params != null) {
            params.x = -1;
            params.y = -1;
            clampPosition(false);
        }
    }

    @Override
    public void onEditPlacement() {
        closeMenu();
        main.post(new Runnable() {
            @Override
            public void run() {
                enterEditMode();
            }
        });
    }

    @Override
    public void onMapController() {
        if (PavoInputService.beginKeyCapture(this)) {
            closeMenu();
        } else {
            LToast.makeText(this,
                    "Controller service unavailable. Check PServer or accessibility.",
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onClearController() {
        prefs.setPerfControllerRaw("");
        LToast.makeText(this, "Controller shortcut cleared", Toast.LENGTH_SHORT).show();
        closeMenu();
    }

    @Override
    public void onMapDrawerController() {
        if (PavoInputService.beginDrawerKeyCapture(this)) {
            closeMenu();
        } else {
            LToast.makeText(this,
                    "Controller service unavailable. Check PServer or accessibility.",
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onClearDrawerController() {
        prefs.setDrawerControllerRaw("");
        LToast.makeText(this, "App drawer shortcut cleared", Toast.LENGTH_SHORT).show();
        closeMenu();
    }

    @Override
    public void onShowDetails() {
        closeMenu();
        openDetail();
    }
}
