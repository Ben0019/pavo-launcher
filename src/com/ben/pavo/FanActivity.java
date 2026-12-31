package com.ben.pavo;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Built-in Pavo app: system fan presets, precise curve and live rear fan model. */
public final class FanActivity extends PavoGlassActivity {

    static final int MODE_SMALL = FanProfile.MODE_SMALL;
    static final int MODE_MEDIUM = FanProfile.MODE_MEDIUM;
    static final int MODE_LARGE = FanProfile.MODE_LARGE;
    static final int MODE_HOLD = FanProfile.MODE_HOLD;
    static final int MODE_CUSTOM = FanProfile.MODE_CUSTOM;

    private static final int[] MODE_VALUES = FanProfile.ALL_MODES;
    private static final int[] RESPONSE_VALUES = {
            FanCurveController.RESPONSE_FAST, FanCurveController.RESPONSE_BALANCED,
            FanCurveController.RESPONSE_SMOOTH, FanCurveController.RESPONSE_VERY_SMOOTH
    };
    private static final String[] RESPONSE_LABELS = {
            "FAST", "BALANCED", "SMOOTH", "VERY SMOOTH"
    };

    private int accent = 0xFFA9BEFF;
    private static final int TEXT = 0xF2FFFFFF;
    private static final int MUTED = 0x88FFFFFF;
    private static final int GREEN = StatusColors.OK;
    private static final int AMBER = StatusColors.WARN;
    private static final int RED = StatusColors.ALERT;
    private static final int CARD_FILL = 0x12FFFFFF;
    private static final int CARD_BORDER = 0x22FFFFFF;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final long[] sliderStickAt = {0L};
    private long graphSelectStickAt;
    private long graphDutyStickAt;
    private long graphDpadAt;
    private long lastSeekKeyAt;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PavoFanActivity");
        t.setDaemon(true);
        return t;
    });
    private final List<TextView> chips = new ArrayList<>();
    private final List<TextView> autoBiasChips = new ArrayList<>();

    private Prefs prefs;
    private FanProfileStore profileStore;
    private FanProfile profile;
    private String selectedAppPkg = "";
    private boolean autoMode;
    private boolean resumed;
    private boolean suppress;
    private boolean polling;
    private boolean pollInFlight;
    private volatile int pollGeneration;
    private boolean applyPending;
    private boolean manualDirty;
    private String lastFingerprint = "";
    /** True once the real Odin STOCK curve has been read on the worker. */
    private volatile boolean stockCurveLoaded;
    private volatile String probedStockCurve;
    private long lastStockProbeAt;
    private static final String STOCK_XML_CMD =
            "cat /data/user/0/com.odin.settings/shared_prefs/config.xml 2>/dev/null";

    private ControllerNav nav;
    private FrameLayout rootView;
    private LinearLayout appSelector;
    private ImageView appSelectorIcon;
    private TextView appSelectorLabel;
    private String selectorPkgLoaded = null;
    private TextView resetAppChip;
    private TextView fanEnabledChip;
    private boolean lastFanEnabledShown;
    private TextView autoChip;
    private TextView presetTitle;
    private LinearLayout presetRow1;
    private LinearLayout presetRow2;
    private LinearLayout presetRow3;
    private LinearLayout autoFanRow;
    private TextView autoExitChip;
    private AppPickerStripView appPicker;
    private FanCurveView curveView;
    private TextView rpmValue;
    private TextView dutyValue;
    private TextView tempValue;
    private TextView gpuValue;
    private TextView status;
    private String lastStatusKey = "";
    private TextView curveHint;
    private String lastHintKey = "";
    private TextView srcCpu, srcGpu, srcMax;
    private int fanSource;
    private SeekBar manualBar;
    private TextView manualValue;
    private GradientDrawable manualThumb;
    private LinearLayout holdRow;
    private SeekBar holdBar;
    private TextView holdValue;
    private SeekBar holdDutyBar;
    private TextView holdDutyValue;
    private float currentTemp = 40f;
    private int lastManualPctShown = -1;
    private int lastManualTempShown = -999;
    private String lastRpmText = "";
    private String lastDutyText = "";
    private String lastTempText = "";
    private String lastGpuText = "";
    private int lastDutyColor = Integer.MIN_VALUE;
    private int lastTempColor = Integer.MIN_VALUE;
    private int lastGpuColor = Integer.MIN_VALUE;

    private SeekBar stickSliderBar;
    private float stickSliderVal;
    private boolean stickSliderHeld;

    private final Runnable sliderStickRepeat = new Runnable() {
        @Override
        public void run() {
            if (!stickSliderHeld || stickSliderBar == null) return;
            if (getCurrentFocus() != stickSliderBar || !stickSliderBar.isEnabled()
                    || !stickSliderBar.isShown() || Math.abs(stickSliderVal) < 0.16f) {
                stopSliderStick();
                return;
            }
            SliderStick.adjust(stickSliderBar, stickSliderVal, sliderStickAt, stickSliderBar);
            if (stickSliderHeld) main.postDelayed(this, 70L);
        }
    };

    private final Runnable manualCommitRunnable = new Runnable() {
        @Override
        public void run() {
            commitManual();
        }
    };

    private final Runnable applyDebounce = new Runnable() {
        @Override
        public void run() {
            if (!applyPending) return;
            applyPending = false;
            applyCurrentProfile();
        }
    };

    private final Runnable pollStart = new Runnable() {
        @Override
        public void run() {
            startPoll();
        }
    };

    private final Runnable focusInitial = new Runnable() {
        @Override
        public void run() {
            if (!resumed) return;
            if (nav != null) nav.decorateFocusables();
            View focused = getCurrentFocus();
            if (focused == null || !focused.isShown() || !focused.isEnabled()
                    || !focused.isFocusable()) {
                if (nav != null) {
                    nav.setInitialFocus(presetFocusView());
                    nav.focusFirst();
                } else {
                    focusView(presetFocusView());
                }
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ThemeColors.initialize(this);
        accent = ThemeColors.accent();
        prefs = new Prefs(this);
        profileStore = new FanProfileStore(this);
        profile = loadProfile();
        fanSource = prefs.fanTempSource();
        buildUi();
        hideBars();
        reloadUiFromProfile();
        PerAppFanService.setTunerVisible(true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        PerAppFanService.setTunerVisible(true);
        reloadUiFromProfile();
        hideBars();
        hidePerformanceOverlay();
        polling = true;
        pollGeneration++;
        pollInFlight = false;
        main.removeCallbacks(pollStart);
        schedulePoll(0L);
        main.removeCallbacks(focusInitial);
        main.postDelayed(focusInitial, 140L);
    }

    @Override
    protected void onPause() {
        resumed = false;
        polling = false;
        pollGeneration++;
        pollInFlight = false;
        main.removeCallbacks(pollStart);
        main.removeCallbacks(focusInitial);
        flushManualCommit();
        if (applyPending) applyNow();
        stopSliderStick();
        if (appPicker != null) {
            appPicker.dismiss();
            appPicker = null;
        }
        if (nav != null) nav.cancel();
        PerAppFanService.setTunerVisible(false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        polling = false;
        pollGeneration++;
        pollInFlight = false;
        main.removeCallbacksAndMessages(null);
        stopSliderStick();
        if (nav != null) nav.release();
        PerAppFanService.setTunerVisible(false);
        if (worker != null && !worker.isShutdown()) worker.shutdownNow();
        super.onDestroy();
    }

    private void executeWorker(Runnable task) {
        if (task == null || worker == null || worker.isShutdown()) return;
        try {
            worker.execute(task);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------
    // Profile loading / persistence / apply
    // ------------------------------------------------------------------

    private FanProfile loadProfile() {
        if (prefs == null || profileStore == null) return new FanProfile();
        if (selectedAppPkg.isEmpty()) {
            return FanProfile.fromPrefs(prefs);
        }
        FanProfile app = profileStore.app(selectedAppPkg);
        if (app != null) {
            if (FanCurve.isPresetMode(app.mode)) {
                app.curve = FanCurve.sanitizeCurve(app.curve,
                        FanCurve.presetCurve(prefs, app.mode));
            }
            return app;
        }
        FanProfile base = FanProfile.fromPrefs(prefs).copy();
        if (FanCurve.isPresetMode(base.mode)) {
            base.curve = FanCurve.presetCurve(prefs, base.mode);
        } else if (base.mode == MODE_CUSTOM) {
            base.curve = FanCurve.customCurve(prefs);
        }
        return base;
    }

    private String systemStockCurveEffective() {
        String probed = probedStockCurve;
        if (stockCurveLoaded && probed != null && !probed.isEmpty()) return probed;
        return FanCurve.systemStockCurve();
    }

    private String effectiveStockCurve() {
        if (prefs != null && prefs.hasFanStockCurve()) return FanCurve.stockCurve(prefs);
        return systemStockCurveEffective();
    }

    private void persistProfile() {
        if (suppress || prefs == null || profileStore == null || profile == null) return;
        boolean perApp = !selectedAppPkg.isEmpty();
        if (perApp) {
            if (FanCurve.isPresetMode(profile.mode)) {
                // Keep the per-app preset's stored curve equal to the curve the
                // user sees/edits so PerAppFanService drives the right shape.
                profile.curve = FanCurve.sanitizeCurve(displayedCurve(),
                        FanCurve.presetCurve(prefs, profile.mode));
            }
            profileStore.setApp(selectedAppPkg, profile);
        } else {
            profile.saveToPrefs(prefs);
        }
        lastFingerprint = stateFingerprint();
    }

    private void applyCurrentProfile() {
        if (prefs == null || profile == null) return;
        if (prefs.autoPerfEnabled()) return;
        if (!selectedAppPkg.isEmpty()) {
            if (profileStore != null && profileStore.hasOverrides()) {
                PerAppFanService.refresh(this);
            }
            return;
        }
        if (!prefs.fanControlEnabled()) return;
        final Context app = getApplicationContext();
        executeWorker(() -> {
            try {
                FanControl.reconcile(app);
            } catch (Throwable ignored) {
            }
        });
    }

    private void scheduleApply() {
        applyPending = true;
        main.removeCallbacks(applyDebounce);
        main.postDelayed(applyDebounce, 180L);
    }

    private void applyNow() {
        applyPending = false;
        main.removeCallbacks(applyDebounce);
        applyCurrentProfile();
    }

    private void flushApplyNow() {
        if (applyPending) applyNow();
    }

    private String stateFingerprint() {
        if (prefs == null) return "";
        StringBuilder b = new StringBuilder(96);
        if (!selectedAppPkg.isEmpty()) {
            FanProfile p = profileStore == null ? null : profileStore.app(selectedAppPkg);
            b.append("A:").append(selectedAppPkg).append(':')
                    .append(p == null ? "-" : p.encode());
        } else {
            b.append("G:").append(FanProfile.fromPrefs(prefs).encode());
            b.append(':').append(String.valueOf(prefs.fanPresetCurve(MODE_SMALL)));
            b.append(':').append(String.valueOf(prefs.fanPresetCurve(MODE_MEDIUM)));
            b.append(':').append(String.valueOf(prefs.fanPresetCurve(MODE_LARGE)));
        }
        b.append('|').append(prefs.fanControlEnabled() ? 1 : 0);
        b.append('|').append(prefs.autoPerfEnabled() ? 1 : 0);
        b.append('|').append(prefs.autoPerfFanBias());
        b.append('|').append(prefs.fanResponse());
        b.append('|').append(prefs.fanTempSource());
        return b.toString();
    }

    private void reloadUiFromProfile() {
        if (prefs == null || profileStore == null) return;
        profile = loadProfile();
        fanSource = prefs.fanTempSource();
        boolean prev = suppress;
        suppress = true;
        syncManualControls();
        syncHoldControls();
        updateAppSelector();
        syncModeUi();
        updateAutoUi();
        suppress = prev;
        updateLiveHint();
        lastFingerprint = stateFingerprint();
    }

    private void syncManualControls() {
        if (manualBar == null || profile == null) return;
        int pct = profile.manualPct;
        manualBar.setProgress(Math.max(0, Math.min(90, pct - 10)));
        if (manualValue != null) {
            manualValue.setText(pct + "%");
            manualValue.setStateDescription(pct + "%");
            manualValue.setContentDescription(Loc.s(this, "MANUAL SPEED") + " " + pct + "%");
        }
        manualBar.setStateDescription(pct + "%");
        manualBar.setContentDescription(Loc.s(this, "MANUAL SPEED") + " " + pct + "%");
        updateManualAppearance();
    }

    private void syncHoldControls() {
        if (profile == null) return;
        int t = profile.holdTargetC;
        int d = profile.holdDutyPct;
        if (holdBar != null) {
            holdBar.setProgress(Math.max(0, Math.min(65, t - 30)));
            holdBar.setStateDescription(t + "°C");
            holdBar.setContentDescription(Loc.s(this, "HOLD") + " " + t + "°C");
        }
        if (holdDutyBar != null) {
            holdDutyBar.setProgress(Math.max(0, Math.min(100, d)));
            holdDutyBar.setStateDescription(d + "%");
            holdDutyBar.setContentDescription(Loc.s(this, "SPEED") + " " + d + "%");
        }
        if (holdValue != null) {
            holdValue.setText(t + "°C");
            holdValue.setStateDescription(t + "°C");
        }
        if (holdDutyValue != null) {
            holdDutyValue.setText(d + "%");
            holdDutyValue.setStateDescription(d + "%");
        }
    }

    private void commitManual() {
        main.removeCallbacks(manualCommitRunnable);
        if (!manualDirty) return;
        manualDirty = false;
        persistProfile();
        applyNow();
    }

    private void flushManualCommit() {
        if (manualDirty) commitManual();
    }

    private void selectContext(String pkg) {
        if (profileStore == null || prefs == null) return;
        selectedAppPkg = pkg == null ? "" : pkg;
        reloadUiFromProfile();
        if (profileStore.hasOverrides()) {
            PerAppFanService.refresh(this);
        }
        if (appSelector != null) {
            appSelector.post(new Runnable() {
                @Override
                public void run() {
                    if (resumed) focusView(appSelector);
                }
            });
        }
    }

    private void resetSelectedApp() {
        if (selectedAppPkg.isEmpty() || profileStore == null || prefs.autoPerfEnabled()) return;
        profileStore.removeApp(selectedAppPkg);
        if (profileStore.hasOverrides()) {
            PerAppFanService.refresh(this);
        } else {
            PerAppFanService.stop(this);
            if (prefs.fanControlEnabled() && !prefs.autoPerfEnabled()) {
                final Context app = getApplicationContext();
                executeWorker(() -> {
                    try {
                        FanControl.reconcile(app);
                    } catch (Throwable ignored) {
                    }
                });
            }
        }
        LToast.makeText(this, Loc.s(this, "Using global fan profile"), Toast.LENGTH_SHORT).show();
        selectContext("");
    }

    /** Presets, HOLD, CUSTOM, HIGH and an edited STOCK use Pavo's controller. */
    private boolean managedFanMode() {
        if (profile == null || prefs == null) return false;
        if (!prefs.fanControlEnabled() || prefs.autoPerfEnabled()) return false;
        return profile.isLoopMode(prefs, !selectedAppPkg.isEmpty());
    }

    private boolean hasStockEdit() {
        if (profile == null) return false;
        if (!selectedAppPkg.isEmpty()) {
            return profile.stockCurve != null && !profile.stockCurve.isEmpty();
        }
        return prefs != null && prefs.hasFanStockCurve();
    }

    private void toggleFanControl() {
        if (prefs == null || prefs.autoPerfEnabled()) return;
        boolean next = !prefs.fanControlEnabled();
        prefs.setFanControlEnabled(next);
        lastFingerprint = stateFingerprint();
        updateFanEnabledChip();
        if (!next) {
            main.removeCallbacks(applyDebounce);
            applyPending = false;
            main.removeCallbacks(manualCommitRunnable);
            manualDirty = false;
        }
        syncModeUi();
        updateFanEnabledChip();
        updateControlLock();
        updateLiveHint();
        final Context app = getApplicationContext();
        if (next) {
            executeWorker(() -> {
                try {
                    FanControl.reconcile(app);
                } catch (Throwable ignored) {
                }
            });
        } else {
            executeWorker(() -> {
                try {
                    FanControl.release(app);
                } catch (Throwable ignored) {
                }
            });
        }
    }

    private void updateFanEnabledChip() {
        if (fanEnabledChip == null || prefs == null) return;
        boolean on = prefs.fanControlEnabled();
        if (on == lastFanEnabledShown && fanEnabledChip.getBackground() != null
                && !fanEnabledChip.isFocused()) {
            return;
        }
        lastFanEnabledShown = on;
        String label = Loc.s(this, on ? "FAN ON" : "FAN OFF");
        fanEnabledChip.setText(label);
        fanEnabledChip.setTextColor(on ? GREEN : AMBER);
        if (fanEnabledChip.isFocused()) {
            fanEnabledChip.setBackground(Ui.focusRing(this, dp(10)));
        } else {
            fanEnabledChip.setBackground(Ui.rounded(on ? 0x2216C784 : 0x22FFC857,
                    dp(10), on ? 0x5569D98B : 0x55FFC857, dp(1)));
        }
        String state = Loc.s(this, on ? "ON" : "OFF");
        fanEnabledChip.setSelected(on);
        fanEnabledChip.setStateDescription(state);
        fanEnabledChip.setContentDescription(label + " · " + state);
    }

    // ------------------------------------------------------------------
    // Controller / navigation
    // ------------------------------------------------------------------

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (PavoInputService.isSystemFallbackButton(this, event)) return true;
        if (ControllerNav.isSyntheticStickDpad(event)) return true;
        if (appPicker != null) {
            if (appPicker.handleKey(event)) return true;
            return super.dispatchKeyEvent(event);
        }
        int code = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        boolean repeat = down && event.getRepeatCount() > 0;
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_BUTTON_B) {
            if (down && !repeat) finishAnimated();
            return true;
        }
        if (code == KeyEvent.KEYCODE_BUTTON_L1 || code == KeyEvent.KEYCODE_BUTTON_R1) {
            if (down && !repeat) jumpCard(code == KeyEvent.KEYCODE_BUTTON_R1 ? 1 : -1);
            return true;
        }
        View focus = getCurrentFocus();
        if (focus == curveView) {
            if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                ControllerNav.noteExternalDpad(event);
                if (down && !repeat) {
                    if (code == KeyEvent.KEYCODE_DPAD_UP) focusPreset();
                    else focusManualOrPreset();
                }
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                ControllerNav.noteExternalDpad(event);
                if (down) {
                    long now = SystemClock.uptimeMillis();
                    if (!repeat || now - graphDpadAt >= 90L) {
                        graphDpadAt = now;
                        curveView.moveSelection(
                                code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                    }
                }
                return true;
            }
        }
        if (focus instanceof SeekBar) {
            if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                ControllerNav.noteExternalDpad(event);
                if (down) {
                    long now = SystemClock.uptimeMillis();
                    if (!repeat || now - lastSeekKeyAt >= 55L) {
                        lastSeekKeyAt = now;
                        SeekBar bar = (SeekBar) focus;
                        if (bar.isEnabled()) {
                            boolean changed = bar.onKeyDown(code, event);
                            bar.onKeyUp(code, event);
                            if (changed) Haptics.tick(bar);
                        }
                    }
                }
                return true;
            }
        }
        if (nav != null && nav.dispatchKeyEvent(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (appPicker != null) return super.dispatchGenericMotionEvent(event);
        if (SliderStick.isGamepad(event)
                && event.getActionMasked() == MotionEvent.ACTION_MOVE) {
            View focus = getCurrentFocus();
            if (focus == curveView) {
                stopSliderStick();
                float lx = event.getAxisValue(MotionEvent.AXIS_X);
                float ly = event.getAxisValue(MotionEvent.AXIS_Y);
                float hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X);
                float hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y);
                float x = Math.abs(hatX) > Math.abs(lx) ? hatX : lx;
                float y = Math.abs(hatY) > Math.abs(ly) ? hatY : ly;
                float ry = StickScroll.rightY(event);
                boolean rightActive = StickScroll.active(ry);
                boolean rightHorizontal = Math.abs(SliderStick.rightX(event)) >= 0.5f;
                long now = SystemClock.uptimeMillis();
                if (rightActive) {
                    if (now - graphDutyStickAt >= 55L) {
                        graphDutyStickAt = now;
                        float power = Math.min(1f, (Math.abs(ry) - 0.18f) / 0.82f);
                        int steps = 1 + (power > 0.60f ? 1 : 0) + (power > 0.88f ? 1 : 0);
                        curveView.adjustSelectedDuty(ry < 0f ? steps : -steps);
                    }
                    return true;
                }
                if (rightHorizontal) return true;
                boolean xActive = Math.abs(x) >= 0.56f;
                boolean yActive = Math.abs(y) >= 0.56f;
                if (ControllerNav.externalDpadRecent()) {
                    if (xActive || yActive || rightActive) return true;
                }
                if (xActive && Math.abs(x) >= Math.abs(y)) {
                    if (now - graphSelectStickAt >= 170L) {
                        graphSelectStickAt = now;
                        curveView.moveSelection(x > 0f ? 1 : -1);
                    }
                    return true;
                }
                // Vertical stick movement falls through to nav so focus can leave the graph.
            } else if (focus instanceof SeekBar) {
                float ry = StickScroll.rightY(event);
                if (StickScroll.active(ry) && focus.isEnabled()) {
                    startSliderStick((SeekBar) focus, -ry);
                    return true;
                }
                boolean rightHorizontal = Math.abs(SliderStick.rightX(event)) >= 0.5f;
                if (stickSliderHeld) stopSliderStick();
                if (rightHorizontal) return true;
            } else if (stickSliderHeld) {
                stopSliderStick();
            }
            if (nav != null && nav.dispatchGenericMotionEvent(event)) return true;
            return super.dispatchGenericMotionEvent(event);
        }
        return super.dispatchGenericMotionEvent(event);
    }

    private void startSliderStick(SeekBar bar, float value) {
        if (bar == null) return;
        if (stickSliderBar != bar) SliderStick.reset(stickSliderBar);
        stickSliderBar = bar;
        stickSliderVal = value;
        if (!stickSliderHeld) {
            stickSliderHeld = true;
            main.removeCallbacks(sliderStickRepeat);
            main.post(sliderStickRepeat);
        }
    }

    private void stopSliderStick() {
        stickSliderHeld = false;
        stickSliderVal = 0f;
        sliderStickAt[0] = 0L;
        main.removeCallbacks(sliderStickRepeat);
        SliderStick.reset(stickSliderBar);
        stickSliderBar = null;
    }

    private void focusView(View target) {
        if (target == null || !target.isShown() || !target.isEnabled()
                || !target.isFocusable()) return;
        if (!target.requestFocus()) target.requestFocusFromTouch();
    }

    private void focusGraph() {
        if (curveView != null && curveView.isEnabled() && curveView.isFocusable()) {
            focusView(curveView);
            Haptics.tick(curveView);
        }
    }

    private void focusManual() {
        if (manualBar != null && manualBar.isEnabled() && manualBar.isFocusable()) {
            focusView(manualBar);
            Haptics.tick(manualBar);
        } else {
            focusPreset();
        }
    }

    private void focusManualOrPreset() {
        if (profile != null && profile.mode == MODE_HOLD && holdBar != null
                && holdBar.isEnabled() && holdBar.isFocusable() && holdBar.isShown()) {
            focusView(holdBar);
            Haptics.tick(holdBar);
        } else {
            focusManual();
        }
    }

    private View presetFocusView() {
        if (prefs == null) return null;
        if (prefs.autoPerfEnabled()) {
            String bias = prefs.autoPerfFanBias();
            for (int i = 0; i < autoBiasChips.size()
                    && i < AutoPerfTuner.FAN_BIAS_IDS.length; i++) {
                if (AutoPerfTuner.FAN_BIAS_IDS[i].equals(bias)) {
                    return autoBiasChips.get(i);
                }
            }
            return autoExitChip;
        }
        if (!prefs.fanControlEnabled()) return fanEnabledChip;
        int index = selectedIndex();
        if (index >= 0 && index < chips.size()) {
            View chip = chips.get(index);
            if (chip.isEnabled() && chip.isShown()) return chip;
        }
        return appSelector;
    }

    private void focusPresetDelayed() {
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!resumed) return;
                if (nav != null) nav.decorateFocusables();
                focusView(presetFocusView());
            }
        }, 80L);
    }

    private void focusPreset() {
        View preset = presetFocusView();
        if (preset != null) {
            focusView(preset);
            Haptics.tick(preset);
        }
    }

    private void focusChipAt(int index) {
        if (index >= 0 && index < chips.size()) {
            focusView(chips.get(index));
            Haptics.tick(chips.get(index));
        }
    }

    private void jumpCard(int direction) {
        List<View> anchors = new ArrayList<>();
        addAnchor(anchors, curveView);
        addAnchor(anchors, manualBar);
        if (profile != null && profile.mode == MODE_HOLD) addAnchor(anchors, holdBar);
        addAnchor(anchors, presetFocusView());
        if (anchors.isEmpty()) return;
        View focus = getCurrentFocus();
        int current = anchors.indexOf(focus);
        if (current < 0) current = 0;
        current = (current + (direction > 0 ? 1 : -1) + anchors.size()) % anchors.size();
        View target = anchors.get(current);
        focusView(target);
        Haptics.tick(target);
    }

    private void addAnchor(List<View> anchors, View v) {
        if (v == null || anchors.contains(v)) return;
        if (!v.isShown() || !v.isEnabled() || !v.isFocusable()) return;
        anchors.add(v);
    }

    private void repairFocusIfHidden() {
        View focused = getCurrentFocus();
        if (focused != null && focused.isShown() && focused.isEnabled()
                && focused.isFocusable()) {
            return;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                if (!resumed) return;
                View f = getCurrentFocus();
                if (f != null && f.isShown() && f.isEnabled() && f.isFocusable()) return;
                if (nav != null) nav.decorateFocusables();
                focusView(presetFocusView());
            }
        });
    }

    // ------------------------------------------------------------------
    // UI
    // ------------------------------------------------------------------

    private void buildUi() {
        boolean compact = Ui.heightDp(this) < 540 || Ui.widthDp(this) < 760;
        boolean narrow = Ui.widthDp(this) < 620;
        ControllerNav.RootLayout root = new ControllerNav.RootLayout(this);
        rootView = root;
        nav = new ControllerNav(this, root);
        root.setNavigator(nav);

        GlassPanel card = new GlassPanel(this, null, accent, 0x4D0B0E14, 26, true);
        card.setClearGlass(true);
        card.setClearBodyAlpha(0);
        card.setSurfaceAlpha(prefs.builtinTransparency() / 100f);
        card.setPadding(dp(22), dp(12), dp(22), dp(10));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        cardLp.setMargins(dp(14), dp(12), dp(14), dp(12));
        root.addView(card, cardLp);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        card.addView(column, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        column.addView(buildHeader(compact, narrow), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View divider = new View(this);
        divider.setBackgroundColor(0x22FFFFFF);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        dlp.topMargin = dp(6);
        column.addView(divider, dlp);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.TOP);
        if (compact) {
            ScrollView scroll = new ScrollView(this);
            scroll.setFillViewport(false);
            scroll.setClipToPadding(false);
            scroll.setVerticalScrollBarEnabled(false);
            scroll.addView(content, new ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            column.addView(scroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        } else {
            LinearLayout.LayoutParams contentLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            column.addView(content, contentLp);
        }

        // The graph gets the full width and its own card.
        LinearLayout curveCard = card(content, "", "");
        LinearLayout.LayoutParams curveLp =
                (LinearLayout.LayoutParams) curveCard.getLayoutParams();
        curveLp.topMargin = 0;
        if (compact) {
            curveLp.height = dp(narrow ? 170 : 205);
            curveLp.weight = 0f;
        } else {
            curveLp.height = 0;
            curveLp.weight = 1f;
        }
        curveCard.setLayoutParams(curveLp);
        curveCard.setPadding(0, 0, 0, 0);
        curveView = new FanCurveView(this);
        curveView.setMinimumHeight(dp(130));
        curveView.setCurve(displayedCurve());
        curveView.setListener(new FanCurveView.Listener() {
            @Override
            public void onCurveChanged(String value) {
                onCurveEdited(value);
            }
        });
        curveView.setHoldListener(new FanCurveView.HoldListener() {
            @Override
            public void onHoldMoved(int temp, int duty) {
                onHoldGraphMoved(temp, duty);
            }

            @Override
            public void onHoldReleased() {
                onHoldGraphReleased();
            }
        });
        curveCard.addView(curveView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout bottom = new LinearLayout(this);
        boolean stackBottom = compact && narrow;
        bottom.setOrientation(stackBottom ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.TOP);
        LinearLayout.LayoutParams bottomLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bottomLp.topMargin = dp(5);
        content.addView(bottom, bottomLp);

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        if (stackBottom) {
            bottom.addView(left, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rightLp.topMargin = dp(4);
            bottom.addView(right, rightLp);
        } else {
            LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(
                    0, compact ? ViewGroup.LayoutParams.WRAP_CONTENT
                    : ViewGroup.LayoutParams.MATCH_PARENT, 1.12f);
            leftLp.rightMargin = dp(5);
            bottom.addView(left, leftLp);
            LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.08f);
            rightLp.leftMargin = dp(5);
            if (compact) rightLp.topMargin = 0;
            bottom.addView(right, rightLp);
        }

        LinearLayout controlsCard = card(left, "", "");
        LinearLayout.LayoutParams controlsLp =
                (LinearLayout.LayoutParams) controlsCard.getLayoutParams();
        controlsLp.topMargin = dp(0);
        controlsLp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        controlsLp.weight = 0f;
        controlsCard.setLayoutParams(controlsLp);
        controlsCard.setPadding(dp(12), dp(8), dp(12), dp(8));

        LinearLayout sourceRow = segmentTrack();
        controlsCard.addView(sourceRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        srcCpu = sourceChip(sourceRow, "CPU", 0);
        srcGpu = sourceChip(sourceRow, "GPU", 1);
        srcMax = sourceChip(sourceRow, "BOTH", 2);

        LinearLayout responseRow = segmentTrack();
        LinearLayout.LayoutParams responseLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        responseLp.topMargin = dp(5);
        controlsCard.addView(responseRow, responseLp);
        for (int i = 0; i < RESPONSE_VALUES.length; i++) {
            addResponseChip(responseRow, RESPONSE_LABELS[i], RESPONSE_VALUES[i]);
        }
        styleSourceChips();
        styleResponseChips();

        curveHint = text("", 9f, MUTED, false);
        curveHint.setPadding(0, dp(5), 0, 0);
        curveHint.setSingleLine(false);
        controlsCard.addView(curveHint);

        // HOLD controls: target and speed.
        setupHoldControls(controlsCard);

        LinearLayout statsCard = card(right, "STATUS", "");
        LinearLayout.LayoutParams statsCardLp =
                (LinearLayout.LayoutParams) statsCard.getLayoutParams();
        statsCardLp.topMargin = dp(0);
        statsCard.setPadding(dp(12), dp(4), dp(12), dp(4));
        LinearLayout stats = new LinearLayout(this);
        stats.setOrientation(LinearLayout.HORIZONTAL);
        stats.setGravity(Gravity.CENTER_VERTICAL);
        rpmValue = stat(stats, "RPM", "—", 1f);
        dutyValue = stat(stats, "SPEED", "—", 1f);
        tempValue = stat(stats, "CPU", "—", 1f);
        gpuValue = stat(stats, "GPU", "—", 1f);
        statsCard.addView(stats, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout presets = card(right, "SYSTEM PRESET", "");
        if (presets.getChildCount() > 0 && presets.getChildAt(0) instanceof TextView) {
            presetTitle = (TextView) presets.getChildAt(0);
        }
        LinearLayout.LayoutParams presetsLp = (LinearLayout.LayoutParams) presets.getLayoutParams();
        presetsLp.topMargin = dp(4);
        presets.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout row3 = new LinearLayout(this);
        row3.setOrientation(LinearLayout.HORIZONTAL);
        presetRow1 = row1;
        presetRow2 = row2;
        presetRow3 = row3;
        presets.addView(row1, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams row2Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        row2Lp.topMargin = dp(5);
        presets.addView(row2, row2Lp);
        LinearLayout.LayoutParams row3Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        row3Lp.topMargin = dp(5);
        presets.addView(row3, row3Lp);
        for (int i = 0; i < MODE_VALUES.length; i++) {
            LinearLayout row = i < 4 ? row1 : i < 8 ? row2 : row3;
            addModeChip(row, FanProfile.label(this, MODE_VALUES[i]), MODE_VALUES[i]);
        }
        addAutoPresetChip(row3);
        autoFanRow = new LinearLayout(this);
        autoFanRow.setOrientation(LinearLayout.HORIZONTAL);
        autoFanRow.setVisibility(View.GONE);
        LinearLayout.LayoutParams autoRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        autoRowLp.topMargin = dp(5);
        presets.addView(autoFanRow, autoRowLp);
        for (String bias : AutoPerfTuner.FAN_BIAS_IDS) {
            addAutoBiasChip(autoFanRow, bias);
        }
        autoExitChip = createAutoChip();
        LinearLayout.LayoutParams exitLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        autoExitChip.setLayoutParams(exitLp);
        autoFanRow.addView(autoExitChip);
        styleAutoPresetChip(autoExitChip);

        if (!compact) {
            View leftFill = new View(this);
            left.addView(leftFill, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        }
        LinearLayout manual = card(left, "", "");
        LinearLayout.LayoutParams manualLp = (LinearLayout.LayoutParams) manual.getLayoutParams();
        manualLp.topMargin = dp(4);
        manual.setPadding(dp(12), dp(6), dp(12), dp(6));
        LinearLayout manualRow = new LinearLayout(this);
        manualRow.setOrientation(LinearLayout.HORIZONTAL);
        manualRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView ml = text(Loc.s(this, "MANUAL SPEED"), 9.5f, accent, true);
        ml.setLetterSpacing(0.08f);
        manualRow.addView(ml, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        manualBar = new SeekBar(this);
        manualBar.setMax(90);
        manualBar.setProgress(Math.max(0, Math.min(90, profile.manualPct - 10)));
        manualBar.setProgressTintList(ColorStateList.valueOf(accent));
        manualThumb = new GradientDrawable();
        manualThumb.setShape(GradientDrawable.OVAL);
        manualThumb.setColor(accent);
        manualThumb.setSize(dp(16), dp(16));
        manualBar.setThumb(manualThumb);
        manualBar.setThumbOffset(0);
        manualBar.setSplitTrack(false);
        manualBar.setDefaultFocusHighlightEnabled(false);
        manualBar.setFocusable(true);
        manualBar.setMinimumHeight(dp(36));
        manualBar.setPadding(dp(8), dp(2), dp(8), dp(2));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        barLp.leftMargin = dp(8);
        barLp.rightMargin = dp(8);
        manualRow.addView(manualBar, barLp);
        manualValue = text(profile.manualPct + "%", 11f, accent, true);
        manualRow.addView(manualValue);
        manual.addView(manualRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        manualBar.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                v.setBackground(hasFocus ? Ui.focusRing(FanActivity.this, dp(10)) : null);
                if (hasFocus) Haptics.tick(v);
            }
        });
        manualBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (suppress || !fromUser) return;
                if (prefs.autoPerfEnabled() || !prefs.fanControlEnabled()) return;
                int pct = progress + 10;
                profile.manualPct = FanProfile.clampPct(pct);
                if (manualValue != null) {
                    manualValue.setText(profile.manualPct + "%");
                    manualValue.setStateDescription(profile.manualPct + "%");
                }
                seekBar.setStateDescription(profile.manualPct + "%");
                if (profile.mode != PerfTuner.FAN_MANUAL) {
                    profile.mode = PerfTuner.FAN_MANUAL;
                    syncModeUi();
                } else {
                    refreshCurveDisplay();
                    updateLiveHint();
                }
                updateManualAppearance();
                manualDirty = true;
                main.removeCallbacks(manualCommitRunnable);
                main.postDelayed(manualCommitRunnable, 180L);
                Haptics.tick(seekBar);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                Haptics.key(seekBar);
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                Haptics.click(seekBar);
                commitManual();
            }
        });
        updateManualAppearance();

        setContentView(root);
        updateFanEnabledChip();
        styleChips();
        updateAutoUi();
        updateLiveHint();
    }

    private void setupHoldControls(LinearLayout controlsCard) {
        int holdColor = 0xFF4DD0E1;
        holdRow = new LinearLayout(this);
        holdRow.setOrientation(LinearLayout.VERTICAL);
        holdRow.setPadding(0, dp(2), 0, 0);

        LinearLayout targetTop = new LinearLayout(this);
        targetTop.setOrientation(LinearLayout.HORIZONTAL);
        targetTop.setGravity(Gravity.CENTER_VERTICAL);
        TextView holdLabel = text(Loc.s(this, "HOLD"), 9f, MUTED, true);
        targetTop.addView(holdLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        holdValue = text(profile.holdTargetC + "°C", 10f, holdColor, true);
        targetTop.addView(holdValue);
        holdRow.addView(targetTop, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        holdBar = new SeekBar(this);
        holdBar.setMax(65);
        holdBar.setProgress(Math.max(0, Math.min(65, profile.holdTargetC - 30)));
        holdBar.setProgressTintList(ColorStateList.valueOf(holdColor));
        GradientDrawable holdThumb = new GradientDrawable();
        holdThumb.setShape(GradientDrawable.OVAL);
        holdThumb.setColor(holdColor);
        holdThumb.setSize(dp(16), dp(16));
        holdBar.setThumb(holdThumb);
        holdBar.setThumbOffset(0);
        holdBar.setSplitTrack(false);
        holdBar.setDefaultFocusHighlightEnabled(false);
        holdBar.setFocusable(true);
        holdBar.setMinimumHeight(dp(36));
        holdBar.setPadding(dp(10), 0, dp(10), 0);
        holdRow.addView(holdBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout dutyTop = new LinearLayout(this);
        dutyTop.setOrientation(LinearLayout.HORIZONTAL);
        dutyTop.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams dutyTopLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dutyTopLp.topMargin = dp(2);
        TextView dutyLabel = text(Loc.s(this, "SPEED"), 9f, MUTED, true);
        dutyTop.addView(dutyLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        holdDutyValue = text(profile.holdDutyPct + "%", 10f, holdColor, true);
        dutyTop.addView(holdDutyValue);
        holdRow.addView(dutyTop, dutyTopLp);

        holdDutyBar = new SeekBar(this);
        holdDutyBar.setMax(100);
        holdDutyBar.setProgress(Math.max(0, Math.min(100, profile.holdDutyPct)));
        holdDutyBar.setProgressTintList(ColorStateList.valueOf(holdColor));
        GradientDrawable dutyThumb = new GradientDrawable();
        dutyThumb.setShape(GradientDrawable.OVAL);
        dutyThumb.setColor(holdColor);
        dutyThumb.setSize(dp(16), dp(16));
        holdDutyBar.setThumb(dutyThumb);
        holdDutyBar.setThumbOffset(0);
        holdDutyBar.setSplitTrack(false);
        holdDutyBar.setDefaultFocusHighlightEnabled(false);
        holdDutyBar.setFocusable(true);
        holdDutyBar.setMinimumHeight(dp(36));
        holdDutyBar.setPadding(dp(10), 0, dp(10), 0);
        holdRow.addView(holdDutyBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        holdBar.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                v.setBackground(hasFocus ? Ui.focusRing(FanActivity.this, dp(10)) : null);
                if (hasFocus) Haptics.tick(v);
            }
        });
        holdBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int t = progress + 30;
                if (holdValue != null) {
                    holdValue.setText(t + "°C");
                    holdValue.setStateDescription(t + "°C");
                }
                seekBar.setStateDescription(t + "°C");
                if (!fromUser || suppress) return;
                changeHoldTarget(t);
                Haptics.tick(seekBar);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                Haptics.key(seekBar);
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                Haptics.click(seekBar);
                flushApplyNow();
            }
        });
        holdDutyBar.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                v.setBackground(hasFocus ? Ui.focusRing(FanActivity.this, dp(10)) : null);
                if (hasFocus) Haptics.tick(v);
            }
        });
        holdDutyBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int d = progress;
                if (holdDutyValue != null) {
                    holdDutyValue.setText(d + "%");
                    holdDutyValue.setStateDescription(d + "%");
                }
                seekBar.setStateDescription(d + "%");
                if (!fromUser || suppress) return;
                changeHoldDuty(d);
                Haptics.tick(seekBar);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                Haptics.key(seekBar);
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                Haptics.click(seekBar);
                flushApplyNow();
            }
        });
        holdRow.setVisibility(View.GONE);
        controlsCard.addView(holdRow);
    }

    private View buildHeader(boolean compact, boolean narrow) {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout leftControls = new LinearLayout(this);
        leftControls.setOrientation(LinearLayout.HORIZONTAL);
        leftControls.setGravity(Gravity.CENTER_VERTICAL);

        appSelector = new LinearLayout(this);
        appSelector.setOrientation(LinearLayout.HORIZONTAL);
        appSelector.setGravity(Gravity.CENTER_VERTICAL);
        appSelector.setPadding(dp(6), dp(4), dp(8), dp(4));
        appSelector.setBackground(Ui.rounded(0x1EFFFFFF, dp(11), 0x33FFFFFF, dp(1)));
        appSelector.setClickable(true);
        appSelector.setFocusable(true);
        appSelector.setDefaultFocusHighlightEnabled(false);
        appSelector.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                openAppPicker();
            }
        });
        appSelector.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        v.setPressed(true);
                        v.requestFocus();
                        return true;
                    case MotionEvent.ACTION_UP:
                        v.setPressed(false);
                        appSelector.performClick();
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        return true;
                    default:
                        return true;
                }
            }
        });
        appSelector.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean focused) {
                v.setBackground(focused ? Ui.focusRing(FanActivity.this, dp(11))
                        : Ui.rounded(0x1EFFFFFF, dp(11), 0x33FFFFFF, dp(1)));
            }
        });
        appSelectorIcon = new ImageView(this);
        appSelectorIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        appSelector.addView(appSelectorIcon, new LinearLayout.LayoutParams(dp(24), dp(24)));
        appSelectorLabel = text(Loc.s(this, "ALL APPS"), 8.5f, TEXT, true);
        if (appSelectorLabel instanceof LTextView) {
            ((LTextView) appSelectorLabel).setLocalize(false);
        }
        appSelectorLabel.setSingleLine(true);
        appSelectorLabel.setEllipsize(TextUtils.TruncateAt.END);
        appSelectorLabel.setMaxWidth(dp(narrow ? 54 : 88));
        appSelectorLabel.setPadding(dp(5), 0, 0, 0);
        appSelector.addView(appSelectorLabel);
        LinearLayout.LayoutParams appLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        appLp.rightMargin = dp(5);
        leftControls.addView(appSelector, appLp);

        resetAppChip = text(Loc.s(this, "USE GLOBAL"), narrow ? 7.5f : 8f,
                StatusColors.WARN, true);
        resetAppChip.setLetterSpacing(0.04f);
        resetAppChip.setGravity(Gravity.CENTER);
        resetAppChip.setSingleLine(true);
        resetAppChip.setPadding(dp(7), dp(6), dp(7), dp(6));
        resetAppChip.setBackground(Ui.rounded(0x22FFC857, dp(10),
                0x55FFC857, dp(1)));
        resetAppChip.setVisibility(View.GONE);
        resetAppChip.setFocusable(true);
        resetAppChip.setDefaultFocusHighlightEnabled(false);
        resetAppChip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                resetSelectedApp();
            }
        });
        resetAppChip.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        v.setPressed(true);
                        v.requestFocus();
                        return true;
                    case MotionEvent.ACTION_UP:
                        v.setPressed(false);
                        resetAppChip.performClick();
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        return true;
                    default:
                        return true;
                }
            }
        });
        resetAppChip.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean focused) {
                v.setBackground(focused ? Ui.focusRing(FanActivity.this, dp(10))
                        : Ui.rounded(0x22FFC857, dp(10), 0x55FFC857, dp(1)));
            }
        });
        LinearLayout.LayoutParams resetLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        resetLp.rightMargin = dp(5);
        leftControls.addView(resetAppChip, resetLp);

        fanEnabledChip = text(Loc.s(this, "FAN ON"), narrow ? 7.5f : 8f, GREEN, true);
        fanEnabledChip.setLetterSpacing(0.04f);
        fanEnabledChip.setGravity(Gravity.CENTER);
        fanEnabledChip.setSingleLine(true);
        fanEnabledChip.setPadding(dp(7), dp(6), dp(7), dp(6));
        fanEnabledChip.setFocusable(true);
        fanEnabledChip.setDefaultFocusHighlightEnabled(false);
        fanEnabledChip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                toggleFanControl();
            }
        });
        fanEnabledChip.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean focused) {
                if (focused) v.setBackground(Ui.focusRing(FanActivity.this, dp(10)));
                else {
                    lastFanEnabledShown = !prefs.fanControlEnabled();
                    updateFanEnabledChip();
                }
            }
        });
        leftControls.addView(fanEnabledChip, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        top.addView(leftControls, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View spacer = new View(this);
        top.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        status = text("...", narrow ? 8.5f : 9.5f, AMBER, true);
        status.setGravity(Gravity.CENTER);
        status.setSingleLine(true);
        status.setEllipsize(TextUtils.TruncateAt.END);
        status.setMaxWidth(dp(narrow ? 74 : 150));
        status.setPadding(dp(9), dp(4), dp(9), dp(4));
        status.setBackground(Ui.rounded(0x22FFC857, dp(12), 0x66FFC857, dp(1)));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.rightMargin = dp(4);
        top.addView(status, slp);
        TextView close = text("×", narrow ? 21f : 23f, 0xCCFFFFFF, false);
        close.setGravity(Gravity.CENTER);
        close.setIncludeFontPadding(false);
        close.setFocusable(false);
        close.setPadding(dp(10), 0, dp(4), 0);
        close.setContentDescription(Loc.s(this, "Close"));
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finishAnimated();
            }
        });
        top.addView(close);
        header.addView(top, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams titlesLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titlesLp.topMargin = dp(2);
        TextView title = text("FAN CONTROL", 18f, TEXT, false);
        title.setTypeface(Fonts.display());
        title.setLetterSpacing(0.04f);
        title.setGravity(Gravity.CENTER);
        titles.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView sub = text(String.format(Loc.s(this, "%s  ·  ACTIVE COOLING"),
                DeviceProfile.get(this).name.toUpperCase()), 10f, MUTED, false);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, dp(2), 0, 0);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        titles.addView(sub, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        header.addView(titles, titlesLp);
        return header;
    }

    private void openAppPicker() {
        if (appPicker != null || rootView == null || prefs.autoPerfEnabled()) return;
        GlassPanel baseCard = PavoGlassActivity.largestGlassPanel(rootView);
        appPicker = new AppPickerStripView(this, prefs, selectedAppPkg, baseCard,
                new AppPickerStripView.Listener() {
                    @Override
                    public void onPick(String pkg, Apps.Entry entry) {
                        appPicker = null;
                        selectContext(pkg);
                    }

                    @Override
                    public void onClose() {
                        appPicker = null;
                    }
                });
        rootView.addView(appPicker, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        appPicker.bringToFront();
    }

    private void updateAppSelector() {
        if (appSelectorIcon == null || appSelectorLabel == null) return;
        String label = Loc.s(this, "ALL APPS");
        if (!selectedAppPkg.isEmpty()) {
            try {
                android.content.pm.PackageManager pm = getPackageManager();
                label = String.valueOf(pm.getApplicationLabel(
                        pm.getApplicationInfo(selectedAppPkg, 0)));
            } catch (Throwable ignored) {
                label = selectedAppPkg;
            }
        }
        boolean changedPkg = selectorPkgLoaded == null
                || !selectorPkgLoaded.equals(selectedAppPkg);
        if (changedPkg) {
            selectorPkgLoaded = selectedAppPkg;
            Bitmap bitmap = null;
            if (!selectedAppPkg.isEmpty()) {
                try {
                    android.content.pm.PackageManager pm = getPackageManager();
                    bitmap = Apps.drawableToBitmap(
                            pm.getApplicationIcon(selectedAppPkg), dp(26));
                } catch (Throwable ignored) {
                }
            }
            if (bitmap == null) {
                try {
                    bitmap = Apps.drawableToBitmap(getDrawable(R.mipmap.ic_launcher), dp(26));
                } catch (Throwable ignored) {
                }
            }
            appSelectorIcon.setImageBitmap(bitmap);
        }
        appSelectorLabel.setText(label);
        appSelector.setContentDescription(label);
        appSelector.setStateDescription(label);
        if (resetAppChip != null) {
            boolean show = !selectedAppPkg.isEmpty();
            int vis = show ? View.VISIBLE : View.GONE;
            if (resetAppChip.getVisibility() != vis) {
                boolean hadFocus = resetAppChip.isFocused();
                resetAppChip.setVisibility(vis);
                if (!show && hadFocus) {
                    appSelector.post(new Runnable() {
                        @Override
                        public void run() {
                            focusView(appSelector);
                        }
                    });
                }
            }
        }
    }

    private LinearLayout card(LinearLayout parent, String title, String hint) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(12), dp(8), dp(12), dp(8));
        box.setBackground(Ui.rounded(CARD_FILL, dp(18), CARD_BORDER, dp(1)));
        if (title != null && !title.isEmpty()) {
            TextView t = text(title, 10.5f, accent, true);
            t.setLetterSpacing(0.12f);
            t.setPadding(2, 0, 2, 0);
            box.addView(t);
        }
        if (hint != null && !hint.isEmpty()) {
            TextView h = text(hint, 9.5f, MUTED, false);
            h.setPadding(2, dp(2), 2, dp(5));
            box.addView(h);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(7);
        parent.addView(box, lp);
        return box;
    }

    private void addResponseChip(LinearLayout row, String label, final int value) {
        TextView chip = text(Loc.s(this, label), 8f, TEXT, true);
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setEllipsize(TextUtils.TruncateAt.END);
        chip.setAutoSizeTextTypeUniformWithConfiguration(6, 8, 1,
                TypedValue.COMPLEX_UNIT_SP);
        chip.setMinHeight(dp(30));
        chip.setPadding(dp(3), dp(2), dp(3), dp(2));
        chip.setFocusable(true);
        chip.setClickable(true);
        chip.setDefaultFocusHighlightEnabled(false);
        chip.setOnTouchListener(chipTouch(chip));
        chip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Haptics.click(v);
                setFanResponse(value);
            }
        });
        chip.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean hasFocus) {
                if (hasFocus) Haptics.tick(v);
                styleResponseChips();
            }
        });
        int index = value;
        if (index < 0 || index >= responseChips.length) return;
        responseChips[index] = chip;
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (row.getChildCount() > 0) lp.leftMargin = dp(4);
        row.addView(chip, lp);
    }

    private final TextView[] responseChips = new TextView[4];

    private void setFanResponse(int value) {
        if (prefs.autoPerfEnabled() || !prefs.fanControlEnabled()
                || !selectedAppPkg.isEmpty()) return;
        prefs.setFanResponse(value);
        lastFingerprint = stateFingerprint();
        styleResponseChips();
        final Context app = getApplicationContext();
        executeWorker(() -> {
            try {
                FanControl.reconcile(app);
            } catch (Throwable ignored) {
            }
        });
    }

    private void styleResponseChips() {
        if (prefs == null) return;
        int selected = prefs.fanResponse();
        for (int i = 0; i < responseChips.length; i++) {
            TextView chip = responseChips[i];
            if (chip == null) continue;
            boolean on = i == selected;
            if (on) {
                chip.setTextColor(0xFF071018);
                chip.setBackground(Ui.rounded(accent, dp(8),
                        chip.isFocused() ? 0xFFFFFFFF : 0x00000000, dp(2)));
            } else {
                chip.setTextColor(0xD9FFFFFF);
                chip.setBackground(chip.isFocused()
                        ? Ui.rounded(0x24FFFFFF, dp(8), 0xCCFFFFFF, dp(1))
                        : null);
            }
            String label = Loc.s(this, RESPONSE_LABELS[i]);
            String state = Loc.s(this, on ? "ON" : "OFF");
            chip.setSelected(on);
            chip.setStateDescription(state);
            chip.setContentDescription(label + " · " + state);
        }
    }

    private LinearLayout segmentTrack() {
        LinearLayout track = new LinearLayout(this);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setPadding(dp(2), dp(2), dp(2), dp(2));
        track.setBackground(Ui.rounded(0x14FFFFFF, dp(10), 0x22FFFFFF, dp(1)));
        return track;
    }

    private TextView sourceChip(LinearLayout row, String label, final int value) {
        TextView chip = text(Loc.s(this, label), 8f, TEXT, true);
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setEllipsize(TextUtils.TruncateAt.END);
        chip.setAutoSizeTextTypeUniformWithConfiguration(6, 8, 1,
                TypedValue.COMPLEX_UNIT_SP);
        chip.setMinHeight(dp(30));
        chip.setPadding(dp(3), dp(2), dp(3), dp(2));
        chip.setFocusable(true);
        chip.setClickable(true);
        chip.setDefaultFocusHighlightEnabled(false);
        chip.setOnTouchListener(chipTouch(chip));
        chip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Haptics.click(v);
                if (prefs.autoPerfEnabled() || !prefs.fanControlEnabled()
                        || !selectedAppPkg.isEmpty()) return;
                prefs.setFanTempSource(value);
                fanSource = value;
                lastFingerprint = stateFingerprint();
                styleSourceChips();
                final Context app = getApplicationContext();
                executeWorker(() -> {
                    try {
                        FanControl.reconcile(app);
                    } catch (Throwable ignored) {
                    }
                });
            }
        });
        chip.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override public void onFocusChange(View v, boolean hasFocus) {
                if (hasFocus) Haptics.tick(v);
                styleSourceChips();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (row.getChildCount() > 0) lp.leftMargin = dp(4);
        row.addView(chip, lp);
        return chip;
    }

    private void styleSourceChips() {
        if (prefs == null) return;
        TextView[] sourceChips = {srcCpu, srcGpu, srcMax};
        String[] labels = {"CPU", "GPU", "BOTH"};
        for (int i = 0; i < sourceChips.length; i++) {
            TextView chip = sourceChips[i];
            if (chip == null) continue;
            boolean on = fanSource == i;
            if (on) {
                chip.setTextColor(0xFF071018);
                chip.setBackground(Ui.rounded(accent, dp(8),
                        chip.isFocused() ? 0xFFFFFFFF : 0x00000000, dp(2)));
            } else {
                chip.setTextColor(0xD9FFFFFF);
                chip.setBackground(chip.isFocused()
                        ? Ui.rounded(0x24FFFFFF, dp(8), 0xCCFFFFFF, dp(1))
                        : null);
            }
            String label = Loc.s(this, labels[i]);
            String state = Loc.s(this, on ? "ON" : "OFF");
            chip.setSelected(on);
            chip.setStateDescription(state);
            chip.setContentDescription(label + " · " + state);
        }
    }

    private View.OnTouchListener chipTouch(final TextView chip) {
        return new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        v.setPressed(true);
                        v.requestFocus();
                        return true;
                    case MotionEvent.ACTION_UP:
                        v.setPressed(false);
                        chip.performClick();
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        return true;
                    default:
                        return true;
                }
            }
        };
    }

    private View.OnTouchListener longPressChipTouch(final TextView chip) {
        final long[] downAt = {0L};
        return new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downAt[0] = SystemClock.uptimeMillis();
                        v.setPressed(true);
                        v.requestFocus();
                        return true;
                    case MotionEvent.ACTION_UP:
                        boolean held = SystemClock.uptimeMillis() - downAt[0]
                                >= android.view.ViewConfiguration.getLongPressTimeout();
                        v.setPressed(false);
                        if (!held || !chip.performLongClick()) chip.performClick();
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        return true;
                    default:
                        return true;
                }
            }
        };
    }

    private TextView createAutoChip() {
        final TextView chip = text(Loc.s(this, "AUTO") + " " + Loc.s(this, "OFF"),
                10.5f, TEXT, true);
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setEllipsize(TextUtils.TruncateAt.END);
        chip.setAutoSizeTextTypeUniformWithConfiguration(7, 10, 1,
                TypedValue.COMPLEX_UNIT_SP);
        chip.setMinHeight(dp(38));
        chip.setPadding(dp(4), dp(7), dp(4), dp(7));
        chip.setFocusable(true);
        chip.setClickable(true);
        chip.setDefaultFocusHighlightEnabled(false);
        chip.setOnTouchListener(longPressChipTouch(chip));
        chip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                if (prefs == null) return;
                boolean next = !prefs.autoPerfEnabled();
                AutoPerfMode.setEnabled(FanActivity.this, next);
                lastFingerprint = stateFingerprint();
                updateAutoUi();
                refreshCurveDisplay();
                updateLiveHint();
                schedulePoll(0L);
                focusPresetDelayed();
            }
        });
        chip.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                if (hasFocus) Haptics.tick(v);
                styleAutoPresetChip(chip);
            }
        });
        return chip;
    }

    private void addAutoPresetChip(LinearLayout row) {
        autoChip = createAutoChip();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        lp.rightMargin = dp(5);
        row.addView(autoChip, lp);
        styleAutoPresetChip(autoChip);
    }

    private void addAutoBiasChip(LinearLayout row, final String bias) {
        final TextView chip = text(AutoPerfMode.fanBiasLabel(this, bias),
                10.5f, TEXT, true);
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setEllipsize(TextUtils.TruncateAt.END);
        chip.setAutoSizeTextTypeUniformWithConfiguration(7, 10, 1,
                TypedValue.COMPLEX_UNIT_SP);
        chip.setMinHeight(dp(40));
        chip.setPadding(dp(4), dp(7), dp(4), dp(7));
        chip.setFocusable(true);
        chip.setClickable(true);
        chip.setDefaultFocusHighlightEnabled(false);
        chip.setOnTouchListener(chipTouch(chip));
        chip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                applyAutoBias(bias);
            }
        });
        chip.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                if (hasFocus) Haptics.tick(v);
                styleAutoBiasChips();
            }
        });
        autoBiasChips.add(chip);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        lp.rightMargin = dp(5);
        row.addView(chip, lp);
        styleAutoBiasChip(chip, bias, false);
    }

    private void applyAutoBias(String bias) {
        if (prefs == null || !prefs.autoPerfEnabled()) return;
        AutoPerfMode.setFanBias(this, bias);
        lastFingerprint = stateFingerprint();
        styleAutoBiasChips();
        refreshCurveDisplay();
        updateLiveHint();
        schedulePoll(0L);
    }

    private void styleAutoBiasChip(TextView chip, String bias, boolean selected) {
        if (chip == null) return;
        int color = AutoPerfMode.fanBiasColor(bias);
        if (selected) {
            chip.setTextColor(0xFF071018);
            chip.setBackground(chip.isFocused()
                    ? Ui.rounded(color, dp(14), 0xCCFFFFFF, dp(2))
                    : Ui.rounded(color, dp(14)));
        } else if (chip.isFocused()) {
            chip.setTextColor(0xFFFFFFFF);
            chip.setBackground(Ui.rounded(HeatColor.withAlpha(color, 0x30),
                    dp(14), color, dp(1)));
        } else {
            chip.setTextColor(HeatColor.mixColor(color, 0xFFFFFFFF, 0.38f));
            chip.setBackground(Ui.rounded(HeatColor.withAlpha(color, 0x1C), dp(14),
                    HeatColor.withAlpha(color, 0x77), dp(1)));
        }
        String label = AutoPerfMode.fanBiasLabel(this, bias);
        String state = Loc.s(this, selected ? "ON" : "OFF");
        chip.setSelected(selected);
        chip.setStateDescription(state);
        chip.setContentDescription(label + " · " + state);
    }

    private void styleAutoBiasChips() {
        if (prefs == null) return;
        String selected = prefs.autoPerfFanBias();
        for (int i = 0; i < autoBiasChips.size()
                && i < AutoPerfTuner.FAN_BIAS_IDS.length; i++) {
            String bias = AutoPerfTuner.FAN_BIAS_IDS[i];
            styleAutoBiasChip(autoBiasChips.get(i), bias, bias.equals(selected));
        }
    }

    private void styleAutoPresetChip(TextView chip) {
        if (chip == null || prefs == null) return;
        boolean selected = prefs.autoPerfEnabled();
        int color = accent;
        String label = Loc.s(this, "AUTO") + " " + Loc.s(this, selected ? "ON" : "OFF");
        chip.setText(label);
        if (selected) {
            chip.setTextColor(0xFF071018);
            chip.setBackground(chip.isFocused()
                    ? Ui.rounded(color, dp(14), 0xCCFFFFFF, dp(2))
                    : Ui.rounded(color, dp(14)));
        } else if (chip.isFocused()) {
            chip.setTextColor(0xFFFFFFFF);
            chip.setBackground(Ui.rounded(HeatColor.withAlpha(color, 0x30),
                    dp(14), color, dp(1)));
        } else {
            chip.setTextColor(HeatColor.mixColor(color, 0xFFFFFFFF, 0.38f));
            chip.setBackground(Ui.rounded(HeatColor.withAlpha(color, 0x1C), dp(14),
                    HeatColor.withAlpha(color, 0x77), dp(1)));
        }
        String state = Loc.s(this, selected ? "ON" : "OFF");
        chip.setSelected(selected);
        chip.setStateDescription(state);
        chip.setContentDescription(label);
    }

    private void addModeChip(LinearLayout row, String label, final int value) {
        final TextView chip = text(label, 10f, TEXT, true);
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setEllipsize(TextUtils.TruncateAt.END);
        chip.setAutoSizeTextTypeUniformWithConfiguration(6, 10, 1,
                TypedValue.COMPLEX_UNIT_SP);
        chip.setMinHeight(dp(38));
        chip.setPadding(dp(3), dp(7), dp(3), dp(7));
        chip.setFocusable(true);
        chip.setClickable(true);
        chip.setDefaultFocusHighlightEnabled(false);
        chip.setOnTouchListener(longPressChipTouch(chip));
        chip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                selectMode(value);
            }
        });
        if (FanCurve.isPresetMode(value) || value == MODE_HOLD
                || value == MODE_CUSTOM || value == PerfTuner.FAN_SMART) {
            chip.setLongClickable(true);
            chip.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    Haptics.longPress(v);
                    resetMode(value);
                    return true;
                }
            });
        }
        chip.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                if (hasFocus) Haptics.tick(v);
                styleChip(chip, profile.mode == value, value);
            }
        });
        chips.add(chip);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        lp.rightMargin = dp(4);
        row.addView(chip, lp);
    }

    private void resetMode(int value) {
        if (prefs == null || prefs.autoPerfEnabled() || !prefs.fanControlEnabled()) return;
        boolean perApp = !selectedAppPkg.isEmpty();
        if (value == PerfTuner.FAN_SMART) {
            if (perApp) {
                profile.stockCurve = null;
                if (profile.mode == PerfTuner.FAN_SMART) {
                    persistProfile();
                    refreshCurveDisplay();
                    scheduleApply();
                } else {
                    persistProfile();
                }
            } else {
                prefs.resetFanStockCurve();
                profile.stockCurve = null;
                lastFingerprint = stateFingerprint();
                if (profile.mode == PerfTuner.FAN_SMART) {
                    refreshCurveDisplay();
                    applyNow();
                }
            }
        } else if (value == MODE_CUSTOM) {
            if (perApp) {
                if (profile.mode == MODE_CUSTOM) {
                    profile.curve = FanCurve.DEFAULT;
                    persistProfile();
                    refreshCurveDisplay();
                    scheduleApply();
                }
            } else {
                prefs.setFanCurve(FanCurve.DEFAULT);
                profile.curve = FanCurve.DEFAULT;
                lastFingerprint = stateFingerprint();
                if (profile.mode == MODE_CUSTOM) {
                    refreshCurveDisplay();
                    applyNow();
                }
            }
        } else if (value == MODE_HOLD) {
            profile.holdTargetC = 65;
            profile.holdDutyPct = 100;
            persistProfile();
            suppress = true;
            syncHoldControls();
            suppress = false;
            if (profile.mode == MODE_HOLD) {
                refreshCurveDisplay();
                updateLiveHint();
                scheduleApply();
            }
        } else if (FanCurve.isPresetMode(value)) {
            if (perApp) {
                if (profile.mode == value) {
                    profile.curve = FanCurve.presetCurve(prefs, value);
                    persistProfile();
                    refreshCurveDisplay();
                    scheduleApply();
                }
            } else {
                prefs.resetFanPresetCurve(value);
                lastFingerprint = stateFingerprint();
                if (profile.mode == value) {
                    refreshCurveDisplay();
                    applyNow();
                }
            }
        }
        updateLiveHint();
        LToast.makeText(this, Loc.s(this, modeLabel(value)) + " "
                + Loc.s(this, "RESET"), Toast.LENGTH_SHORT).show();
    }

    private void styleChip(TextView chip, boolean selected, int value) {
        if (chip == null) return;
        int color = presetColor(value);
        if (selected) {
            chip.setTextColor(0xFF071018);
            chip.setBackground(chip.isFocused()
                    ? Ui.rounded(color, dp(14), 0xCCFFFFFF, dp(2))
                    : Ui.rounded(color, dp(14)));
        } else if (chip.isFocused()) {
            chip.setTextColor(0xFFFFFFFF);
            chip.setBackground(Ui.rounded(HeatColor.withAlpha(color, 0x30), dp(14),
                    color, dp(1)));
        } else {
            chip.setTextColor(HeatColor.mixColor(color, 0xFFFFFFFF, 0.38f));
            chip.setBackground(Ui.rounded(HeatColor.withAlpha(color, 0x1C), dp(14),
                    HeatColor.withAlpha(color, 0x77), dp(1)));
        }
        String label = modeLabel(value);
        String state = Loc.s(this, selected ? "ON" : "OFF");
        chip.setSelected(selected);
        chip.setStateDescription(state);
        chip.setContentDescription(label + " · " + state);
    }

    private void styleChips() {
        if (profile == null) return;
        for (int i = 0; i < chips.size() && i < MODE_VALUES.length; i++) {
            styleChip(chips.get(i), profile.mode == MODE_VALUES[i], MODE_VALUES[i]);
        }
    }

    private TextView stat(LinearLayout row, String label, String value, float weight) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.END);
        TextView l = text(Loc.s(this, label), 7.5f, MUTED, true);
        l.setGravity(Gravity.END);
        l.setSingleLine(true);
        l.setEllipsize(TextUtils.TruncateAt.END);
        TextView v = text(value, 10.5f, TEXT, true);
        v.setSingleLine(true);
        v.setEllipsize(TextUtils.TruncateAt.END);
        v.setGravity(Gravity.END);
        v.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        box.addView(l, textLp);
        box.addView(v, textLp);
        row.addView(box, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, weight));
        return v;
    }

    private void syncModeUi() {
        if (prefs == null || profile == null) return;
        boolean prev = suppress;
        suppress = true;
        styleChips();
        if (holdRow != null) {
            holdRow.setVisibility(profile.mode == MODE_HOLD ? View.VISIBLE : View.GONE);
        }
        if (manualBar != null) {
            manualBar.setAlpha(profile.mode == PerfTuner.FAN_MANUAL ? 1f : 0.62f);
        }
        styleSourceChips();
        styleResponseChips();
        if (curveView != null) refreshCurveDisplay();
        updateControlLock();
        suppress = prev;
        updateLiveHint();
        repairFocusIfHidden();
    }

    private int selectedIndex() {
        if (profile == null) return -1;
        for (int i = 0; i < MODE_VALUES.length; i++) {
            if (MODE_VALUES[i] == profile.mode) return i;
        }
        return -1;
    }

    private void selectMode(int value) {
        if (prefs == null || profile == null) return;
        if (prefs.autoPerfEnabled() || !prefs.fanControlEnabled()) return;
        int next = FanProfile.normalizeMode(value);
        boolean perApp = !selectedAppPkg.isEmpty();
        int old = profile.mode;
        if (perApp && next != old) {
            if (FanCurve.isPresetMode(next)) {
                profile.curve = FanCurve.presetCurve(prefs, next);
            } else if (next == MODE_CUSTOM) {
                profile.curve = FanCurve.customCurve(prefs);
            }
        }
        profile.mode = next;
        if (!perApp && next == MODE_HOLD) {
            prefs.setTunerServicesEnabled(true);
            prefs.setPerfHoldEnabled(true);
            PerfTuneService.start(this);
        }
        syncModeUi();
        persistProfile();
        applyNow();
        updateLiveHint();
    }

    /** Graph shape for the currently selected context. */
    private String displayedCurve() {
        if (prefs == null || profile == null) return FanCurve.DEFAULT;
        if (prefs.autoPerfEnabled()) {
            return AutoPerfTuner.fanCurveForBias(prefs.autoPerfFanBias());
        }
        boolean perApp = !selectedAppPkg.isEmpty();
        int m = profile.mode;
        switch (m) {
            case PerfTuner.FAN_OFF:
                return FanCurve.flat(0);
            case PerfTuner.FAN_LOW:
                return FanCurve.flat(10);
            case PerfTuner.FAN_SMART:
                if (perApp) {
                    return profile.stockCurve != null && !profile.stockCurve.isEmpty()
                            ? FanCurve.sanitizeCurve(profile.stockCurve, FanCurve.STOCK_DEFAULT)
                            : systemStockCurveEffective();
                }
                return effectiveStockCurve();
            case PerfTuner.FAN_HIGH:
                return FanCurve.flat(100);
            case PerfTuner.FAN_MANUAL:
                return FanCurve.flat(profile.manualPct);
            case MODE_SMALL:
            case MODE_MEDIUM:
            case MODE_LARGE:
                if (perApp) {
                    return FanCurve.sanitizeCurve(profile.curve,
                            FanCurve.presetCurve(prefs, m));
                }
                return FanCurve.presetCurve(prefs, m);
            case MODE_HOLD:
                return FanCurve.holdFlatCurve(profile.holdTargetC, profile.holdDutyPct);
            case MODE_CUSTOM:
                if (perApp) {
                    return FanCurve.sanitizeCurve(profile.curve, FanCurve.DEFAULT);
                }
                return FanCurve.customCurve(prefs);
            default:
                return FanCurve.customCurve(prefs);
        }
    }

    private boolean curveEditable() {
        if (prefs == null || profile == null) return false;
        if (prefs.autoPerfEnabled() || !prefs.fanControlEnabled()) return false;
        int m = profile.mode;
        if (m == PerfTuner.FAN_SMART && !hasStockEdit()) {
            // Never turn the factory fallback into a saved STOCK edit before
            // Odin's real curve has been read on the worker.
            return stockCurveLoaded;
        }
        return m == PerfTuner.FAN_SMART || m == MODE_CUSTOM || FanCurve.isPresetMode(m);
    }

    private void refreshCurveDisplay() {
        if (curveView == null || prefs == null || profile == null) return;
        boolean auto = prefs.autoPerfEnabled();
        boolean fanOn = prefs.fanControlEnabled();
        boolean hold = profile.mode == MODE_HOLD;
        curveView.setCurve(displayedCurve());
        curveView.setEditable(curveEditable());
        curveView.setHoldDraggable(!auto && fanOn && hold);
        curveView.setTarget(hold ? profile.holdTargetC : 0f,
                hold ? profile.holdDutyPct : -1);
    }

    private String modeLabel(int value) {
        String label = FanProfile.label(this, value);
        return label == null ? Loc.s(this, "STOCK") : label;
    }

    private String curveForValue(int value) {
        boolean perApp = !selectedAppPkg.isEmpty();
        if (value == MODE_HOLD) {
            return FanCurve.holdFlatCurve(profile.holdTargetC, profile.holdDutyPct);
        }
        if (value == MODE_CUSTOM) {
            return perApp ? FanCurve.sanitizeCurve(profile.curve, FanCurve.DEFAULT)
                    : FanCurve.customCurve(prefs);
        }
        if (value == PerfTuner.FAN_SMART) {
            if (perApp) {
                return profile.stockCurve != null && !profile.stockCurve.isEmpty()
                        ? FanCurve.sanitizeCurve(profile.stockCurve, FanCurve.STOCK_DEFAULT)
                        : systemStockCurveEffective();
            }
            return effectiveStockCurve();
        }
        if (FanCurve.isPresetMode(value)) {
            return perApp
                    ? FanCurve.sanitizeCurve(profile.curve, FanCurve.presetCurve(prefs, value))
                    : FanCurve.presetCurve(prefs, value);
        }
        return FanCurve.flat(0);
    }

    private int presetDuty(int value) {
        float temp = currentTemp > 0 ? currentTemp : 40f;
        switch (value) {
            case PerfTuner.FAN_OFF:
                return 0;
            case PerfTuner.FAN_LOW:
                return 10;
            case PerfTuner.FAN_HIGH:
                return 100;
            case PerfTuner.FAN_MANUAL:
                return profile.manualPct;
            case PerfTuner.FAN_SMART:
            case MODE_SMALL:
            case MODE_MEDIUM:
            case MODE_LARGE:
            case MODE_HOLD:
            case MODE_CUSTOM:
                return FanCurve.dutyAt(curveForValue(value), temp);
            default:
                return FanCurve.dutyAt(displayedCurve(), temp);
        }
    }

    private void changeHoldTarget(int newTarget) {
        if (prefs == null || profile == null) return;
        if (prefs.autoPerfEnabled() || !prefs.fanControlEnabled()) return;
        int t = FanProfile.clampHoldTarget(newTarget);
        profile.holdTargetC = t;
        persistProfile();
        if (holdValue != null) {
            holdValue.setText(t + "°C");
            holdValue.setStateDescription(t + "°C");
        }
        if (holdBar != null) holdBar.setStateDescription(t + "°C");
        if (profile.mode == MODE_HOLD) refreshCurveDisplay();
        updateLiveHint();
        scheduleApply();
    }

    private void changeHoldDuty(int newDuty) {
        if (prefs == null || profile == null) return;
        if (prefs.autoPerfEnabled() || !prefs.fanControlEnabled()) return;
        int d = FanProfile.clampDuty(newDuty);
        profile.holdDutyPct = d;
        persistProfile();
        if (holdDutyValue != null) {
            holdDutyValue.setText(d + "%");
            holdDutyValue.setStateDescription(d + "%");
        }
        if (holdDutyBar != null) holdDutyBar.setStateDescription(d + "%");
        if (profile.mode == MODE_HOLD) refreshCurveDisplay();
        updateLiveHint();
        scheduleApply();
    }

    private void onHoldGraphMoved(int temp, int duty) {
        if (prefs == null || profile == null) return;
        if (prefs.autoPerfEnabled() || !prefs.fanControlEnabled()) return;
        int t = FanProfile.clampHoldTarget(temp);
        int d = FanProfile.clampDuty(duty);
        profile.holdTargetC = t;
        profile.holdDutyPct = d;
        persistProfile();
        boolean prev = suppress;
        suppress = true;
        if (holdBar != null) holdBar.setProgress(t - 30);
        if (holdDutyBar != null) holdDutyBar.setProgress(d);
        if (holdValue != null) {
            holdValue.setText(t + "°C");
            holdValue.setStateDescription(t + "°C");
        }
        if (holdDutyValue != null) {
            holdDutyValue.setText(d + "%");
            holdDutyValue.setStateDescription(d + "%");
        }
        suppress = prev;
        refreshCurveDisplay();
        updateLiveHint();
        scheduleApply();
    }

    private void onHoldGraphReleased() {
        if (prefs == null || profile == null) return;
        if (prefs.autoPerfEnabled() || !prefs.fanControlEnabled()) return;
        persistProfile();
        applyNow();
        refreshCurveDisplay();
        updateLiveHint();
    }

    private void onCurveEdited(String value) {
        if (prefs == null || profile == null) return;
        if (prefs.autoPerfEnabled() || !prefs.fanControlEnabled()) return;
        boolean perApp = !selectedAppPkg.isEmpty();
        int m = profile.mode;
        if (m == MODE_HOLD) return;
        if (FanCurve.isPresetMode(m)) {
            if (perApp) {
                profile.curve = FanCurve.sanitizeCurve(value,
                        FanCurve.presetCurve(prefs, m));
                persistProfile();
            } else {
                prefs.setFanPresetCurve(m, value);
                lastFingerprint = stateFingerprint();
            }
            scheduleApply();
            updateLiveHint();
            return;
        }
        if (m == MODE_CUSTOM) {
            profile.curve = FanCurve.sanitizeCurve(value, FanCurve.DEFAULT);
            persistProfile();
            scheduleApply();
            updateLiveHint();
            return;
        }
        if (m == PerfTuner.FAN_SMART) {
            if (!hasStockEdit() && !stockCurveLoaded) return;
            String stock = FanCurve.sanitizeCurve(value, FanCurve.STOCK_DEFAULT);
            profile.stockCurve = stock;
            if (!perApp) prefs.setFanStockCurve(stock);
            persistProfile();
            scheduleApply();
            updateLiveHint();
            return;
        }
        updateLiveHint();
    }

    private int presetColor(int value) {
        // Match the Performance Tuner's SMALL (red), MEDIUM (yellow-green)
        // and LARGE (green) preset chips.
        if (value == MODE_SMALL) return HeatColor.ramp(1f);
        if (value == MODE_MEDIUM) return HeatColor.ramp(1f / 3f);
        if (value == MODE_LARGE) return HeatColor.ramp(0f);
        if (value == MODE_HOLD) return 0xFF4DD0E1;
        // Control modes stay off the thermal ramp so they read as modes,
        // not as "how hot is it": grey off, blue auto, violet custom.
        if (value == PerfTuner.FAN_OFF) return 0xFF8C98A4;
        if (value == PerfTuner.FAN_SMART) return 0xFF5FB8FF;
        if (value == PerfTuner.FAN_HIGH) return 0xFFFF9F43;
        if (value == MODE_CUSTOM) return 0xFFB98CFF;
        return HeatColor.ramp(HeatColor.severity(presetDuty(value), currentTemp));
    }

    private void updateManualAppearance() {
        if (profile == null) return;
        int pct = profile.manualPct;
        int color = HeatColor.ramp(HeatColor.severity(pct, currentTemp));
        if (manualValue != null) {
            if (!String.valueOf(pct + "%").equals(String.valueOf(manualValue.getText()))) {
                manualValue.setText(pct + "%");
            }
            if (manualValue.getCurrentTextColor() != color) manualValue.setTextColor(color);
        }
        if (manualBar != null) {
            ColorStateList tint = manualBar.getProgressTintList();
            if (tint == null || tint.getDefaultColor() != color) {
                manualBar.setProgressTintList(ColorStateList.valueOf(color));
            }
        }
        if (manualThumb != null) manualThumb.setColor(color);
        lastManualPctShown = pct;
        lastManualTempShown = Math.round(currentTemp);
    }

    // ------------------------------------------------------------------
    // Master switch / lock / hints
    // ------------------------------------------------------------------

    private void updateAutoUi() {
        if (prefs == null || profile == null) return;
        autoMode = prefs.autoPerfEnabled();
        styleAutoPresetChip(autoChip);
        styleAutoPresetChip(autoExitChip);
        styleAutoBiasChips();
        if (presetTitle != null) {
            presetTitle.setText(Loc.s(this, autoMode ? "AUTO FAN" : "SYSTEM PRESET"));
        }
        if (presetRow1 != null) presetRow1.setVisibility(autoMode ? View.GONE : View.VISIBLE);
        if (presetRow2 != null) presetRow2.setVisibility(autoMode ? View.GONE : View.VISIBLE);
        if (presetRow3 != null) presetRow3.setVisibility(autoMode ? View.GONE : View.VISIBLE);
        if (autoFanRow != null) autoFanRow.setVisibility(autoMode ? View.VISIBLE : View.GONE);
        updateControlLock();
        updateLiveHint();
        repairFocusIfHidden();
    }

    private void updateControlLock() {
        if (prefs == null || profile == null) return;
        boolean auto = prefs.autoPerfEnabled();
        boolean fanOn = prefs.fanControlEnabled();
        boolean allow = !auto && fanOn;
        boolean perApp = !selectedAppPkg.isEmpty();
        float disabledAlpha = 0.38f;
        for (TextView chip : chips) {
            chip.setEnabled(allow);
            chip.setFocusable(allow);
            chip.setAlpha(allow ? 1f : disabledAlpha);
        }
        TextView[] source = {srcCpu, srcGpu, srcMax};
        boolean tuningAllowed = allow && !perApp;
        for (TextView chip : source) {
            if (chip == null) continue;
            chip.setEnabled(tuningAllowed);
            chip.setFocusable(tuningAllowed);
            chip.setAlpha(tuningAllowed ? 1f : disabledAlpha);
        }
        for (TextView chip : responseChips) {
            if (chip == null) continue;
            chip.setEnabled(tuningAllowed);
            chip.setFocusable(tuningAllowed);
            chip.setAlpha(tuningAllowed ? 1f : disabledAlpha);
        }
        if (manualBar != null) {
            manualBar.setEnabled(allow);
            manualBar.setFocusable(allow);
            manualBar.setAlpha(!allow ? disabledAlpha
                    : (profile.mode == PerfTuner.FAN_MANUAL ? 1f : 0.62f));
        }
        if (holdBar != null) {
            holdBar.setEnabled(allow);
            holdBar.setFocusable(allow);
            holdBar.setAlpha(allow ? 1f : disabledAlpha);
        }
        if (holdDutyBar != null) {
            holdDutyBar.setEnabled(allow);
            holdDutyBar.setFocusable(allow);
            holdDutyBar.setAlpha(allow ? 1f : disabledAlpha);
        }
        if (autoChip != null) {
            autoChip.setEnabled(!auto);
            autoChip.setFocusable(!auto);
            autoChip.setAlpha(!auto ? 1f : disabledAlpha);
        }
        for (TextView chip : autoBiasChips) {
            chip.setEnabled(auto);
            chip.setFocusable(auto);
            chip.setAlpha(1f);
        }
        if (autoExitChip != null) {
            autoExitChip.setEnabled(auto);
            autoExitChip.setFocusable(auto);
            autoExitChip.setAlpha(1f);
        }
        if (fanEnabledChip != null) {
            fanEnabledChip.setEnabled(!auto);
            fanEnabledChip.setFocusable(!auto);
            fanEnabledChip.setAlpha(auto ? disabledAlpha : 1f);
        }
        if (appSelector != null) {
            appSelector.setEnabled(!auto);
            appSelector.setFocusable(!auto);
            appSelector.setAlpha(auto ? disabledAlpha : 1f);
        }
        if (resetAppChip != null) {
            resetAppChip.setEnabled(!auto);
            resetAppChip.setFocusable(!auto);
            resetAppChip.setAlpha(auto ? disabledAlpha : 1f);
        }
        if (curveView != null) {
            curveView.setEnabled(allow);
            curveView.setFocusable(allow);
            curveView.setAlpha(allow ? 1f : disabledAlpha);
            curveView.setEditable(curveEditable());
            curveView.setHoldDraggable(allow && profile.mode == MODE_HOLD);
        }
    }

    private void updateLiveHint() {
        if (curveHint == null || prefs == null || profile == null) return;
        String text;
        int color;
        boolean visible = true;
        if (prefs.autoPerfEnabled()) {
            text = Loc.s(this, "AUTO") + " · "
                    + AutoPerfMode.fanBiasLabel(this, prefs.autoPerfFanBias());
            color = 0xB3FFFFFF;
        } else if (!prefs.fanControlEnabled()) {
            text = Loc.s(this, "Fan control is off");
            color = AMBER;
        } else if (profile.mode == MODE_HOLD) {
            visible = false;
            text = "";
            color = 0xB3FFFFFF;
        } else {
            String curveNav = "%s · right stick speed · D-pad/left stick point · L1/R1 cards";
            int m = profile.mode;
            if (m == MODE_CUSTOM) {
                text = String.format(Loc.s(this, curveNav), modeLabel(m));
                color = 0xB3FFFFFF;
            } else if (m == PerfTuner.FAN_SMART && hasStockEdit()) {
                text = String.format(Loc.s(this, curveNav),
                        modeLabel(m) + " · " + Loc.s(this, "MODIFIED"));
                color = 0xB3FFFFFF;
            } else if (FanCurve.isPresetMode(m)) {
                text = String.format(Loc.s(this, curveNav), modeLabel(m));
                color = 0xB3FFFFFF;
            } else if (m == PerfTuner.FAN_MANUAL) {
                text = String.format(Loc.s(this,
                        "MANUAL %d%% · right stick speed · D-pad/left stick point · L1/R1"),
                        profile.manualPct);
                color = MUTED;
            } else {
                text = String.format(Loc.s(this,
                        "SYSTEM %s · right stick speed · D-pad/left stick point · L1/R1"),
                        modeLabel(m));
                color = MUTED;
            }
        }
        String key = visible + "|" + color + "|" + text;
        if (key.equals(lastHintKey)) return;
        lastHintKey = key;
        curveHint.setVisibility(visible ? View.VISIBLE : View.GONE);
        curveHint.setText(text);
        curveHint.setTextColor(color);
        curveHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        curveHint.setStateDescription(text);
    }

    // ------------------------------------------------------------------
    // Live telemetry
    // ------------------------------------------------------------------

    private void schedulePoll(long delayMs) {
        main.removeCallbacks(pollStart);
        if (!resumed || !polling) return;
        if (delayMs <= 0L) main.post(pollStart);
        else main.postDelayed(pollStart, delayMs);
    }

    private void startPoll() {
        if (!polling || !resumed || pollInFlight || prefs == null) return;
        if (worker == null || worker.isShutdown()) return;
        final int gen = pollGeneration;
        pollInFlight = true;
        try {
            worker.execute(new Runnable() {
                @Override
                public void run() {
                    boolean stockChanged = false;
                    boolean stockReadyNow = false;
                    PerfTuner.State state = null;
                    boolean failed = false;
                    try {
                        Context app = getApplicationContext();
                        stockChanged = FanCurve.refreshSystemStockCurve(app);
                        if (stockChanged) {
                            probedStockCurve = FanCurve.systemStockCurve();
                        }
                        if (!stockCurveLoaded) {
                            boolean ready = stockChanged || probeStockCurveReady(app);
                            if (ready) {
                                stockCurveLoaded = true;
                                stockReadyNow = true;
                            }
                        }
                        PerfTuner.Root.ensure();
                        state = PerfTuner.readState(app);
                    } catch (Throwable t) {
                        failed = true;
                    }
                    final boolean fStock = stockChanged;
                    final boolean fStockReady = stockReadyNow;
                    final PerfTuner.State fState = state;
                    final boolean fFailed = failed;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (gen != pollGeneration) return;
                            pollInFlight = false;
                            if (!polling || !resumed || isFinishing() || isDestroyed()) return;
                            if (fStock && profile != null && profile.mode == PerfTuner.FAN_SMART
                                    && !hasStockEdit() && !prefs.autoPerfEnabled()) {
                                refreshCurveDisplay();
                            }
                            if (fStockReady && profile != null
                                    && profile.mode == PerfTuner.FAN_SMART
                                    && !hasStockEdit() && !prefs.autoPerfEnabled()) {
                                refreshCurveDisplay();
                                updateControlLock();
                                updateLiveHint();
                            }
                            if (fFailed || fState == null) {
                                applyOfflineState();
                            } else {
                                applyState(fState);
                            }
                            syncExternalFingerprint();
                            if (polling && resumed) schedulePoll(850L);
                        }
                    });
                }
            });
        } catch (Throwable t) {
            pollInFlight = false;
        }
    }

    /**
     * Worker-only: check whether the real STOCK curve has been read. A parse
     * failure or a still-throttled refresh leaves this false so the next poll
     * retries instead of allowing a factory-default curve to be saved.
     */
    private boolean probeStockCurveReady(Context app) {
        long now = SystemClock.uptimeMillis();
        if (now - lastStockProbeAt < 2500L) return false;
        lastStockProbeAt = now;
        try {
            if (!PServer.available()) return false;
            String xml = PServer.exec(STOCK_XML_CMD, 2500L);
            String parsed = FanCurve.vendorStockCurveFromXml(xml);
            if (parsed == null || parsed.isEmpty()) return false;
            // The worker parsed the real Odin settings curve. Use it for the
            // graph/next edit even if FanCurve's 30 s refresh throttle has not
            // copied it into its cache yet.
            probedStockCurve = parsed;
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void syncExternalFingerprint() {
        if (prefs == null || profileStore == null) return;
        String fp = stateFingerprint();
        if (fp.equals(lastFingerprint)) return;
        lastFingerprint = fp;
        reloadUiFromProfile();
    }

    private void applyOfflineState() {
        String text = Loc.s(this, "OFFLINE");
        setStatus(text, "OFFLINE", RED, 0x22FF5C6C, 0x66FF8A80);
    }

    private void setStatus(String text, String key, int color,
                           int fill, int stroke) {
        if (status == null) return;
        if (!key.equals(lastStatusKey)) {
            lastStatusKey = key;
            setTextIfChanged(status, text);
            if (status.getCurrentTextColor() != color) status.setTextColor(color);
            status.setBackground(Ui.rounded(fill, dp(12), stroke, dp(1)));
            status.setStateDescription(text);
            status.setContentDescription(text);
        } else {
            setTextIfChanged(status, text);
        }
    }

    private boolean setTextIfChanged(TextView view, CharSequence text) {
        if (view == null || text == null) return false;
        CharSequence current = view.getText();
        if (current != null && current.toString().contentEquals(text)) return false;
        view.setText(text);
        return true;
    }

    private void applyState(PerfTuner.State state) {
        if (state == null || state.fan == null || prefs == null || profile == null) {
            applyOfflineState();
            return;
        }
        PerfTuner.Fan fan = state.fan;
        boolean fanRunning = fan.state != 0 && profile.mode != PerfTuner.FAN_OFF;
        int actualDuty = 0;
        if (fanRunning) {
            if (fan.period > 0) {
                actualDuty = Math.max(0, Math.min(100,
                        Math.round(fan.duty * 100f / fan.period)));
            } else if (fan.speedPref > 0) {
                actualDuty = Math.max(0, Math.min(100, Math.round(fan.speedPref / 500f)));
            }
        }
        int measuredRpm = fanRunning ? Math.max(0, fan.rpm) : 0;
        boolean estimated = measuredRpm <= 0 && fanRunning && actualDuty > 0;
        int displayRpm = measuredRpm > 0 ? measuredRpm
                : (fanRunning ? PerfTuner.estimatedRpm(actualDuty) : 0);
        // Follow whichever damped Loop temperature is active.
        float temp = FanControl.controlTemp();
        if (temp <= 0f) {
            temp = FanCurve.sourceTemp(state.cpuTemp, state.gpuTemp, prefs.fanTempSource());
        }
        if (temp > 0 && Float.isFinite(temp)) currentTemp = temp;

        if (rpmValue != null) {
            String rpmText = displayRpm > 0
                    ? (estimated ? "~" : "") + String.format(Locale.US, "%,d", displayRpm)
                    : (fanRunning ? "0" : "—");
            if (!rpmText.equals(lastRpmText)) {
                lastRpmText = rpmText;
                rpmValue.setText(rpmText);
                String desc = Loc.s(this, displayRpm > 0
                        ? (estimated ? "Estimated from the fan drive level" : "Measured fan speed")
                        : (fanRunning ? "Fan stopped" : "Fan speed unavailable"));
                rpmValue.setContentDescription(rpmText + " · " + desc);
                rpmValue.setStateDescription(rpmText);
            }
        }
        if (dutyValue != null) {
            String dutyText = actualDuty + "%";
            if (!dutyText.equals(lastDutyText)) {
                lastDutyText = dutyText;
                dutyValue.setText(dutyText);
                dutyValue.setContentDescription(Loc.s(this, "SPEED") + " " + dutyText);
                dutyValue.setStateDescription(dutyText);
            }
            int dutyColor = HeatColor.ramp(HeatColor.fanSeverity(
                    actualDuty, displayRpm, currentTemp));
            if (dutyColor != lastDutyColor) {
                lastDutyColor = dutyColor;
                dutyValue.setTextColor(dutyColor);
            }
        }
        if (tempValue != null) {
            String tempText = temp > 0 ? Math.round(temp) + "°" : "—";
            if (!tempText.equals(lastTempText)) {
                lastTempText = tempText;
                tempValue.setText(tempText);
                tempValue.setContentDescription(Loc.s(this, "CPU") + " " + tempText);
                tempValue.setStateDescription(tempText);
            }
            int heatColor = HeatColor.ramp(HeatColor.severity(0, currentTemp));
            if (heatColor != lastTempColor) {
                lastTempColor = heatColor;
                tempValue.setTextColor(heatColor);
            }
        }
        if (gpuValue != null) {
            String gpuText = state.gpuTemp > 0 ? Math.round(state.gpuTemp) + "°" : "—";
            if (!gpuText.equals(lastGpuText)) {
                lastGpuText = gpuText;
                gpuValue.setText(gpuText);
                gpuValue.setContentDescription(Loc.s(this, "GPU") + " " + gpuText);
                gpuValue.setStateDescription(gpuText);
            }
            int gpuColor = state.gpuTemp > 0
                    ? HeatColor.ramp(HeatColor.severity(0, state.gpuTemp)) : 0x55FFFFFF;
            if (gpuColor != lastGpuColor) {
                lastGpuColor = gpuColor;
                gpuValue.setTextColor(gpuColor);
            }
        }
        if (lastManualPctShown != profile.manualPct
                || lastManualTempShown != Math.round(currentTemp)) {
            updateManualAppearance();
        }
        if (curveView != null) curveView.setLive(currentTemp, actualDuty, displayRpm);
        if (state.root) {
            String ex = PerfTuner.Root.executionName();
            String text = ex == null ? Loc.s(this, "ROOT") : ex;
            setStatus(text, "ROOT|" + text, GREEN, 0x1816C784, 0x4469D98B);
        } else {
            applyOfflineState();
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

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

    private TextView text(String value, float sp, int color, boolean medium) {
        TextView v = new LTextView(this);
        v.setText(value);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        v.setTextColor(color);
        v.setTypeface(Fonts.ui(medium));
        return v;
    }

    private int dp(int value) {
        return Ui.dp(this, value);
    }
}
