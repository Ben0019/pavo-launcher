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
import android.content.res.Configuration;
import android.graphics.PixelFormat;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;

/**
 * PServer-backed controller and floating-drawer service.
 *
 * The native remapper is launched by PServerBinder (su is only a fallback) and
 * sends raw controller buttons over an abstract local socket.  This service
 * consumes those events, runs the mapped shortcuts, and hosts the floating
 * drawer.  It does not require the accessibility service.  Accessibility is
 * still used, when available, for its trusted overlay layer.
 */
public final class PavoInputService extends Service {

    private android.content.Context uiContext;

    private static final String CHANNEL = "aurora_controller";
    private static final int NOTIFICATION_ID = 0x415552;

    private static PavoInputService instance;
    private static volatile boolean socketReady;
    private static volatile boolean remapUiActive;
    private static volatile PavoA11yService.VisualListener visualListener;
    private static volatile boolean pendingDrawerToggle;
    private static volatile boolean pendingDrawerStyle;

    /** Shorter than the 450 ms recents hold, so a hold never also taps. */
    private static final long MAPPED_HOLD_MS = 300L;
    private static final int CAPTURE_PERF = 0;
    private static final int CAPTURE_DRAWER = 1;
    private static final int CAPTURE_PERFLOG = 2;
    private static final int CAPTURE_PERF_COMBO = 3;
    private static final int CAPTURE_DRAWER_COMBO = 4;
    private static final int CAPTURE_QUICK = 5;
    private static final int CAPTURE_QUICK_COMBO = 6;
    private static final int CAPTURE_RECENTS_LONG = 7;
    private static final int CAPTURE_RECENTS_SHORT = 8;
    private static volatile boolean capturing;
    private static volatile int captureTarget = CAPTURE_PERF;
    private static volatile long captureDeadline;
    private static volatile String comboCaptureFirst;

    private final java.util.Set<String> comboDown = new java.util.LinkedHashSet<>();
    private final java.util.Set<String> comboConsumed = new java.util.LinkedHashSet<>();
    private long comboLastAt;
    private float quickStickX;
    private float quickStickY;
    private String recentsDown;
    private boolean recentsLongFired;

    private final Runnable recentsHold = new Runnable() {
        @Override
        public void run() {
            if (recentsDown == null) return;
            recentsLongFired = true;
            PavoA11yService.toggleRecents(PavoInputService.this);
        }
    };
    private float quickHatX;
    private float quickHatY;

    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean running;
    private LocalSocket socket;
    private BufferedWriter writer;
    private BufferedReader reader;
    private Thread socketThread;
    private volatile boolean swallowWanted;
    private static volatile boolean panelWanted;
    private static volatile boolean accessibilityDrawerVisible;
    private long lastEnsureAt;

    private WindowManager windowManager;
    private AppDrawerOverlayView drawerOverlay;
    private WindowManager.LayoutParams drawerOverlayParams;
    private boolean drawerOnAccessibility;
    private boolean drawerOpening;
    private boolean drawerMapperMode;
    private volatile boolean drawerOverlayVisible;
    private volatile boolean destroyed;
    private volatile int drawerCaptureGeneration;
    private boolean drawerHiding;
    private BroadcastReceiver screenOffReceiver;

    private String swallowCaptureUp;
    private long swallowCaptureDeadline;
    private String mappedDown;
    private boolean mappedLongFired;
    private String drawerMappedDown;
    private boolean drawerLongFired;
    private String perfLogMappedDown;
    private boolean perfLogLongFired;
    private boolean perfShortcutShownOnDown;
    private boolean drawerShortcutShownOnDown;

    private volatile float drawerStickX;
    private volatile float drawerStickY;
    private volatile int drawerStickAxis;
    private volatile int drawerStickDir = -1;
    private volatile int drawerStickHeld = -1;
    private volatile float drawerFastY;
    private volatile int drawerFastHeld = -1;
    private long lastDrawerNavAt;
    private long lastDpadNavAt;
    private long lastHatNavAt;
    private int drawerHatX;
    private int drawerHatY;
    private int drawerHatDir = -1;
    private long drawerHoldStartedAt;
    private int drawerHoldDir = -1;
    private boolean drawerSelectDown;
    private boolean drawerSelectLongFired;
    private final Runnable drawerSelectLongPress = new Runnable() {
        @Override
        public void run() {
            if (!drawerSelectDown || drawerOverlay == null) return;
            drawerSelectLongFired = true;
            drawerOverlay.onControllerLongSelect();
        }
    };

    private final Runnable drawerHatRepeat = new Runnable() {
        @Override
        public void run() {
            if (!drawerOverlayVisible || drawerHatDir < 0) return;
            noteDrawerHold(drawerHatDir);
            boolean submenu = drawerOverlay != null && drawerOverlay.isSubmenuVisible();
            int steps = submenu ? 1 : drawerRepeatSteps();
            long delay = submenu ? 70L : drawerRepeatDelay();
            moveFloatingDrawer(drawerHatDir, steps);
            main.postDelayed(this, delay);
        }
    };

    private final Runnable drawerStickRepeat = new Runnable() {
        @Override
        public void run() {
            if (!drawerOverlayVisible || drawerStickHeld < 0) return;
            drawerStickDir = drawerStickHeld;
            noteDrawerHold(drawerStickHeld);
            boolean submenu = drawerOverlay != null && drawerOverlay.isSubmenuVisible();
            int steps = submenu ? 1 : drawerRepeatSteps();
            long delay = submenu ? 70L : drawerRepeatDelay();
            moveFloatingDrawer(drawerStickHeld, steps);
            main.postDelayed(this, delay);
        }
    };

    private final Runnable drawerFastRepeat = new Runnable() {
        @Override
        public void run() {
            if (!drawerOverlayVisible || drawerFastHeld < 0 || drawerFastHeld < 2) return;
            if (drawerOverlay == null || drawerHandledInWindow()) return;
            int steps = Math.abs(drawerFastY) > 0.60f ? 2 : 1;
            drawerOverlay.onControllerScroll(drawerFastHeld == 2 ? -1 : 1, steps);
            main.postDelayed(this, 28L);
        }
    };

    private final Runnable captureTimeout = new Runnable() {
        @Override
        public void run() {
            if (!capturing) return;
            if (SystemClock.uptimeMillis() < captureDeadline) {
                main.postDelayed(this, 250L);
                return;
            }
            capturing = false;
            LToast.makeText(PavoInputService.this,
                    "No controller button detected", Toast.LENGTH_SHORT).show();
        }
    };

    /** A hold on the performance shortcut opens the overlay control menu. */
    private final Runnable mappedLongPress = new Runnable() {
        @Override
        public void run() {
            if (mappedDown == null) return;
            mappedLongFired = true;
            Haptics.longPress(PavoInputService.this);
            PerfOverlayService.showMenuFromShortcut(PavoInputService.this);
        }
    };

    private final Runnable perfLogLongPress = new Runnable() {
        @Override
        public void run() {
            if (perfLogMappedDown == null) return;
            perfLogLongFired = true;
            Haptics.longPress(PavoInputService.this);
            PerfLogActivity.showOptionsFromShortcut();
        }
    };

    private final Runnable drawerLongPress = new Runnable() {
        @Override
        public void run() {
            if (drawerMappedDown == null) return;
            drawerLongFired = true;
            Haptics.longPress(PavoInputService.this);
            showDrawerStyleFromShortcut();
        }
    };

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    static boolean shouldRun(Context c) {
        if (c == null) return false;
        // Without the OEM privileged service there is no controller daemon to
        // connect to; don't keep an FGS alive retrying forever.
        if (!PServer.available()) return false;
        Prefs prefs = new Prefs(c);
        return !prefs.perfControllerRaw().isEmpty()
                || !prefs.drawerControllerRaw().isEmpty()
                || !prefs.perfLogControllerRaw().isEmpty()
                || !prefs.quickControllerRaw().isEmpty()
                || !prefs.quickCombo().isEmpty()
                || !prefs.perfCombo().isEmpty()
                || !prefs.drawerCombo().isEmpty()
                || !prefs.recentsLongRaw().isEmpty()
                || !prefs.recentsShortRaw().isEmpty()
                // A capture needs the listener even when nothing is mapped yet.
                || capturing
                // The quick panel or a performance menu/detail swallows controller input.
                || panelWanted
                || PerfOverlayService.isInputModal();
    }

