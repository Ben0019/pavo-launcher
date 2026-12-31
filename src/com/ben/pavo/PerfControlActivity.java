package com.ben.pavo;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Transparent control sheet for the performance overlay. Living in a real activity window
 * (rather than a second application overlay) gives reliable touch delivery on devices or
 * launchers that hide or occlude non-system overlays.
 */
public final class PerfControlActivity extends Activity implements PerfOverlayMenuView.Listener {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Prefs prefs;
    private PerfOverlayMenuView menu;
    private volatile boolean destroyed;

    @Override
    protected void attachBaseContext(android.content.Context newBase) {
        super.attachBaseContext(Ui.adaptiveContext(newBase));
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        recreate();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Loc.applyLocale(this);
        prefs = new Prefs(this);
        int mode = currentMode();
        // Show the neutral card immediately; capture the screen sample on the
        // worker instead of blocking the first frame on screencap + blur.
        menu = new PerfOverlayMenuView(this, null, prefs, mode,
                prefs.perfOverlayScale(), this);
        menu.setMapperMode(TouchMapService.isMapperEnabledForForeground(this));
        menu.setSizeLabel(Math.round(prefs.perfOverlayScale() * 100f) + "%");
        setContentView(menu);

        Window window = getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        window.setNavigationBarContrastEnforced(false);
        window.setDecorFitsSystemWindows(false);
        window.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(lp);
        }
        hideBars();
        menu.requestFocus();

        menu.blockTouchesFor(650);
        PerfOverlayService.setOverlayTouchable(false);

        final PerfOverlayMenuView target = menu;
        submit(new Runnable() {
            @Override
            public void run() {
                if (destroyed) return;
                final Backdrop backdrop = ScreenCaptureBackdrop.capture(PerfControlActivity.this);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || isFinishing() || isDestroyed() || menu != target) {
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
        });
    }

    private boolean submit(Runnable task) {
        if (destroyed || worker.isShutdown()) return false;
        try {
            worker.execute(task);
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (menu != null && menu.handleKeyEvent(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (menu != null && menu.handleStickMotion(event)) return true;
        return super.dispatchGenericMotionEvent(event);
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        PerfOverlayService.setOverlayTouchable(true);
        if (menu != null) menu.release();
        menu = null;
        worker.shutdown();
        super.onDestroy();
    }

    private void hideBars() {
        Window window = getWindow();
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        WindowInsetsController c = window.getInsetsController();
        if (c != null) {
            c.hide(WindowInsets.Type.statusBars());
            c.show(WindowInsets.Type.navigationBars());
            c.setSystemBarsBehavior(
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideBars();
    }

    private int currentMode() {
        try {
            int v = Settings.System.getInt(getContentResolver(), "performance_mode", 0);
            return Math.max(0, Math.min(2, v));
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private void applyPerformanceMode(final int mode) {
        if (menu != null) menu.setPerformanceMode(mode);
        submit(new Runnable() {
            @Override
            public void run() {
                if (destroyed) return;
                boolean ok = TuneControl.setPerformanceMode(
                        getApplicationContext(), mode);
                final boolean success = ok;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || isFinishing() || isDestroyed()) return;
                        if (success) {
                            LToast.makeText(PerfControlActivity.this,
                                    String.format(Loc.displayLocale(PerfControlActivity.this),
                                            Loc.s(PerfControlActivity.this,
                                                    "Performance mode: %s"), modeName(mode)),
                                    Toast.LENGTH_SHORT).show();
                            finish();
                        } else {
                            if (menu != null) menu.setPerformanceMode(currentMode());
                            LToast.makeText(PerfControlActivity.this,
                                    Loc.s(PerfControlActivity.this,
                                            "Performance mode needs PServer"),
                                    Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }
        });
    }

    private String modeName(int mode) {
        if (mode == 1) return Loc.s(this, "Standard");
        if (mode == 2) return Loc.s(this, "High");
        return Loc.s(this, "Normal");
    }

    @Override
    public void onDismiss() {
        finish();
    }

    @Override
    public void onOverlayEnabled(boolean enabled) {
        prefs.setPerfOverlay(enabled);
        if (enabled) {
            PerfOverlayService.start(this);
            if (PerfOverlayService.isRunning()) PerfOverlayService.setOverlayVisible(true);
        } else {
            PerfOverlayService.stop(this);
            finish();
        }
    }

    @Override
    public void onMetricsChanged() {
        PerfOverlayService.refreshIfRunning();
    }

    @Override
    public void onRefreshChanged(int ms) {
        prefs.setPerfRefreshMs(ms);
        PerfOverlayService.refreshIfRunning();
    }

    @Override
    public void onOpacityChanged(int percent) {
        prefs.setPerfOverlayAlpha(percent);
        PerfOverlayService.refreshIfRunning();
    }

    @Override
    public void onScaleChanged(float scale) {
        prefs.setPerfOverlayScale(scale);
        PerfOverlayService.setOverlayScale(scale);
        if (menu != null) menu.setSizeLabel(Math.round(scale * 100f) + "%");
    }

    @Override
    public void onSizeStep(int delta) {
        float scale = Math.max(0.55f, Math.min(1.8f,
                prefs.perfOverlayScale() + delta * 0.10f));
        prefs.setPerfOverlayScale(scale);
        PerfOverlayService.setOverlayScale(scale);
        if (menu != null) menu.setSizeLabel(Math.round(scale * 100f) + "%");
    }

    @Override
    public void onOverlayLocked(boolean locked) {
        prefs.setPerfOverlayLocked(locked);
        PerfOverlayService.setOverlayLocked(locked);
    }

    @Override
    public void onPerformanceMode(int mode) {
        applyPerformanceMode(mode);
    }

    @Override
    public void onResetPosition() {
        prefs.setPerfOverlayPosition(-1, -1);
        PerfOverlayService.resetPosition();
    }

    @Override
    public void onEditPlacement() {
        finish();
        PerfOverlayService.enterEditModeFromShortcut(this);
    }

    @Override
    public void onMapController() {
        if (PavoInputService.beginKeyCapture(this)) {
            finish();
        } else {
            LToast.makeText(this,
                    "Controller service unavailable. Check PServer or accessibility.",
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onClearController() {
        prefs.setPerfControllerRaw("");
        finish();
    }

    @Override
    public void onMapDrawerController() {
        if (PavoInputService.beginDrawerKeyCapture(this)) {
            finish();
        } else {
            LToast.makeText(this,
                    "Controller service unavailable. Check PServer or accessibility.",
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onClearDrawerController() {
        prefs.setDrawerControllerRaw("");
        finish();
    }

    @Override
    public void onShowDetails() {
        PerfOverlayService.showDetailFromShortcut(this);
        finish();
    }
}
