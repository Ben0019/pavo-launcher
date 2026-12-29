package com.ben.pavo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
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
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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

    private static PerfOverlayService instance;
    private static volatile boolean quiet;
    private static boolean pendingMenuFromShortcut;
    private static boolean pendingEditFromShortcut;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Prefs prefs;
    private android.content.Context uiContext;
    private PerfSampler sampler;
    private PowerManager powerManager;
    private WindowManager windowManager;

    private FrameLayout container;
    private PerfOverlayView panel;
    private WindowManager.LayoutParams params;
    private boolean editMode;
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

    private PerfOverlayMenuView menu;
    private WindowManager.LayoutParams menuParams;
    private boolean menuOnAccessibility;

    private PerfDetailView detail;
    private WindowManager.LayoutParams detailParams;
    private boolean detailOnAccessibility;
    private boolean detailOpen;
    private static boolean pendingDetail;

    private PerfStats lastStats;
    private String sessionPkg;
    private String sessionCls;
    private String sessionLabel;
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

    private boolean running;
    private boolean hiddenForBuiltinApp;
    private boolean sampling;
    private PerfStats lastSample;
    private int touchSlop;
    /** Lower threshold for starting a drag, so the panel answers the first few px. */
    private float dragSlop;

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
            if (!running) return;
            syncMapperMode();
            main.postDelayed(this, 1500L);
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

    private final Runnable sampleTick = new Runnable() {
        @Override
        public void run() {
            if (!running || quiet) return;
            if (interacting) {
                // Dragging and pinching must not compete with a root dump.
                main.postDelayed(this, prefs.perfRefreshMs());
                return;
            }
            cleanupOldLogsIfDue();
            if (powerManager != null && !powerManager.isInteractive()) {
                main.postDelayed(this, prefs.perfRefreshMs());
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
                worker.execute(new Runnable() {
                    @Override
                    public void run() {
                        final PerfStats stats = sampler.sample(PerfOverlayService.this, wantFps);
                        if (ownApp) {
                            stats.targetPkg = getPackageName();
                            stats.targetCls = "";
                        }
                        main.post(new Runnable() {
                            @Override
                            public void run() {
                                sampling = false;
                                if (!running) return;
                                lastSample = stats;
                                updateSession(stats);
                                // Never re-lay-out the strip while a finger is
                                // down; the measure + window update can stall
                                // the first drag frame after a pinch.
                                if (running && panel != null && !interacting) {
                                    panel.update(stats);
                                    int oldW = params != null ? params.width : 0;
                                    int oldH = params != null ? params.height : 0;
                                    if (panel.horizontal()) {
                                        // The strip's width follows its text; a
                                        // changed value can change the width.
                                        measurePanel();
                                    }
                                    applyScaleGeometry(true);
                                    if (params != null && (params.width != oldW
                                            || params.height != oldH)) {
                                        try {
                                            windowManager.updateViewLayout(container, params);
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                }
                                if (detail != null) detail.update(buildDetail());
                            }
                        });
                    }
                });
            }
            main.postDelayed(this, prefs.perfRefreshMs());
        }
    };

    static void start(Context c) {
        if (!Settings.canDrawOverlays(c)) return;
        Intent i = new Intent(c, PerfOverlayService.class);
        try {
            ServiceNotifications.start(c, i);
        } catch (Throwable ignored) {
        }
    }

    static void stop(Context c) {
        try {
            c.stopService(new Intent(c, PerfOverlayService.class));
        } catch (Throwable ignored) {
        }
    }

    static void refreshIfRunning() {
        PerfOverlayService s = instance;
        if (s != null) {
            s.main.post(new Runnable() {
                @Override
                public void run() {
                    s.applyPrefs();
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
        if (s == null) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                s.main.removeCallbacks(s.sampleTick);
                if (!quiet && s.running) s.main.post(s.sampleTick);
            }
        });
    }

    static boolean isMenuOpen() {
        return instance != null && instance.menu != null;
    }

    /** Route raw controller buttons to the open overlay control menu. */
    static void handleMenuDirection(final int dir) {
        final PerfOverlayService s = instance;
        if (s == null || s.menu == null) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.menu != null) s.menu.handleControllerDirection(dir);
            }
        });
    }

    static boolean handleMenuControllerKey(String key, boolean down, boolean up,
                                           boolean repeat) {
        final PerfOverlayService s = instance;
        if (s == null || s.menu == null) return false;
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
                    if (s.menu != null) s.menu.handleControllerKey(raw, isRepeat);
                }
            });
        }
        return true;
    }

    static void resetPosition() {
        final PerfOverlayService s = instance;
        if (s == null) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.params == null) return;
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
        return s == null || s.hiddenForBuiltinApp || (s.container != null
                && s.container.getVisibility() == View.VISIBLE);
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
        if (s == null) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                s.finalizeCurrentLog();
            }
        });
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
                main.removeCallbacks(sampleTick);
                main.removeCallbacks(mapperTick);
                main.post(sampleTick);
                main.post(mapperTick);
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
        container.setVisibility(View.VISIBLE);
        applyCardTouchability();
    }

    private void hideOverlayPanel() {
        if (container == null) return;
        hiddenForBuiltinApp = false;
        if (editMode) exitEditMode();
        Haptics.key(container);
        setOverlayTouchable(false);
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
        worker.execute(new Runnable() {
            @Override
            public void run() {
                AutoPerfMode.stopForManual(PerfOverlayService.this);
                final TuneStore store = new TuneStore(PerfOverlayService.this);
                TuneConfig current = store.global();
                String profile = current == null || current.profile == null
                        || current.profile.isEmpty()
                        ? "CUSTOM" : current.profile.toUpperCase(java.util.Locale.US);
                int index = PRESET_CYCLE.length - 1;
                for (int i = 0; i < PRESET_CYCLE.length; i++) {
                    if (PRESET_CYCLE[i].equals(profile)) {
                        index = i;
                        break;
                    }
                }
                // Remember a hand-tuned setup before walking away from it.
                if ("CUSTOM".equals(profile) && current != null) store.setCustom(current);
                final String next = PRESET_CYCLE[(index + 1) % PRESET_CYCLE.length];

                PerfTuner.State state = PerfTuner.readState(PerfOverlayService.this);
                if (state == null) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            LToast.makeText(PerfOverlayService.this,
                                    "Presets need PServer", Toast.LENGTH_SHORT).show();
                        }
                    });
                    return;
                }

                if (PerfProfiles.STOCK.equals(next)) {
                    // STOCK hands CPU/GPU/governors back to the system.
                    PerfTuner.releaseClocksToSystem(PerfOverlayService.this);
                    Prefs p = new Prefs(PerfOverlayService.this);
                    TuneConfig old = store.global();
                    TuneConfig stock = TuneConfig.systemDefaults(state,
                            old != null ? old.fanMode : p.fanAppMode(),
                            old != null ? old.fanPct : p.fanManualPercent(),
                            old != null ? old.performanceMode : 0,
                            PerfProfiles.STOCK);
                    if (old != null) stock.fanSpeed = old.fanSpeed;
                    store.setGlobal(stock);
                    p.setPerfHoldEnabled(false);
                    p.clearTuneTargets();
                    PerfTuneService.stop(PerfOverlayService.this);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (container != null) Haptics.key(container);
                            if (panel != null) panel.invalidatePreset();
                            LToast.makeText(PerfOverlayService.this, next + " applied",
                                    Toast.LENGTH_SHORT).show();
                        }
                    });
                    return;
                }

                TuneConfig config;
                if ("CUSTOM".equals(next)) {
                    TuneConfig custom = store.custom();
                    if (custom == null) custom = current;
                    if (custom == null) custom = TuneConfig.fromState(state);
                    config = custom.copy();
                    config.profile = "CUSTOM";
                    if (state.efficiency != null) {
                        PerfTuner.setCpu(state.efficiency, config.p0Max, config.p0Min,
                                config.p0Gov);
                    }
                    if (state.performance != null) {
                        PerfTuner.setCpu(state.performance, config.p6Max, config.p6Min,
                                config.p6Gov);
                    }
                    if (state.gpu != null) PerfTuner.setGpu(state.gpu, config.gpuMax,
                            config.gpuMin);
                } else {
                    TuneConfig presetConfig = store.preset(next);
                    if (presetConfig != null) {
                        if (state.efficiency != null) {
                            PerfTuner.setCpu(state.efficiency, presetConfig.p0Max,
                                    presetConfig.p0Min, presetConfig.p0Gov);
                        }
                        if (state.performance != null) {
                            PerfTuner.setCpu(state.performance, presetConfig.p6Max,
                                    presetConfig.p6Min, presetConfig.p6Gov);
                        }
                        if (state.gpu != null) {
                            PerfTuner.setGpu(state.gpu, presetConfig.gpuMax,
                                    presetConfig.gpuMin);
                        }
                        config = presetConfig.copy();
                        config.profile = next;
                    } else {
                        PerfProfiles.Spec spec = PerfProfiles.get(next, state);
                        if (state.efficiency != null) {
                            PerfTuner.setCpu(state.efficiency, spec.p0Max, spec.p0Min,
                                    spec.governor);
                        }
                        if (state.performance != null) {
                            PerfTuner.setCpu(state.performance, spec.p6Max, spec.p6Min,
                                    spec.governor);
                        }
                        if (state.gpu != null) {
                            PerfTuner.setGpu(state.gpu, spec.gpuMax, spec.gpuMin);
                        }
                        config = current != null ? current.copy() : TuneConfig.fromState(state);
                        config.p0Max = spec.p0Max;
                        config.p0Min = spec.p0Min;
                        config.p0Gov = spec.governor;
                        config.p6Max = spec.p6Max;
                        config.p6Min = spec.p6Min;
                        config.p6Gov = spec.governor;
                        config.gpuMax = spec.gpuMax;
                        config.gpuMin = spec.gpuMin;
                        config.performanceMode = spec.performanceMode;
                        config.profile = next;
                    }
                }
                store.setGlobal(config);

                Prefs p = new Prefs(PerfOverlayService.this);
                // Applying a preset from the overlay is an explicit opt-in to
                // the background hold, like Quick Controls.
                p.setTunerServicesEnabled(true);
                p.setPerfHoldEnabled(true);
                p.setTuneTargets(config.p0Max, config.p0Min, config.p0Gov,
                        config.p6Max, config.p6Min, config.p6Gov,
                        config.gpuMax, config.gpuMin);
                p.setHoldMode(PerfTuner.currentMode(PerfOverlayService.this));
                if (!PerfTuneService.isRunning()) PerfTuneService.start(PerfOverlayService.this);
                if (store.hasOverrides()) PerAppTuneService.start(PerfOverlayService.this);

                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (container != null) Haptics.key(container);
                        if (panel != null) panel.invalidatePreset();
                        // LToast coalesces rapid taps into the final message.
                        LToast.makeText(PerfOverlayService.this, next + " applied",
                                Toast.LENGTH_SHORT).show();
                    }
                });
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
        container.setVisibility(View.VISIBLE);
        applyCardTouchability();
    }

    static boolean isEditMode() {
        PerfOverlayService s = instance;
        return s != null && s.editMode;
    }

    private void enterEditMode() {
        if (!running || container == null || panel == null) return;
        if (!mapperMode) {
            editMode = false;
            applyCardTouchability();
            return;
        }
        if (menu != null) closeMenu();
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
        TouchMapService.notifyModalOverlayChanged();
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
        Haptics.key(container);
        TouchMapService.notifyModalOverlayChanged();
    }

    private void syncMapperMode() {
        if (mapperCheckInFlight) return;
        mapperCheckInFlight = true;
        worker.execute(new Runnable() {
            @Override
            public void run() {
                boolean enabled = false;
                String foreground = null;
                try {
                    // Use the cached foreground package first; querying the
                    // accessibility root window every poll is expensive binder work.
                    foreground = PavoA11yService.foregroundPackage();
                    if (foreground == null) {
                        ForegroundApp.request(PerfOverlayService.this);
                        foreground = ForegroundApp.read(PerfOverlayService.this);
                    }
                    enabled = TouchMapService.isMapperEnabledForForeground(PerfOverlayService.this);
                } catch (Throwable ignored) {
                }
                final boolean now = enabled;
                final String pkg = foreground;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        mapperCheckInFlight = false;
                        if (!running) return;
                        applyMapperMode(now);
                    }
                });
            }
        });
    }

    private void applyMapperMode(boolean now) {
        // While the controls card is open the focused package is Aurora, not
        // the game behind it. Keep the menu's mapper affordances stable until
        // it closes; the next poll will update the panel.
        if (menu != null) return;
        if (now == mapperMode) return;
        mapperMode = now;
        if (!mapperMode && editMode) {
            exitEditMode();
        } else {
            applyCardTouchability();
        }
    }

    private void applyCardTouchability() {
        if (container == null || params == null) return;
        params.alpha = 1f;
        boolean touchable = (editMode || !mapperMode) && menu == null
                && container.getVisibility() == View.VISIBLE;
        if (touchable) {
            params.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        } else {
            params.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        }
        try {
            windowManager.updateViewLayout(container, params);
        } catch (Throwable ignored) {
        }
    }

    static boolean isOverlayPanelVisible() {
        PerfOverlayService s = instance;
        return s != null && s.container != null
                && s.container.getVisibility() == View.VISIBLE;
    }

    static boolean hasAnyOverlayVisible() {
        PerfOverlayService s = instance;
        return s != null && ((s.container != null
                && s.container.getVisibility() == View.VISIBLE)
                || s.menu != null || s.detail != null);
    }

    /** Close every performance overlay surface before an inbuilt app shows. */
    static void hideForApp() {
        final PerfOverlayService s = instance;
        if (s == null) return;
        // Remember that the overlay is only hidden for a built-in app's own
        // screen, so Overlay & Drawer reads it as enabled rather than OFF.
        s.hiddenForBuiltinApp = true;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.menu != null) s.closeMenu();
                if (s.detail != null) s.closeDetail();
                if (s.container != null) {
                    if (s.editMode) s.exitEditMode();
                    s.container.setVisibility(View.INVISIBLE);
                    s.applyCardTouchability();
                }
            }
        });
    }

    static void setOverlayVisible(final boolean visible) {
        final PerfOverlayService s = instance;
        if (s == null) return;
        s.hiddenForBuiltinApp = false;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                s.hiddenForBuiltinApp = false;
                if (s.container != null) {
                    if (!visible && s.editMode) s.exitEditMode();
                    s.container.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
                    s.applyCardTouchability();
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
        if (s == null) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                if (s.container == null || s.params == null) return;
                float density = s.getResources().getDisplayMetrics().density;
                int screenW = s.getResources().getDisplayMetrics().widthPixels;
                int limit = screenW - reservedPx - Math.round(8 * density);
                if (open) {
                    if (s.shiftedForPanel) return;
                    if (s.params.x + s.params.width <= limit) return;
                    s.panelHomeX = s.params.x;
                    s.panelHomeY = s.params.y;
                    s.shiftedForPanel = true;
                    s.params.x = Math.max(0, limit - s.params.width);
                    try {
                        s.windowManager.updateViewLayout(s.container, s.params);
                    } catch (Throwable ignored) {
                    }
                } else if (s.shiftedForPanel) {
                    s.shiftedForPanel = false;
                    s.params.x = s.panelHomeX;
                    s.params.y = s.panelHomeY;
                    try {
                        s.windowManager.updateViewLayout(s.container, s.params);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    static void setOverlayTouchable(final boolean touchable) {
        final PerfOverlayService s = instance;
        if (s == null) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                boolean allow = touchable && (s.editMode || !s.mapperMode)
                        && s.menu == null;
                if (s.container == null || s.params == null) return;
                if (allow) {
                    s.params.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                } else {
                    s.params.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                }
                try {
                    s.windowManager.updateViewLayout(s.container, s.params);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    static void setOverlayLocked(final boolean locked) {
        final PerfOverlayService s = instance;
        if (s == null) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                s.overlayLocked = locked;
                s.prefs.setPerfOverlayLocked(locked);
                if (s.panel != null) s.panel.setLocked(locked);
            }
        });
    }

    static void setOverlayScale(final float requested) {
        final PerfOverlayService s = instance;
        if (s == null) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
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
            if (!running || panel == null || container == null
                    || menu != null || editMode) {
                main.postDelayed(this, 30000L);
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
            if (!running || dimOverlay == null || menu != null || editMode) {
                main.postDelayed(this, 30000L);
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
            dimOverlay.animate().alpha(0f).setDuration(150L).start();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        prefs = new Prefs(this);
        uiContext = Ui.adaptiveContext(this);
        PerfSampler.cleanupCache(this);
        sampler = new PerfSampler();
        logStore = new PerfLogStore(this);
        logStore.load();
        powerManager = (PowerManager) getSystemService(POWER_SERVICE);
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        dragSlop = Math.max(Ui.dp(uiContext, 3), touchSlop * 0.3f);

        createChannel();
        if (!ServiceNotifications.hosted()) {
            startForeground(NOTIFICATION_ID, buildNotification());
            ServiceNotifications.hideLater(this, NOTIFICATION_ID);
        }

        if (!Settings.canDrawOverlays(this) || !prefs.perfOverlay()) {
            prefs.setPerfOverlay(false);
            stopSelf();
            return;
        }
        addOverlay();
        running = true;
        main.removeCallbacks(mapperTick);
        main.post(sampleTick);
        main.post(mapperTick);
        main.removeCallbacks(burnInTick);
        main.postDelayed(burnInTick, 60000L);
        scheduleOverlayDim();
        if (pendingMenuFromShortcut) {
            pendingMenuFromShortcut = false;
            main.postDelayed(new Runnable() {
                @Override
                public void run() {
                    openMenu();
                }
            }, 300);
        }
        if (pendingEditFromShortcut) {
            pendingEditFromShortcut = false;
            main.postDelayed(new Runnable() {
                @Override
                public void run() {
                    enterEditMode();
                }
            }, 300);
        }
        if (pendingDetail) {
            pendingDetail = false;
            main.postDelayed(new Runnable() {
                @Override
                public void run() {
                    openDetail();
                }
            }, 450);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (ServiceNotifications.needsForeground(intent)) {
            startForeground(NOTIFICATION_ID, buildNotification());
            ServiceNotifications.hideLater(this, NOTIFICATION_ID);
        }
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            prefs.setPerfOverlay(false);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (prefs != null && !prefs.perfOverlay()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (container == null && Settings.canDrawOverlays(this)) {
            addOverlay();
            running = true;
            main.removeCallbacks(sampleTick);
            main.removeCallbacks(mapperTick);
            main.post(sampleTick);
            main.post(mapperTick);
            main.removeCallbacks(burnInTick);
            main.postDelayed(burnInTick, 60000L);
        } else {
            applyPrefs();
            main.removeCallbacks(mapperTick);
            main.post(mapperTick);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        quiet = false;
        main.removeCallbacks(sampleTick);
        main.removeCallbacks(mapperTick);
        main.removeCallbacks(burnInTick);
        main.removeCallbacks(dimTick);
        dimOverlay = null;
        finalizeCurrentLog();
        closeMenu();
        closeDetail();
        worker.shutdownNow();
        if (container != null && windowManager != null) {
            try {
                windowManager.removeView(container);
            } catch (Throwable ignored) {
            }
            container = null;
            panel = null;
        }
        if (instance == this) instance = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (container != null) container.post(new Runnable() {
            @Override
            public void run() {
                applyScaleGeometry(false);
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
        if (container != null) return;
        baseWidthPx = Ui.dp(uiContext, prefs.perfOverlayHorizontal()
                ? BASE_WIDTH_DP : BASE_WIDTH_DP + 30);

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
        panel.setScaleX(1f);
        panel.setScaleY(1f);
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
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        params = new WindowManager.LayoutParams(
                Math.round(baseWidthPx * scale),
                Math.round(baseHeightPx * scale),
                type, flags, PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.alpha = 1f;
        params.setTitle("Pavo performance overlay");
        if (Build.VERSION.SDK_INT >= 28) {
            params.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        params.x = prefs.perfOverlayX();
        params.y = prefs.perfOverlayY();
        try {
            windowManager.addView(container, params);
        } catch (Throwable t) {
            android.util.Log.w("AuroraPerf", "addOverlay failed", t);
            container = null;
            panel = null;
            return;
        }
        container.post(new Runnable() {
            @Override
            public void run() {
                if (panel != null && panel.horizontal()) {
                    // A strip is wide; start it centred at the top so nothing is
                    // cut off by the position saved for the vertical panel.
                    int sw = Math.max(
                            getResources().getDisplayMetrics().widthPixels,
                            getResources().getDisplayMetrics().heightPixels);
                    params.x = Math.max(0, (sw - params.width) / 2);
                    params.y = Ui.dp(uiContext, 16);
                    try {
                        windowManager.updateViewLayout(container, params);
                    } catch (Throwable ignored) {
                    }
                }
                clampPosition(false);
            }
        });
        applyCardTouchability();
    }

    private void measurePanel() {
        if (panel == null) return;
        // Visibility toggles change the strip width; make sure the measure pass
        // is not served from a cached layout.
        panel.forceLayout();
        if (panel.horizontal()) {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            try {
                windowManager.getDefaultDisplay().getRealMetrics(dm);
            } catch (Throwable ignored) {
            }
            int screenMax = Math.max(dm.widthPixels, dm.heightPixels);
            if (screenMax <= 0) screenMax = Math.max(
                    getResources().getDisplayMetrics().widthPixels,
                    getResources().getDisplayMetrics().heightPixels);
            int maxW = Math.max(Ui.dp(uiContext, 320), screenMax - Ui.dp(uiContext, 24));
            panel.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            baseWidthPx = Math.max(Ui.dp(uiContext, 260),
                    Math.min(maxW, panel.getMeasuredWidth()));
            // Re-measure at the capped width so a long metric row wraps to its
            // second line and the window height follows it.
            panel.measure(View.MeasureSpec.makeMeasureSpec(baseWidthPx,
                            View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            baseHeightPx = Math.max(Ui.dp(uiContext, 34), panel.getMeasuredHeight());
        } else {
            int widthSpec = View.MeasureSpec.makeMeasureSpec(baseWidthPx, View.MeasureSpec.EXACTLY);
            panel.measure(widthSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            baseHeightPx = Math.max(Ui.dp(uiContext, 120), panel.getMeasuredHeight());
        }
        FrameLayout.LayoutParams lp = panel.getLayoutParams() instanceof FrameLayout.LayoutParams
                ? (FrameLayout.LayoutParams) panel.getLayoutParams() : null;
        if (lp == null) {
            lp = new FrameLayout.LayoutParams(baseWidthPx, baseHeightPx);
            panel.setLayoutParams(lp);
        } else {
            lp.width = baseWidthPx;
            lp.height = baseHeightPx;
        }
        // Mutating the params alone does not trigger a layout pass.
        panel.setLayoutParams(lp);
    }

    /** Real screen size, independent of the configuration the service last saw. */
    private int screenWidthPx() {
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        try {
            windowManager.getDefaultDisplay().getRealMetrics(dm);
        } catch (Throwable ignored) {
        }
        int w = dm.widthPixels > 0 ? dm.widthPixels
                : getResources().getDisplayMetrics().widthPixels;
        int h = dm.heightPixels > 0 ? dm.heightPixels
                : getResources().getDisplayMetrics().heightPixels;
        return Math.max(w, h);
    }

    private int screenHeightPx() {
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        try {
            windowManager.getDefaultDisplay().getRealMetrics(dm);
        } catch (Throwable ignored) {
        }
        int w = dm.widthPixels > 0 ? dm.widthPixels
                : getResources().getDisplayMetrics().widthPixels;
        int h = dm.heightPixels > 0 ? dm.heightPixels
                : getResources().getDisplayMetrics().heightPixels;
        return Math.min(w, h);
    }

    private float clampScale(float wanted) {
        int sw = screenWidthPx();
        int sh = screenHeightPx();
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
        panel.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int nw = Math.max(Ui.dp(uiContext, 96), panel.getMeasuredWidth());
        int nh = Math.max(Ui.dp(uiContext, 40), panel.getMeasuredHeight());
        // Keep the panel to a sensible share of a handheld display: wide
        // enough for the ledger, never so tall that it swallows the game.
        float fitW = (screenWidthPx() * 0.42f) / (float) nw;
        float fitH = (screenHeightPx() * 0.70f) / (float) nh;
        float fit = Math.max(0.55f, Math.min(1.8f, Math.min(fitW, fitH)));
        if (scale > fit) scale = fit;
        FrameLayout.LayoutParams plp = panel.getLayoutParams()
                instanceof FrameLayout.LayoutParams
                ? (FrameLayout.LayoutParams) panel.getLayoutParams() : null;
        if (plp == null) plp = new FrameLayout.LayoutParams(nw, nh);
        if (plp.width != nw || plp.height != nh) {
            plp.width = nw;
            plp.height = nh;
            panel.setLayoutParams(plp);
        }
        panel.setScaleX(scale);
        panel.setScaleY(scale);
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
        panel.setScaleX(render);
        panel.setScaleY(render);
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
        if (!running || container == null || params == null) return;
        boolean toStrip = prefs.perfOverlayHorizontal();
        int oldCx = params.x + params.width / 2;
        int oldCy = params.y + params.height / 2;
        if (panel != null) {
            panel.animate().cancel();
            container.removeView(panel);
        }
        baseWidthPx = Ui.dp(uiContext, toStrip ? BASE_WIDTH_DP : BASE_WIDTH_DP + 30);
        panel = new PerfOverlayView(uiContext);
        overlayLocked = prefs.perfOverlayLocked();
        panel.applyPrefs(prefs);
        if (lastSample != null) panel.update(lastSample);
        panel.setLocked(overlayLocked);
        panel.setPanelAlpha(prefs.perfOverlayAlpha());
        panel.setPivotX(0f);
        panel.setPivotY(0f);
        desiredScale = clampScale(prefs.perfOverlayScale());
        scale = desiredScale;
        targetScale = desiredScale;
        container.addView(panel, 0, new FrameLayout.LayoutParams(baseWidthPx, baseHeightPx));
        panel.setAlpha(0f);
        measurePanel();
        int[] size = scaledWindowSize();
        params.width = size[0];
        params.height = size[1];
        if (toStrip) {
            params.x = Math.max(0, (screenWidthPx() - size[0]) / 2);
            params.y = Ui.dp(uiContext, 16);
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
        final float render = size[2] / 1000f;
        panel.setScaleX(render * 0.90f);
        panel.setScaleY(render * 0.90f);
        clampPosition(false);
        try {
            windowManager.updateViewLayout(container, params);
        } catch (Throwable ignored) {
        }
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
        panel.applyPrefs(prefs);
        panel.setPanelAlpha(prefs.perfOverlayAlpha());
        measurePanel();
        // In strip mode the width follows the visible metrics, so keep it centred
        // instead of leaving it pinned by its left edge.
        applyScaleGeometry(panel.horizontal());
        if (container != null) {
            try {
                windowManager.updateViewLayout(container, params);
            } catch (Throwable ignored) {
            }
        }
    }

    private boolean overlayTouch(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (menu != null) return false;
                if (panel != null) {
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
            panel.setScaleX(render);
            panel.setScaleY(render);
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
            panel.setScaleX(render);
            panel.setScaleY(render);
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
            if (container == null || params == null) return;
            params.x = pendingX;
            params.y = pendingY;
            try {
                windowManager.updateViewLayout(container, params);
            } catch (Throwable ignored) {
            }
        }
    };

    private void moveTo(int x, int y) {
        if (container == null || params == null) return;
        int sw = screenWidthPx();
        int sh = screenHeightPx();
        pendingX = Math.max(0, Math.min(x, Math.max(0, sw - params.width)));
        pendingY = Math.max(0, Math.min(y, Math.max(0, sh - params.height)));
        if (!moveScheduled) {
            moveScheduled = true;
            main.post(applyMove);
        }
    }

    private void clampPosition(boolean save) {
        if (container == null || params == null) return;
        int sw = screenWidthPx();
        int sh = screenHeightPx();
        if (params.x < 0) params.x = Math.max(0, sw - params.width - Ui.dp(uiContext, 16));
        if (params.y < 0) params.y = Ui.dp(uiContext, 90);
        params.x = Math.max(0, Math.min(params.x, Math.max(0, sw - params.width)));
        params.y = Math.max(0, Math.min(params.y, Math.max(0, sh - params.height)));
        try {
            windowManager.updateViewLayout(container, params);
        } catch (Throwable ignored) {
        }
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
        if (menu != null || !running) return;
        if (editMode) exitEditMode();
        Haptics.longPress(container);
        int mode = currentPerformanceMode();
        // Show the controls immediately with the neutral clear-glass card; the
        // live backdrop is attached asynchronously below. Capturing the screen
        // synchronously here blocked the menu for up to a second.
        menu = new PerfOverlayMenuView(uiContext, copyBackdrop(lastPanelBackdrop),
                prefs, mode, scale, this);
        captureMenuBackdrop(menu);
        menu.setMapperMode(mapperMode);
        menu.setSizeLabel(sizeLabel());
        menu.blockTouchesFor(650);
        setOverlayTouchable(false);
        int type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY;
        menuParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        menuParams.gravity = Gravity.TOP | Gravity.START;
        menuParams.setTitle("Pavo performance controls");
        // The GlassPanel card samples a blurred backdrop itself; no window-wide blur.
        // Prefer the accessibility-overlay layer: it is trusted, sits above application
        // overlays and is not subject to other apps' hide/occlude-untrusted-overlays policy.
        menuOnAccessibility = PavoA11yService.addAccessibilityOverlay(menu, menuParams);
        if (!menuOnAccessibility) {
            menuParams.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            try {
                windowManager.addView(menu, menuParams);
            } catch (Throwable ignored) {
                menu = null;
                menuParams = null;
            }
        }
        if (menu == null) {
            setOverlayTouchable(true);
        } else {
            TouchMapService.notifyModalOverlayChanged();
            menu.post(new Runnable() {
                @Override
                public void run() {
                    if (menu != null) menu.requestFocus();
                }
            });
        }
    }

    private void closeMenu() {
        Haptics.key(container);
        if (menu != null) {
            if (menuOnAccessibility) {
                PavoA11yService.removeAccessibilityOverlay(menu);
            } else if (windowManager != null) {
                try {
                    windowManager.removeView(menu);
                } catch (Throwable ignored) {
                }
            }
            menu = null;
            menuParams = null;
            menuOnAccessibility = false;
        }
        applyCardTouchability();
        TouchMapService.notifyModalOverlayChanged();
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
        worker.execute(new Runnable() {
            @Override
            public void run() {
                boolean ok = PerfTuner.Root.writeOk(
                        "settings put system performance_mode " + mode
                                + "; setprop persist.vendor.debug.mode " + mode);
                if (ok) PerfTuner.applyModeClocks(PerfOverlayService.this, mode);
                final boolean success = ok;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (success) {
                            LToast.makeText(PerfOverlayService.this,
                                    "Performance mode: " + modeName(mode),
                                    Toast.LENGTH_SHORT).show();
                            closeMenu();
                        } else {
                            if (menu != null) {
                                menu.setPerformanceMode(currentPerformanceMode());
                            }
                            LToast.makeText(PerfOverlayService.this,
                                    "Performance mode needs PServer",
                                    Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }
        });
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
                                if (menu == target) {
                                    target.setBackdrop(backdrop);
                                } else if (backdrop != null && backdrop.bitmap != null) {
                                    backdrop.bitmap.recycle();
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
        if (detail != null || !running) return;
        detailOpen = true;
        detail = new PerfDetailView(uiContext, new Runnable() {
            @Override
            public void run() {
                closeDetail();
            }
        });
        detail.update(buildDetail());
        int type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY;
        detailParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        detailParams.gravity = Gravity.TOP | Gravity.START;
        detailParams.setTitle("Pavo performance details");
        Ui.blurWindow(detailParams, this, 30);
        detailOnAccessibility = PavoA11yService.addAccessibilityOverlay(detail, detailParams);
        if (!detailOnAccessibility) {
            detailParams.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            try {
                windowManager.addView(detail, detailParams);
            } catch (Throwable t) {
                detail = null;
                detailParams = null;
                detailOpen = false;
                LToast.makeText(this, "Could not open performance details",
                        Toast.LENGTH_SHORT).show();
            }
        }
        updateSession(lastStats);
        if (detail != null) detail.update(buildDetail());
    }

    private void closeDetail() {
        if (detail != null) {
            if (detailOnAccessibility) {
                PavoA11yService.removeAccessibilityOverlay(detail);
            } else if (windowManager != null) {
                try {
                    windowManager.removeView(detail);
                } catch (Throwable ignored) {
                }
            }
            detail = null;
            detailParams = null;
            detailOnAccessibility = false;
        }
        detailOpen = false;
    }

    /** Keep roughly two minutes of FPS history, independent of the refresh interval. */
    private int historyCapacity() {
        int ms = Math.max(250, Math.min(10000, prefs.perfRefreshMs()));
        return Math.max(12, Math.min(480, Math.round(120_000f / ms)));
    }

    private void updateSession(PerfStats s) {
        if (s == null) return;
        boolean changed = s.targetPkg != null && !s.targetPkg.isEmpty()
                && (!s.targetPkg.equals(sessionPkg)
                || (s.targetCls != null && !s.targetCls.equals(sessionCls)));
        if (changed) {
            finalizeCurrentLog();
            sessionPkg = s.targetPkg;
            sessionCls = s.targetCls;
            sessionLabel = labelFor(s.targetPkg);
            sessionStartMs = SystemClock.elapsedRealtime();
            sessionStartBattery = s.battery;
            sessionStartChargeUah = s.chargeCounterUah;
            fpsSamples = 0;
            fpsSum = 0;
            fpsMin = Integer.MAX_VALUE;
            fpsMax = 0;
            peakPowerW = 0f;
            fpsHistory.clear();
            // The overlay is persistent; refresh the frozen card sample when the
            // app underneath changes instead of keeping the home snapshot forever.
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

        if (currentLog == null && s.targetPkg != null && !isOwnPackage(s.targetPkg)
                && prefs.perfLogging()) {
            startLog(s);
        }
        if (currentLog != null) updateLog(s);
    }

    private boolean isOwnPackage(String pkg) {
        return pkg != null && pkg.equals(getPackageName());
    }


    private void startLog(PerfStats s) {
        currentLog = new PerfLogEntry();
        currentLog.id = System.currentTimeMillis();
        currentLog.startMs = currentLog.id;
        currentLog.endMs = currentLog.id;
        currentLog.appLabel = sessionLabel == null ? s.targetPkg : sessionLabel;
        currentLog.pkg = s.targetPkg == null ? "" : s.targetPkg;
        currentLog.cls = s.targetCls == null ? "" : s.targetCls;
        currentLog.batteryStart = s.battery;
        currentLog.batteryEnd = s.battery;
        currentLog.chargeStartUah = s.chargeCounterUah;
        lastLogSaveMs = 0L;
    }

    private void updateLog(PerfStats s) {
        if (currentLog == null) return;
        long now = System.currentTimeMillis();
        currentLog.endMs = now;
        currentLog.durationMs = Math.max(0, now - currentLog.startMs);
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
        int cap = historyCapacity();
        while (currentLog.cpuTempHistory.size() > cap) currentLog.cpuTempHistory.remove(0);
        while (currentLog.gpuTempHistory.size() > cap) currentLog.gpuTempHistory.remove(0);
        while (currentLog.cpuUsageHistory.size() > cap) currentLog.cpuUsageHistory.remove(0);
        while (currentLog.gpuUsageHistory.size() > cap) currentLog.gpuUsageHistory.remove(0);
        currentLog.cpuUsageSum += s.cpuUsage;
        currentLog.gpuUsageSum += s.gpuUsage;
        currentLog.usageSamples++;
        if (throttleRank(s.throttle) > throttleRank(currentLog.throttle)) {
            currentLog.throttle = s.throttle;
        }
        currentLog.batteryEnd = s.battery;
        if (currentLog.batteryStart >= 0 && s.battery >= 0) {
            currentLog.batteryUsedPct = Math.max(0,
                    currentLog.batteryStart - s.battery);
        }
        if (currentLog.chargeStartUah > 0 && s.chargeCounterUah > 0) {
            currentLog.batteryUsedMah = Math.max(0f,
                    (currentLog.chargeStartUah - s.chargeCounterUah) / 1000f);
        }
        currentLog.appRamKb = Math.max(currentLog.appRamKb, s.appRamKb);
        currentLog.memPercent = Math.max(currentLog.memPercent, s.memPercent);

        if (now - lastLogSaveMs >= 15_000L) {
            lastLogSaveMs = now;
            if (logStore != null) {
                logStore.addOrUpdate(currentLog);
                logStore.save();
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

    private void finalizeCurrentLog() {
        if (currentLog == null) return;
        if (currentLog.samples > 0 && currentLog.durationMs >= 250L) {
            if (currentLog.fpsSamples > 0) {
                currentLog.avgFps = Math.round(currentLog.fpsSum
                        / (float) currentLog.fpsSamples);
                currentLog.minFps = currentLog.minFps == 0
                        ? currentLog.avgFps : currentLog.minFps;
            }
            if (currentLog.powerSamples > 0) {
                currentLog.avgPowerW = currentLog.powerSum
                        / (float) currentLog.powerSamples;
            }
            if (currentLog.usageSamples > 0) {
                currentLog.avgCpuUsage = Math.round(currentLog.cpuUsageSum
                        / (float) currentLog.usageSamples);
                currentLog.avgGpuUsage = Math.round(currentLog.gpuUsageSum
                        / (float) currentLog.usageSamples);
            }
            if (logStore != null) {
                logStore.addOrUpdate(currentLog);
                logStore.save();
            }
        }
        currentLog = null;
    }

    private static int throttleRank(String value) {
        if ("THERMAL".equals(value)) return 3;
        if ("CPU CAP".equals(value) || "GPU CAP".equals(value)) return 2;
        return 0;
    }

    private String labelFor(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "No foreground app";
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence label = pm.getApplicationLabel(ai);
            if (label != null && label.length() > 0) return label.toString();
        } catch (Throwable ignored) {
        }
        return pkg;
    }

    private PerfDetailData buildDetail() {
        PerfDetailData d = new PerfDetailData();
        d.appLabel = sessionLabel == null ? "No foreground app" : sessionLabel;
        d.pkg = sessionPkg == null ? "" : sessionPkg;
        d.cls = sessionCls == null ? "" : sessionCls;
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
        if (enabled) return;
        prefs.setPerfOverlay(false);
        closeMenu();
        closeDetail();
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
        try {
            windowManager.updateViewLayout(container, params);
        } catch (Throwable ignored) {
        }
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