    static void ensureStarted(Context c) {
        if (!shouldRun(c)) return;
        try {
            Intent intent = new Intent(c, PavoInputService.class);
            ServiceNotifications.start(c, intent);
        } catch (Throwable ignored) {
        }
    }

    static void stop(Context c) {
        if (c == null) return;
        try {
            c.stopService(new Intent(c, PavoInputService.class));
        } catch (Throwable ignored) {
        }
    }

    static boolean isReady() {
        return instance != null && socketReady;
    }

    static boolean isActive() {
        return instance != null;
    }

    /**
     * Android's Generic.kcm maps BUTTON_C/BUTTON_Z to a DPAD_CENTER fallback
     * when an app does not consume them, which clicks the highlighted item.
     * Pavo's raw evdev shortcuts still see these keys, so consume the system
     * KeyEvent whenever the button is assigned to a Pavo shortcut.
     */
    static boolean isSystemFallbackButton(Context c, KeyEvent event) {
        if (c == null || event == null) return false;
        int raw = ControllerMapConfig.rawFor(event);
        if (raw != 306 && raw != 309) return false;
        String key = RootlessUinput.linuxLabel(raw);
        return key != null && new Prefs(c).isControllerShortcut(key);
    }

    static boolean isFloatingDrawerVisible() {
        PavoInputService s = instance;
        return s != null && s.drawerOverlayVisible;
    }

    static void setRemapUiActive(boolean active) {
        remapUiActive = active;
    }

    static boolean isRemapUiActive() {
        return remapUiActive;
    }

    static void setVisualListener(PavoA11yService.VisualListener listener) {
        visualListener = listener;
    }

    static void toggleFloatingDrawerFromShortcut(Context c) {
        if (c == null) return;
        ensureStarted(c);
        PavoInputService s = instance;
        if (s == null) {
            pendingDrawerToggle = true;
        } else {
            s.main.post(new Runnable() {
                @Override
                public void run() {
                    s.toggleDrawerOverlay();
                }
            });
        }
    }

    static void showFloatingDrawerStyleFromShortcut(Context c) {
        if (c == null) return;
        ensureStarted(c);
        PavoInputService s = instance;
        if (s == null) {
            pendingDrawerStyle = true;
        } else {
            s.main.post(new Runnable() {
                @Override
                public void run() {
                    s.showDrawerStyleFromShortcut();
                }
            });
        }
    }

    static boolean beginKeyCapture(Context c) {
        return beginCapture(c, CAPTURE_PERF);
    }

    static boolean beginDrawerKeyCapture(Context c) {
        return beginCapture(c, CAPTURE_DRAWER);
    }

    static boolean beginPerfLogKeyCapture(Context c) {
        return beginCapture(c, CAPTURE_PERFLOG);
    }

    static boolean beginQuickKeyCapture(Context c) {
        return beginCapture(c, CAPTURE_QUICK);
    }

    static boolean beginQuickComboCapture(Context c) {
        return beginCapture(c, CAPTURE_QUICK_COMBO);
    }

    static boolean beginOverlayComboCapture(Context c) {
        return beginCapture(c, CAPTURE_PERF_COMBO);
    }

    static boolean beginDrawerComboCapture(Context c) {
        return beginCapture(c, CAPTURE_DRAWER_COMBO);
    }

    static boolean beginRecentsLongCapture(Context c) {
        return beginCapture(c, CAPTURE_RECENTS_LONG);
    }

    static boolean beginRecentsShortCapture(Context c) {
        return beginCapture(c, CAPTURE_RECENTS_SHORT);
    }

    private static boolean beginCapture(final Context context, final int target) {
        if (context == null) return false;
        captureTarget = target;
        capturing = true;
        captureDeadline = SystemClock.uptimeMillis() + 5000L;
        ensureStarted(context);
        PavoInputService s = instance;
        if (s != null) {
            s.main.removeCallbacks(s.captureTimeout);
            s.main.postDelayed(s.captureTimeout, 5200L);
        }
        comboCaptureFirst = null;
        LToast.makeText(context, target == CAPTURE_PERF_COMBO
                ? "Press two controller buttons for the overlay"
                : target == CAPTURE_DRAWER_COMBO
                ? "Press two controller buttons for the app drawer"
                : target == CAPTURE_QUICK_COMBO
                ? "Press two controller buttons for quick controls"
                : target == CAPTURE_DRAWER
                ? "Press a controller button for the app drawer"
                : target == CAPTURE_QUICK
                ? "Press a controller button for quick controls"
                : target == CAPTURE_PERFLOG
                ? "Press a controller button to open Perf Log options"
                : target == CAPTURE_RECENTS_LONG
                ? "Hold this button to open recents"
                : target == CAPTURE_RECENTS_SHORT
                ? "Tap this button to open recents"
                : "Press a controller button for the overlay", Toast.LENGTH_LONG).show();
        return true;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        uiContext = Ui.adaptiveContext(this);
        running = true;
        destroyed = false;
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        registerScreenOffReceiver();
        QuickPanelEdgeHandle.attach(getApplicationContext());
        createChannel();
        if (!ServiceNotifications.hosted()) {
            startForeground(NOTIFICATION_ID, buildNotification("Controller shortcuts starting"));
            ServiceNotifications.hideLater(this, NOTIFICATION_ID);
        }
        if (!TouchMapManager.isRunning(this)
                && !TouchMapManager.isStarting()
                && !TouchMapService.isMapperEnabledForForeground(this)) {
            ControllerRemapManager.ensureInputDaemon(this);
        }
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (pendingDrawerStyle) {
                    pendingDrawerStyle = false;
                    pendingDrawerToggle = false;
                    showDrawerStyleFromShortcut();
                } else if (pendingDrawerToggle) {
                    pendingDrawerToggle = false;
                    toggleDrawerOverlay();
                }
            }
        }, 250L);
        socketThread = new Thread(new Runnable() {
            @Override
            public void run() {
                connectLoop();
            }
        }, "PavoControllerSocket");
        socketThread.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Every startForegroundService() call needs a fresh startForeground()
        // inside the five-second window, even when the earlier row was hidden.
        if (ServiceNotifications.needsForeground(intent)) {
            startForeground(NOTIFICATION_ID,
                    buildNotification("Controller shortcuts"));
            ServiceNotifications.hideLater(this, NOTIFICATION_ID);
        }
        if (!shouldRun(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        QuickPanelEdgeHandle.attach(getApplicationContext());
        if (!TouchMapManager.isRunning(this)
                && !TouchMapManager.isStarting()
                && !TouchMapService.isMapperEnabledForForeground(this)) {
            ControllerRemapManager.ensureInputDaemon(this);
        }
        return START_STICKY;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (drawerOverlay != null) {
            try {
                drawerOverlay.dispatchConfigurationChanged(newConfig);
            } catch (Throwable ignored) {
            }
        }
        QuickPanelHost.dismiss();
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        running = false;
        cancelDrawerCapture();
        hideDrawerOverlay();
        QuickPanelHost.dismiss();
        unregisterScreenOffReceiver();
        closeSocket();
        main.removeCallbacksAndMessages(null);
        instance = null;
        socketReady = false;
        ControllerRemapManager.setDrawerL3R3Blocked(this, false);
        capturing = false;
        captureDeadline = 0L;
        swallowWanted = false;
        panelWanted = false;
        pendingDrawerToggle = false;
        pendingDrawerStyle = false;
        super.onDestroy();
    }

    private void registerScreenOffReceiver() {
        if (screenOffReceiver != null) return;
        screenOffReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || !Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                    return;
                }
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        cancelDrawerCapture();
                        if (QuickPanelHost.isVisible()) QuickPanelHost.dismiss();
                        hideDrawerOverlay();
                    }
                });
            }
        };
        try {
            registerReceiver(screenOffReceiver, new IntentFilter(Intent.ACTION_SCREEN_OFF));
        } catch (Throwable ignored) {
            screenOffReceiver = null;
        }
    }

    private void unregisterScreenOffReceiver() {
        if (screenOffReceiver == null) return;
        try {
            unregisterReceiver(screenOffReceiver);
        } catch (Throwable ignored) {
        }
        screenOffReceiver = null;
    }

    static void onScreenOff() {
        final PavoInputService s = instance;
        if (s == null) return;
        Runnable r = new Runnable() {
            @Override
            public void run() {
                s.cancelDrawerCapture();
                if (QuickPanelHost.isVisible()) QuickPanelHost.dismiss();
                s.hideDrawerOverlay();
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else s.main.post(r);
    }

    /** Close any drawer owned by this service before another modal surface opens. */
    static void hideFloatingDrawerForModal() {
        final PavoInputService s = instance;
        if (s == null) return;
        Runnable r = new Runnable() {
            @Override
            public void run() {
                s.cancelDrawerCapture();
                s.hideDrawerOverlay();
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else s.main.post(r);
    }

    /** System Back/Home closes the drawer even while its window is not focusable. */
    static void dismissFloatingDrawerForSystemKey() {
        hideFloatingDrawerForModal();
    }

    /** Called by the accessibility layer when it tears down its owned overlays. */
    static void onAccessibilityServiceLost() {
        final PavoInputService s = instance;
        if (s == null) return;
        Runnable r = new Runnable() {
            @Override
            public void run() {
                if (s.drawerOnAccessibility) {
                    s.cancelDrawerCapture();
                    s.hideDrawerOverlay();
                }
                s.updateSwallow();
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else s.main.post(r);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------------
    // Native socket
    // ------------------------------------------------------------------

    private void connectLoop() {
        while (running) {
            long now = SystemClock.uptimeMillis();
            if (!ControllerRemapManager.isRunning(this)
                    && !TouchMapManager.isRunning(this)
                    && !TouchMapManager.isStarting()
                    && !TouchMapService.isMapperEnabledForForeground(this)
                    && now - lastEnsureAt > 5000L) {
                lastEnsureAt = now;
                ControllerRemapManager.ensureInputDaemon(this);
            }
            LocalSocket local = null;
            try {
                local = new LocalSocket();
                local.connect(new LocalSocketAddress(ControllerRemapManager.SOCKET,
                        LocalSocketAddress.Namespace.ABSTRACT));
                android.net.Credentials cred = local.getPeerCredentials();
                if (cred == null || cred.getUid() != 0) {
                    try { local.close(); } catch (Throwable ignored) {}
                    throw new java.io.IOException("input socket peer is not root");
                }
                synchronized (PavoInputService.this) {
                    socket = local;
                    writer = new BufferedWriter(new OutputStreamWriter(
                            local.getOutputStream(), StandardCharsets.UTF_8));
                    reader = new BufferedReader(new InputStreamReader(
                            local.getInputStream(), StandardCharsets.UTF_8));
                }
                socketReady = true;
                updateNotification("Controller shortcuts active");
                main.post(new Runnable() {
                    @Override public void run() {
                        if (swallowCaptureUp != null) {
                            swallowCaptureUp = null;
                            swallowCaptureDeadline = 0L;
                        }
                        updateSwallow();
                    }
                });
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!capturing) return;
                        if (SystemClock.uptimeMillis() >= captureDeadline) {
                            capturing = false;
                            return;
                        }
                        main.removeCallbacks(captureTimeout);
                        main.postDelayed(captureTimeout, 5200L);
                    }
                });
                String line;
                while (running && (line = reader.readLine()) != null) {
                    handleLine(line);
                }
            } catch (Throwable ignored) {
            } finally {
                socketReady = false;
                closeSocket();
                local = null;
                sleep(900L);
            }
        }
    }

    private synchronized void closeSocket() {
        socketReady = false;
        // Close the raw socket first. Closing the BufferedReader first can
        // block the main thread while the reader thread is parked in
        // readLine(), which produced an ANR when the service was stopped.
        try {
            if (socket != null) socket.close();
        } catch (Throwable ignored) {
        }
        try {
            if (reader != null) reader.close();
        } catch (Throwable ignored) {
        }
        try {
            if (writer != null) writer.close();
        } catch (Throwable ignored) {
        }
        reader = null;
        writer = null;
        socket = null;
    }

    private synchronized void sendCommand(String line) {
        if (writer == null) return;
        try {
            writer.write(line);
            writer.flush();
        } catch (Throwable ignored) {
        }
    }

    private void sendSwallow(boolean swallow) {
        swallowWanted = swallow;
        sendCommand("swallow " + (swallow ? 1 : 0) + "\n");
    }

    /** Recompute the swallow state from every modal surface that owns input. */
    private void updateSwallow() {
        boolean modal = drawerOverlayVisible || panelWanted || accessibilityDrawerVisible
                || PerfOverlayService.isInputModal();
        boolean l3r3 = accessibilityDrawerVisible || drawerOverlayVisible;
        sendSwallow(modal);
        sendSwallowL3R3(l3r3);
        // Keep the file marker in sync with the live socket flag so a marker
        // left behind by a crash is recreated only while it is really needed.
        ControllerRemapManager.setDrawerL3R3Blocked(this, l3r3);
    }

    /** Swallow the release of the key that just finished a shortcut capture. */
    private void swallowCaptureKey(String key) {
        swallowCaptureUp = key;
        swallowCaptureDeadline = SystemClock.uptimeMillis() + 2500L;
    }

    private void sendSwallowL3R3(boolean swallow) {
        sendCommand("swallow_l3r3 " + (swallow ? 1 : 0) + "\n");
    }

    /** The accessibility drawer needs L3/R3 hidden from the firmware mouse layer. */
    static void setAccessibilityDrawerOpen(Context c, boolean open) {
        accessibilityDrawerVisible = open;
        PavoInputService s = instance;
        if (s != null) {
            s.main.post(new Runnable() {
                @Override
                public void run() {
                    s.updateSwallow();
                }
            });
        }
    }

    /** The quick panel takes the controller while it is open. */
    static void setQuickPanelOpen(Context c, boolean open) {
        panelWanted = open;
        if (open) ensureStarted(c);
        PavoInputService s = instance;
        if (s != null) {
            s.main.post(new Runnable() {
                @Override
                public void run() {
                    s.updateSwallow();
                }
            });
        }
    }

    /** Called when the performance menu, detail or edit mode opens/closes. */
    static void notifyPerfModalChanged(Context c) {
        if (c != null && PerfOverlayService.isInputModal()) ensureStarted(c);
        final PavoInputService s = instance;
        if (s != null) {
            s.main.post(new Runnable() {
                @Override
                public void run() {
                    if (!s.destroyed) s.updateSwallow();
                }
            });
        }
    }

    private void handleLine(String line) {
        if (line == null || line.length() < 3) return;
        char type = line.charAt(0);
        if (type != 'K' && type != 'A') return;
        int space = line.indexOf(' ', 2);
        if (space <= 2) return;
        try {
            final int code = Integer.parseInt(line.substring(2, space));
            final int value = Integer.parseInt(line.substring(space + 1).trim());
            main.post(new Runnable() {
                @Override
                public void run() {
                    if (type == 'K') handleRawKey(code, value);
                    else handleRawAxis(code, value);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------
    // Controller events
    // ------------------------------------------------------------------

    private void handleRawKey(int raw, int value) {
        if (destroyed || !running) return;
        boolean down = value == 1;
        boolean up = value == 0;
        boolean repeat = value == 2;
        if (!down && !up && !repeat) return;

        PavoA11yService.VisualListener visual = visualListener;
        if (visual != null && raw > 0 && (down || up)) {
            visual.onControllerVisual(raw, down);
        }
        if (visual != null && (raw == 102 || raw == 158)) return;
        if (raw <= 0) return;

        if (remapUiActive) return;
        if (isSystemKey(raw)) return;

        if (capturing) {
            if (!down || SystemClock.uptimeMillis() > captureDeadline) return;
            Prefs prefs = new Prefs(this);
            final int target = captureTarget;
            String key = RootlessUinput.linuxLabel(raw);
            if (key == null) return;
            if (target == CAPTURE_PERF_COMBO || target == CAPTURE_DRAWER_COMBO
                    || target == CAPTURE_QUICK_COMBO) {
                if (comboCaptureFirst == null) {
                    comboCaptureFirst = key;
                    captureDeadline = SystemClock.uptimeMillis() + 5000L;
                    main.removeCallbacks(captureTimeout);
                    main.postDelayed(captureTimeout, 5200L);
                    final String firstLabel = friendlyKey(key);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            LToast.makeText(PavoInputService.this,
                                    firstLabel + "  ·  press the second button",
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                    return;
                }
                if (key.equals(comboCaptureFirst)) return;
                String combo = comboCaptureFirst + "+" + key;
                final String movedCombo = takeComboFrom(prefs, target, combo);
                if (target == CAPTURE_PERF_COMBO) prefs.setPerfCombo(combo);
                else if (target == CAPTURE_QUICK_COMBO) prefs.setQuickCombo(combo);
                else prefs.setDrawerCombo(combo);
                capturing = false;
                comboCaptureFirst = null;
                swallowCaptureKey(key);
                main.removeCallbacks(captureTimeout);
                final String label = friendlyKey(target == CAPTURE_PERF_COMBO
                        ? combo.substring(0, combo.indexOf('+')) : combo)
                        + " + " + friendlyKey(key);
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        String prefix = Loc.s(PavoInputService.this, "Combo: ");
                        LToast.makeText(PavoInputService.this, prefix + label
                                + (movedCombo == null ? "" : "  ·  moved from " + movedCombo),
                                Toast.LENGTH_SHORT).show();
                    }
                });
                return;
            }
            final String movedFrom = takeShortcutFrom(prefs, target, key);
            if (target == CAPTURE_DRAWER) prefs.setDrawerControllerRaw(key);
            else if (target == CAPTURE_PERFLOG) prefs.setPerfLogControllerRaw(key);
            else if (target == CAPTURE_QUICK) prefs.setQuickControllerRaw(key);
            else if (target == CAPTURE_RECENTS_LONG) prefs.setRecentsLongRaw(key);
            else if (target == CAPTURE_RECENTS_SHORT) prefs.setRecentsShortRaw(key);
            else prefs.setPerfControllerRaw(key);
            capturing = false;
            swallowCaptureKey(key);
            main.removeCallbacks(captureTimeout);
            final String label = friendlyKey(key);
            main.post(new Runnable() {
                @Override
                public void run() {
                    String message;
                    if (target == CAPTURE_RECENTS_LONG) {
                        message = String.format(Loc.s(PavoInputService.this,
                                "Recents hold: %s"), label);
                    } else if (target == CAPTURE_RECENTS_SHORT) {
                        message = String.format(Loc.s(PavoInputService.this,
                                "Recents tap: %s"), label);
                    } else {
                        String prefix = target == CAPTURE_DRAWER ? "App drawer shortcut: "
                                : target == CAPTURE_PERFLOG ? "Perf Log popup shortcut: "
                                : target == CAPTURE_QUICK ? "Quick controls shortcut: "
                                : "Controller shortcut: ";
                        message = Loc.s(PavoInputService.this, prefix) + label;
                    }
                    if (movedFrom != null) message += "  ·  moved from " + movedFrom;
                    LToast.makeText(PavoInputService.this, message,
                            Toast.LENGTH_SHORT).show();
                }
            });
            return;
        }

        String key = RootlessUinput.linuxLabel(raw);
        if (key == null) return;
        if (swallowCaptureUp != null) {
            boolean expired = SystemClock.uptimeMillis() > swallowCaptureDeadline;
            if (key.equals(swallowCaptureUp) && up) {
                swallowCaptureUp = null;
                swallowCaptureDeadline = 0L;
                updateSwallow();
                return;
            }
            if (!expired) return;
            // The release was lost (controller unplugged or daemon restarted):
            // never let a stale capture key swallow all later input.
            swallowCaptureUp = null;
            swallowCaptureDeadline = 0L;
            updateSwallow();
        }

        if (PerfOverlayService.isInputModal()) {
            if (PerfOverlayService.handleMenuControllerKey(key, down, up, repeat)) return;
            return;
        }
        if (comboConsumed.contains(key)) {
            if (up) comboConsumed.remove(key);
            return;
        }
        if (handleComboShortcut(key, down, up)) return;
        if (QuickPanelHost.isVisible()) {
            if (QuickPanelHost.handleControllerKey(key, down, repeat)) return;
            // The panel owns the controller while open: only its own shortcut
            // may toggle it closed, every other key is swallowed.
            Prefs quickPrefs = new Prefs(this);
            String openKey = quickPrefs.quickControllerRaw();
            if (openKey != null && openKey.equals(key) && down) {
                QuickPanelHost.toggleFromShortcut(this);
            }
            return;
        }
        if (drawerOverlayVisible && handleDrawerControllerKey(raw, down, up, repeat)) {
            return;
        }
        if (accessibilityDrawerVisible) {
            // An accessibility-owned drawer consumes controller input while
            // open; route raw navigation to it when its own window is not the
            // active source (for example when the pass-through daemon is active).
            if (!drawerOverlayVisible
                    && PavoA11yService.handleAccessibilityDrawerRawKey(
                            key, down, up, repeat)) {
                return;
            }
            if (down) {
                String drawerMapped = new Prefs(this).drawerControllerRaw();
                if (drawerMapped != null && !drawerMapped.isEmpty()
                        && drawerMapped.equals(key)) {
                    PavoA11yService.dismissAccessibilityDrawer();
                }
            }
            return;
        }
        handleShortcut(key, down, up, repeat);
    }

    /**
     * Shortcut bridge for the touch mapper. The mapper forwards every controller
     * key, so run it through the exact same pipeline the pass-through daemon
     * uses. This keeps the overlay/drawer shortcuts identical in both modes.
     */
    static void handleRawKeyFromMapper(Context c, final int code, final int value) {
        if (c == null) return;
        ensureStarted(c);
        final PavoInputService s = instance;
        if (s == null) return;
        s.main.post(new Runnable() {
            @Override
            public void run() {
                s.handleRawKey(code, value);
            }
        });
    }

    private void handleRawAxis(int code, int value) {
        if (destroyed || !running) return;
        if (PerfOverlayService.isInputModal()) return;
        if (QuickPanelHost.isVisible()) {
            if (code == 5) {
                QuickPanelHost.handleControllerAxis(code, Math.max(-1f, Math.min(1f,
                        value / 32767f)));
                return;
            }
            if (code == 2) {
                // The horizontal right-stick axis is ignored by the sliders.
                return;
            }
            if (code == 0 || code == 1) {
                float v = Math.max(-1f, Math.min(1f, value / 32767f));
                if (code == 0) quickStickX = v;
                else quickStickY = v;
                QuickPanelHost.handleControllerStick(quickStickX, quickStickY);
                return;
            }
            if (code == 16 || code == 17) {
                // D-pads that report a hat instead of BTN_DPAD_* keys.
                if (code == 16) quickHatX = value;
                else quickHatY = value;
                QuickPanelHost.handleControllerStick(quickHatX, quickHatY);
                return;
            }
        }
        if (!drawerOverlayVisible) {
            if (accessibilityDrawerVisible) {
                PavoA11yService.handleAccessibilityDrawerRawAxis(code, value);
            }
            return;
        }
        if (drawerHandledInWindow()) return;
        if (code == 16) {
            drawerHatX = value;
            updateDrawerHat();
            return;
        }
        if (code == 17) {
            drawerHatY = value;
            updateDrawerHat();
            return;
        }
        if (code == 5) {
            float v = Math.max(-1f, Math.min(1f, value / 32767f));
            drawerFastY = v;
            updateDrawerFast();
            return;
        }
        if (code != 0 && code != 1) return;
        float v = Math.max(-1f, Math.min(1f, value / 32767f));
        if (code == 0) drawerStickX = v;
        else drawerStickY = v;
        updateDrawerStick();
    }

    private static boolean isSystemKey(int raw) {
        return raw == 114 || raw == 115 || raw == 116 || raw == 102
                || raw == 158 || raw == 139;
    }

    private static String friendlyKey(String raw) {
        if (raw == null || raw.isEmpty()) return "Not mapped";
        switch (raw) {
            case "BTN_SOUTH":
            case "BTN_GAMEPAD":
                return "A / South";
            case "BTN_EAST":
                return "B / East";
            case "BTN_NORTH":
                return "X / North";
            case "BTN_WEST":
                return "Y / West";
            case "BTN_TL":
                return "L1";
            case "BTN_TR":
                return "R1";
            case "BTN_TL2":
                return "L2";
            case "BTN_TR2":
                return "R2";
            case "BTN_SELECT":
                return "Select";
            case "BTN_START":
                return "Start";
            case "KEY_BACK":
                return "Back";
            case "BTN_MODE":
                return "Guide";
            case "BTN_THUMBL":
                return "L3";
            case "BTN_THUMBR":
                return "R3";
            default:
                return raw.replace('_', ' ');
        }
    }

    /**
     * A button can only own one action: steal it from whichever surface had it
     * and report the old owner so the toast can say where it moved from.
     */
    private static String takeShortcutFrom(Prefs prefs, int target, String key) {
        // A hold gesture coexists with every tap shortcut, so it never steals.
        if (target == CAPTURE_RECENTS_LONG) return null;
        String from = null;
        if (target != CAPTURE_PERF && key.equals(prefs.perfControllerRaw())) {
            prefs.setPerfControllerRaw("");
            from = "performance overlay";
        }
        if (target != CAPTURE_DRAWER && key.equals(prefs.drawerControllerRaw())) {
            prefs.setDrawerControllerRaw("");
            from = "app drawer";
        }
        if (target != CAPTURE_PERFLOG && key.equals(prefs.perfLogControllerRaw())) {
            prefs.setPerfLogControllerRaw("");
            from = "Perf Log popup";
        }
        if (target != CAPTURE_QUICK && key.equals(prefs.quickControllerRaw())) {
            prefs.setQuickControllerRaw("");
            from = "quick controls";
        }
        if (target != CAPTURE_RECENTS_SHORT && key.equals(prefs.recentsShortRaw())) {
            prefs.setRecentsShortRaw("");
            from = "recents tap";
        }
        return from;
    }

    private static String takeComboFrom(Prefs prefs, int target, String combo) {
        String from = null;
        if (target != CAPTURE_PERF_COMBO && combo.equals(prefs.perfCombo())) {
            prefs.setPerfCombo("");
            from = "performance overlay";
        }
        if (target != CAPTURE_DRAWER_COMBO && combo.equals(prefs.drawerCombo())) {
            prefs.setDrawerCombo("");
            from = "app drawer";
        }
        if (target != CAPTURE_QUICK_COMBO && combo.equals(prefs.quickCombo())) {
            prefs.setQuickCombo("");
            from = "quick controls";
        }
        return from;
    }

    /** Two-button combos, checked before the single-button shortcuts. */
    private boolean handleComboShortcut(String key, boolean down, boolean up) {
        Prefs prefs = new Prefs(this);
        String perf = prefs.perfCombo();
        String drawer = prefs.drawerCombo();
        String quick = prefs.quickCombo();
        boolean inPerf = containsKey(perf, key);
        boolean inDrawer = containsKey(drawer, key);
        boolean inQuick = containsKey(quick, key);
        if (!inPerf && !inDrawer && !inQuick) return false;
        if (down) {
            long now = SystemClock.uptimeMillis();
            if (now - comboLastAt > 1500L) comboDown.clear();
            comboDown.add(key);
            if (inPerf && comboDown.containsAll(comboKeys(perf))) {
                comboConsumed.addAll(comboKeys(perf));
                comboDown.clear();
                comboLastAt = now;
                PerfOverlayService.toggleOverlayFromShortcut(this);
                return true;
            }
            if (inQuick && comboDown.containsAll(comboKeys(quick))) {
                comboConsumed.addAll(comboKeys(quick));
                comboDown.clear();
                comboLastAt = now;
                QuickPanelHost.toggleFromShortcut(this);
                return true;
            }
            if (inDrawer && comboDown.containsAll(comboKeys(drawer))) {
                // Let both keys finish before the drawer takes focus; otherwise
                // the remaining key event lands on the drawer and opens an app.
                comboConsumed.addAll(comboKeys(drawer));
                comboDown.clear();
                comboLastAt = now;
                main.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        toggleDrawerOverlay();
                    }
                }, 260L);
                return true;
            }
            return true;
        }
        if (up) comboDown.remove(key);
        return true;
    }

    private static boolean containsKey(String combo, String key) {
        if (combo == null || combo.isEmpty()) return false;
        for (String part : combo.split("\\+")) {
            if (part.trim().equals(key)) return true;
        }
        return false;
    }

    private static java.util.List<String> comboKeys(String combo) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (combo == null) return out;
        for (String part : combo.split("\\+")) {
            if (!part.trim().isEmpty()) out.add(part.trim());
        }
        return out;
    }

    private void handleShortcut(final String key, boolean down, boolean up, boolean repeat) {
        Prefs prefs = new Prefs(this);
        String recentsLong = prefs.recentsLongRaw();
        String recentsShort = prefs.recentsShortRaw();
        boolean recentsHoldKey = recentsLong != null && !recentsLong.isEmpty()
                && recentsLong.equals(key);
        boolean recentsTapKey = recentsShort != null && !recentsShort.isEmpty()
                && recentsShort.equals(key);
        if (recentsHoldKey || recentsTapKey) {
            if (down) {
                if (recentsHoldKey && recentsDown == null) {
                    recentsDown = key;
                    recentsLongFired = false;
                    main.removeCallbacks(recentsHold);
                    main.postDelayed(recentsHold, 450L);
                }
            } else if (up) {
                main.removeCallbacks(recentsHold);
                boolean fired = recentsLongFired;
                recentsDown = null;
                recentsLongFired = false;
                if (recentsTapKey && !fired) {
                    PavoA11yService.toggleRecents(this);
                    return;
                }
            }
            if (recentsTapKey) return;
        }
        if (PerfLogActivity.isVisible()) {
            String perfLogMapped = prefs.perfLogControllerRaw();
            if (perfLogMapped != null && !perfLogMapped.isEmpty()
                    && perfLogMapped.equals(key)) {
                if (down) {
                    if (perfLogMappedDown == null) {
                        perfLogMappedDown = key;
                        perfLogLongFired = false;
                        main.removeCallbacks(perfLogLongPress);
                        main.postDelayed(perfLogLongPress,
                                ViewConfiguration.getLongPressTimeout());
                    }
                } else if (up) {
                    main.removeCallbacks(perfLogLongPress);
                    perfLogMappedDown = null;
                    perfLogLongFired = false;
                }
                return;
            }
        }
        String drawerMapped = prefs.drawerControllerRaw();
        if (drawerMapped != null && !drawerMapped.isEmpty() && drawerMapped.equals(key)) {
            if (down) {
                if (drawerMappedDown == null) {
                    drawerMappedDown = key;
                    drawerLongFired = false;
                    main.removeCallbacks(drawerLongPress);
                    main.postDelayed(drawerLongPress,
                            ViewConfiguration.getLongPressTimeout());
                    if (!drawerOverlayVisible) {
                        toggleDrawerOverlay();
                        drawerShortcutShownOnDown = true;
                    }
                }
            } else if (up) {
                main.removeCallbacks(drawerLongPress);
                final boolean shortTap = drawerMappedDown != null && !drawerLongFired;
                final boolean shown = drawerShortcutShownOnDown;
                drawerMappedDown = null;
                drawerLongFired = false;
                drawerShortcutShownOnDown = false;
                if (shortTap && !shown) toggleDrawerOverlay();
            }
            return;
        }
        String quickMapped = prefs.quickControllerRaw();
        if (quickMapped != null && !quickMapped.isEmpty() && quickMapped.equals(key)) {
            if (down) QuickPanelHost.toggleFromShortcut(this);
            return;
        }
        String mapped = prefs.perfControllerRaw();
        if (mapped == null || mapped.isEmpty() || !mapped.equals(key)) return;
        if (down) {
            if (mappedDown == null) {
                mappedDown = key;
                mappedLongFired = false;
                main.removeCallbacks(mappedLongPress);
                main.postDelayed(mappedLongPress, MAPPED_HOLD_MS);
            }
        } else if (up) {
            main.removeCallbacks(mappedLongPress);
            final boolean shortTap = mappedDown != null && !mappedLongFired;
            mappedDown = null;
            mappedLongFired = false;
            if (shortTap) PerfOverlayService.toggleOverlayFromShortcut(this);
        }
    }

    // ------------------------------------------------------------------
    // Drawer navigation
    // ------------------------------------------------------------------

    /**
     * Feed a focused drawer window's key events through the exact same drawer
     * navigation used by the normal raw-input path. This is the mapper-mode bridge.
     */
    static boolean handleFocusedDrawerKey(KeyEvent event) {
        PavoInputService s = instance;
        if (s == null || event == null || !s.drawerOverlayVisible) return false;
        int raw;
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_UP: raw = 544; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: raw = 545; break;
            case KeyEvent.KEYCODE_DPAD_LEFT: raw = 546; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: raw = 547; break;
            case KeyEvent.KEYCODE_BUTTON_A:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER: raw = 304; break;
            case KeyEvent.KEYCODE_BUTTON_B: raw = 305; break;
            default: return false;
        }
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        boolean up = event.getAction() == KeyEvent.ACTION_UP;
        return s.handleDrawerControllerKey(raw, down, up, event.getRepeatCount() > 0);
    }

    /**
     * Feed the focused drawer's analogue axes through the normal-mode hat/stick and
     * right-stick scrolling machinery. This keeps hold acceleration and repeat rates
     * identical to the raw controller path.
     */
    static boolean handleFocusedDrawerMotion(MotionEvent event) {
        PavoInputService s = instance;
        if (s == null || event == null || !s.drawerOverlayVisible) return false;
        if (event.getActionMasked() != MotionEvent.ACTION_MOVE) return false;
        int source = event.getSource();
        if ((source & InputDevice.SOURCE_JOYSTICK) == 0
                && (source & InputDevice.SOURCE_GAMEPAD) == 0) {
            return false;
        }
        s.drawerHatX = Math.round(event.getAxisValue(MotionEvent.AXIS_HAT_X));
        s.drawerHatY = Math.round(event.getAxisValue(MotionEvent.AXIS_HAT_Y));
        s.drawerStickX = Math.max(-1f, Math.min(1f,
                event.getAxisValue(MotionEvent.AXIS_X)));
        s.drawerStickY = Math.max(-1f, Math.min(1f,
                event.getAxisValue(MotionEvent.AXIS_Y)));
        s.updateDrawerHat();
        s.updateDrawerStick();
        float right = StickScroll.rightY(event);
        if (Math.abs(right) < 0.12f) {
            right = event.getAxisValue(MotionEvent.AXIS_Z);
        }
        s.drawerFastY = Math.max(-1f, Math.min(1f, right));
        s.updateDrawerFast();
        return true;
    }

    /**
     * When the drawer window is focusable and is receiving controller keys
     * itself, raw dispatch must not move the selection a second time.
     */
    private boolean drawerHandledInWindow() {
        if (drawerOverlay == null) return false;
        if (drawerOverlay.isTextInputFocused()) return true;
        if (!drawerMapperMode) return false;
        // If the raw daemon is connected and running, it owns the controller
        // (it swallows forwarded keys) and the window's key handler is guarded
        // off; otherwise the focused window is the only path.
        return !(PavoInputService.isReady() && ControllerRemapManager.isRunning(this));
    }

    private static boolean isDrawerNavRaw(int raw) {
        return raw == 544 || raw == 545 || raw == 546 || raw == 547
                || raw == 304 || raw == 28 || raw == 96
                || raw == 305 || raw == 158 || raw == 317 || raw == 318;
    }

    private boolean handleDrawerControllerKey(int raw, boolean down, boolean up,
                                               boolean repeat) {
        // L3/R3 are not drawer actions; consume them so they cannot trigger a
        // firmware mouse click on the app under the cursor.
        if (raw == 317 || raw == 318) return true;
        if (drawerHandledInWindow()) return isDrawerNavRaw(raw);
        int dx = 0;
        int dy = 0;
        switch (raw) {
            case 546:
                dx = -1;
                break;
            case 547:
                dx = 1;
                break;
            case 544:
                dy = -1;
                break;
            case 545:
                dy = 1;
                break;
            default:
                break;
        }
        boolean select = raw == 304 || raw == 28 || raw == 96;
        boolean back = raw == 305 || raw == 158;
        if (dx == 0 && dy == 0 && !select && !back) return false;

        long now = SystemClock.uptimeMillis();
        if (repeat && now - lastDrawerNavAt < 40L) return true;
        if ((dx != 0 || dy != 0) && now - lastHatNavAt < 40L) return true;
        lastDrawerNavAt = now;

        if (dx != 0 || dy != 0) {
            lastDpadNavAt = now;
            final int dir = dx < 0 ? 0 : dx > 0 ? 1 : dy < 0 ? 2 : 3;
            if (up) {
                if (drawerHoldDir == dir) {
                    drawerHoldDir = -1;
                    drawerHoldStartedAt = 0L;
                }
            } else if (down || repeat) {
                if (down && !repeat) noteDrawerHold(dir);
                else if (drawerHoldDir != dir) noteDrawerHold(dir);
                final int fdx = dx;
                final int fdy = dy;
                final int steps = (down && !repeat) ? 1 : drawerRepeatSteps();
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (drawerOverlay != null) {
                            drawerOverlay.onControllerDirection(fdx, fdy, steps);
                        }
                    }
                });
            }
            return true;
        }
        if (select) {
            if (down && !repeat) {
                drawerSelectDown = true;
                drawerSelectLongFired = false;
                main.removeCallbacks(drawerSelectLongPress);
                main.postDelayed(drawerSelectLongPress,
                        ViewConfiguration.getLongPressTimeout());
            } else if (up) {
                main.removeCallbacks(drawerSelectLongPress);
                final boolean longFired = drawerSelectLongFired;
                drawerSelectDown = false;
                drawerSelectLongFired = false;
                if (!longFired) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (drawerOverlay != null) drawerOverlay.onControllerSelect();
                        }
                    });
                }
            }
            return true;
        }
        if (back) {
            if (down && !repeat) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (drawerOverlay != null) drawerOverlay.onControllerBack();
                    }
                });
            }
            return true;
        }
        return true;
    }

    private void updateDrawerHat() {
        if (!drawerOverlayVisible) return;
        if (drawerHatX == 0 && drawerHatY == 0) {
            resetDrawerHat();
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (now - lastDpadNavAt < 40L) return;
        int dir = drawerHatY != 0 ? (drawerHatY > 0 ? 3 : 2)
                : (drawerHatX < 0 ? 0 : 1);
        if (dir != drawerHatDir) {
            drawerHatDir = dir;
            noteDrawerHold(dir);
            lastHatNavAt = now;
            moveFloatingDrawer(dir);
            main.removeCallbacks(drawerHatRepeat);
            main.postDelayed(drawerHatRepeat, 160);
        }
    }

    private void updateDrawerStick() {
        if (!drawerOverlayVisible) return;
        float ax = Math.abs(drawerStickX);
        float ay = Math.abs(drawerStickY);
        if (ax < 0.40f && ay < 0.40f) {
            resetDrawerStick();
            return;
        }
        if (drawerStickAxis == 0) {
            if (Math.max(ax, ay) < 0.62f) return;
            drawerStickAxis = ax >= ay ? 1 : 2;
        } else if (drawerStickAxis == 1) {
            if (ay > ax + 0.30f) drawerStickAxis = 2;
        } else if (ax > ay + 0.30f) {
            drawerStickAxis = 1;
        }
        float selected = drawerStickAxis == 1 ? ax : ay;
        if (selected < 0.58f) {
            drawerStickHeld = -1;
            drawerStickDir = -1;
            main.removeCallbacks(drawerStickRepeat);
            return;
        }
        int dir = drawerStickAxis == 1
                ? (drawerStickX < 0 ? 0 : 1) : (drawerStickY < 0 ? 2 : 3);
        if (dir != drawerStickDir) {
            drawerStickDir = dir;
            noteDrawerHold(dir);
            moveFloatingDrawer(dir);
        }
        if (dir != drawerStickHeld) {
            drawerStickHeld = dir;
            main.removeCallbacks(drawerStickRepeat);
            main.postDelayed(drawerStickRepeat, 160);
        }
    }

    private void moveFloatingDrawer(int dir) {
        moveFloatingDrawer(dir, 1);
    }

    private void moveFloatingDrawer(int dir, final int steps) {
        final int dx = dir == 0 ? -1 : dir == 1 ? 1 : 0;
        final int dy = dir == 2 ? -1 : dir == 3 ? 1 : 0;
        main.post(new Runnable() {
            @Override
            public void run() {
                if (drawerOverlay != null) {
                    drawerOverlay.onControllerDirection(dx, dy, steps);
                }
            }
        });
    }

    private void noteDrawerHold(int dir) {
        if (drawerHoldDir != dir) {
            drawerHoldDir = dir;
            drawerHoldStartedAt = SystemClock.uptimeMillis();
        }
    }

    private int drawerRepeatSteps() {
        long held = SystemClock.uptimeMillis() - drawerHoldStartedAt;
        if (held < 250L) return 1;
        if (held < 700L) return 2;
        if (held < 1300L) return 3;
        return 5;
    }

    private long drawerRepeatDelay() {
        long held = SystemClock.uptimeMillis() - drawerHoldStartedAt;
        if (held < 250L) return 100L;
        if (held < 700L) return 60L;
        if (held < 1300L) return 35L;
        return 22L;
    }

    private void updateDrawerFast() {
        if (!drawerOverlayVisible) return;
        if (drawerHandledInWindow()) return;
        if (Math.abs(drawerFastY) < 0.30f) {
            drawerFastHeld = -1;
            main.removeCallbacks(drawerFastRepeat);
            return;
        }
        int dir = drawerFastY < 0f ? 2 : 3;
        if (dir != drawerFastHeld) {
            drawerFastHeld = dir;
            if (drawerOverlay != null) {
                drawerOverlay.onControllerScroll(dir == 2 ? -1 : 1, 1);
            }
            main.removeCallbacks(drawerFastRepeat);
            main.postDelayed(drawerFastRepeat, 70L);
        }
    }

    private void resetDrawerHat() {
        drawerHatX = 0;
        drawerHatY = 0;
        drawerHatDir = -1;
        main.removeCallbacks(drawerHatRepeat);
        clearDrawerHoldIfIdle();
    }

    private void resetDrawerStick() {
        drawerStickAxis = 0;
        drawerStickDir = -1;
        drawerStickHeld = -1;
        drawerStickX = 0f;
        drawerStickY = 0f;
        main.removeCallbacks(drawerStickRepeat);
        drawerFastY = 0f;
        drawerFastHeld = -1;
        main.removeCallbacks(drawerFastRepeat);
        clearDrawerHoldIfIdle();
    }

    private void resetDrawerNav() {
        resetDrawerHat();
        resetDrawerStick();
        drawerHoldDir = -1;
        drawerHoldStartedAt = 0L;
        main.removeCallbacks(drawerSelectLongPress);
        drawerSelectDown = false;
        drawerSelectLongFired = false;
    }

    private void clearDrawerHoldIfIdle() {
        if (drawerHatDir < 0 && drawerStickHeld < 0 && drawerFastHeld < 0) {
            drawerHoldDir = -1;
            drawerHoldStartedAt = 0L;
        }
    }

    // ------------------------------------------------------------------
    // Floating drawer
    // ------------------------------------------------------------------

    private void toggleDrawerOverlay() {
        if (drawerOpening) {
            cancelDrawerCapture();
            return;
        }
        if (drawerOverlay != null) {
            if (drawerOverlay.isStyleVisible()) {
                Haptics.key(drawerOverlay);
                drawerOverlay.hideStyleOverlay();
            } else {
                drawerOverlay.dismissAnimated();
            }
            return;
        }
        showDrawerOverlay(false);
    }

    private void showDrawerStyleFromShortcut() {
        if (drawerOverlay != null) {
            drawerOverlay.showStyleOverlay();
            return;
        }
        showDrawerOverlay(true);
    }

    private void cancelDrawerCapture() {
        drawerCaptureGeneration++;
        drawerOpening = false;
    }

    private void recycleBackdrop(Backdrop backdrop) {
        if (backdrop != null && backdrop.bitmap != null
                && !backdrop.bitmap.isRecycled()) {
            try { backdrop.bitmap.recycle(); } catch (Throwable ignored) {}
        }
    }

    private void showDrawerOverlay(final boolean showStyle) {
        if (destroyed || !running || drawerOpening || drawerOverlay != null) return;
        if (!Settings.canDrawOverlays(this) && !PavoA11yService.hasAccessibility()) {
            LToast.makeText(this, "Allow Pavo to display over other apps first",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (windowManager == null) {
            windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        }
        if (windowManager == null) return;
        // Modal surfaces are exclusive: close any other drawer/quick panel.
        QuickPanelHost.dismiss();
        PavoA11yService.dismissAccessibilityDrawer();
        final int gen = ++drawerCaptureGeneration;
        drawerOpening = true;
        final Context app = getApplicationContext() != null
                ? getApplicationContext() : this;
        // Sample the app behind the side drawer off the main thread before
        // attaching the overlay. The token lets close/screen-off cancel it.
        new Thread(new Runnable() {
            @Override
            public void run() {
                Backdrop backdrop = null;
                try {
                    if (gen == drawerCaptureGeneration && !destroyed && running) {
                        backdrop = ScreenCaptureBackdrop.captureSharp(app, 900L,
                                new ScreenCaptureBackdrop.Cancel() {
                                    @Override
                                    public boolean cancelled() {
                                        return destroyed || !running
                                                || gen != drawerCaptureGeneration;
                                    }
                                });
                    }
                    if (backdrop == null && gen == drawerCaptureGeneration
                            && !destroyed && running) {
                        backdrop = WallpaperBackdrop.captureSharp(app);
                    }
                } catch (Throwable ignored) {
                }
                final Backdrop sampled = backdrop;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || !running || gen != drawerCaptureGeneration) {
                            recycleBackdrop(sampled);
                            return;
                        }
                        drawerOpening = false;
                        if (drawerOverlay != null) {
                            recycleBackdrop(sampled);
                            return;
                        }
                        Backdrop finalBackdrop = sampled;
                        if (finalBackdrop == null) finalBackdrop = BuiltInBackdrop.copy();
                        showDrawerOverlayNow(showStyle, finalBackdrop);
                    }
                });
            }
        }, "aurora-side-drawer-capture").start();
    }

    private void showDrawerOverlayNow(final boolean showStyle, final Backdrop backdrop) {
        if (destroyed || !running || drawerOverlay != null) {
            recycleBackdrop(backdrop);
            return;
        }
        PerformanceTunerActivity.onSidebarDrawerOpened();

        Context drawerContext = uiContext != null ? uiContext : this;
        final AppDrawerOverlayView view = new AppDrawerOverlayView(drawerContext,
                new AppDrawerOverlayView.Listener() {
                    @Override
                    public void onDismiss() {
                        hideDrawerOverlay();
                    }

                    @Override
                    public void onSearchFocusRequested(boolean focus) {
                        setDrawerFocusable(focus);
                    }

                    @Override
                    public void onQuickPanelRequested() {
                        hideDrawerOverlay();
                        QuickPanelHost.show(PavoInputService.this);
                    }
                });
        view.setScreenBackdrop(backdrop);
        view.setShortcutGrace(400L);
        drawerMapperMode = TouchMapService.isMapperEnabledForForeground(this);
        view.setMapperMode(drawerMapperMode);
        int drawerFlags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        if (!drawerMapperMode) {
            drawerFlags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        }

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                drawerFlags,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = 0;
        lp.y = 0;
        lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
        lp.setTitle("Pavo app drawer");
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }

        boolean onAccessibility = false;
        // Prefer the trusted accessibility layer when it is available. The app
        // overlay path keeps the drawer working when accessibility is not bound.
        if (PavoA11yService.hasAccessibility()) {
            onAccessibility = PavoA11yService.addAccessibilityOverlay(view, lp);
        }
        if (!onAccessibility) {
            // addAccessibilityOverlay mutates lp.type before its addView attempt;
            // restore the application-overlay type for the fallback path.
            lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
            try {
                if (windowManager == null) {
                    windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
                }
                if (windowManager == null) throw new IllegalStateException("no window manager");
                windowManager.addView(view, lp);
            } catch (Throwable t) {
                drawerOpening = false;
                view.setScreenBackdrop(null);
                recycleBackdrop(backdrop);
                LToast.makeText(this, "Could not open the floating app drawer",
                        Toast.LENGTH_SHORT).show();
                return;
            }
        }
        drawerOnAccessibility = onAccessibility;
        drawerOverlay = view;
        drawerOverlayParams = lp;
        drawerOverlayVisible = true;
        drawerOpening = false;
        ControllerRemapManager.setDrawerL3R3Blocked(this, true);
        TouchMapService.notifyModalOverlayChanged();
        view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                // The trusted accessibility window disappears if that service
                // unbinds. Stop swallowing input instead of leaving it stuck.
                if (!drawerHiding && drawerOverlay == v) hideDrawerOverlay();
            }
        });
        updateSwallow();
        resetDrawerNav();
        view.post(new Runnable() {
            @Override
            public void run() {
                if (drawerOverlay != view) return;
                if (drawerMapperMode) view.requestFocus();
                view.resetControllerFocus();
                view.ensureControllerSelection();
            }
        });
        if (showStyle) {
            view.post(new Runnable() {
                @Override
                public void run() {
                    if (drawerOverlay == view) view.showStyleOverlay();
                }
            });
        }
    }

    private void setDrawerFocusable(final boolean focus) {
        if (drawerOverlay == null || drawerOverlayParams == null || destroyed) return;
        final AppDrawerOverlayView view = drawerOverlay;
        if (drawerMapperMode || focus) {
            drawerOverlayParams.flags &= ~WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        } else {
            drawerOverlayParams.flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        }
        WindowManager wm = windowManager;
        if (wm == null) {
            wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            windowManager = wm;
        }
        if (wm != null) {
            try {
                wm.updateViewLayout(view, drawerOverlayParams);
            } catch (Throwable ignored) {
            }
        }
        view.post(new Runnable() {
            @Override
            public void run() {
                if (drawerOverlay != view || destroyed) return;
                if (focus) view.focusSearchField();
                else if (drawerMapperMode) view.requestFocus();
            }
        });
    }

    private void hideDrawerOverlay() {
        cancelDrawerCapture();
        if (drawerHiding) return;
        AppDrawerOverlayView view = drawerOverlay;
        final boolean onAccessibility = drawerOnAccessibility;
        if (view == null) {
            drawerOverlayParams = null;
            drawerOnAccessibility = false;
            drawerOverlayVisible = false;
            drawerMapperMode = false;
            updateSwallow();
            resetDrawerNav();
            return;
        }
        drawerHiding = true;
        try {
            // Remove the window first; only clear the visible state once the
            // removal has been issued so a failed/cancelled hide never leaves
            // an orphan overlay marked invisible (and un-swallowed).
            try {
                view.dismissKeyboard();
            } catch (Throwable ignored) {
            }
            boolean removed = false;
            if (onAccessibility) {
                PavoA11yService.removeAccessibilityOverlay(view);
                removed = true;
            }
            WindowManager wm = windowManager;
            if (!removed && wm != null) {
                try {
                    wm.removeView(view);
                    removed = true;
                } catch (Throwable ignored) {
                    try {
                        wm.removeViewImmediate(view);
                        removed = true;
                    } catch (Throwable ignored2) {
                    }
                }
            }
            if (!removed || view.isAttachedToWindow()) {
                try {
                    WindowManager fallback = (WindowManager) view.getContext()
                            .getSystemService(WINDOW_SERVICE);
                    if (fallback != null && fallback != wm) {
                        fallback.removeView(view);
                    }
                } catch (Throwable ignored) {
                }
            }
        } finally {
            if (drawerOverlay == view) drawerOverlay = null;
            drawerOverlayParams = null;
            drawerOnAccessibility = false;
            drawerOverlayVisible = false;
            drawerOpening = false;
            drawerMapperMode = false;
            drawerHiding = false;
        }
        ControllerRemapManager.setDrawerL3R3Blocked(this, false);
        TouchMapService.notifyModalOverlayChanged();
        updateSwallow();
        resetDrawerNav();
    }

    // ------------------------------------------------------------------
    // Notification
    // ------------------------------------------------------------------

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL,
                "Controller shortcuts", NotificationManager.IMPORTANCE_MIN);
        channel.setDescription("Keeps mapped controller shortcuts and the floating drawer available");
        channel.setShowBadge(false);
        channel.setSound(null, null);
        nm.createNotificationChannel(channel);
    }

    private Notification buildNotification(String text) {
        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pending = PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        return b.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(Loc.s(this, "Pavo controller"))
                .setContentText(Loc.s(this, text))
                .setContentIntent(pending)
                .setOngoing(true).setGroup("pavo_services")
                .setShowWhen(false).setGroup("pavo_services")
                .setPriority(Notification.PRIORITY_MIN)
                .build();
    }

    private void updateNotification(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            ServiceNotifications.update(this, NOTIFICATION_ID, buildNotification(text));
        } catch (Throwable ignored) {
        }
    }
}
