package com.ben.pavo;

import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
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

    static final int MODE_CURVE = 7;
    static final int MODE_SMALL = FanProfile.MODE_SMALL;
    static final int MODE_MEDIUM = FanProfile.MODE_MEDIUM;
    static final int MODE_LARGE = FanProfile.MODE_LARGE;
    static final int MODE_HOLD = FanProfile.MODE_HOLD;
    static final int MODE_CUSTOM = FanProfile.MODE_CUSTOM;

    private int accent = 0xFFA9BEFF;
    private static final int TEXT = 0xF2FFFFFF;
    private static final int MUTED = 0x88FFFFFF;
    private static final int GREEN = StatusColors.OK;
    private static final int AMBER = StatusColors.WARN;
    private static final int RED = StatusColors.ALERT;
    private static final int CARD_FILL = 0x12FFFFFF;
    private static final int CARD_BORDER = 0x22FFFFFF;

    private static final int[] MODE_VALUES = {
            PerfTuner.FAN_OFF, PerfTuner.FAN_SMART, PerfTuner.FAN_HIGH,
            MODE_SMALL, MODE_MEDIUM, MODE_LARGE, MODE_HOLD, MODE_CUSTOM
    };
    private static final String[] MODE_LABELS = {
            "OFF", "STOCK", "HIGH", "SMALL", "MEDIUM", "LARGE", "HOLD", "CUSTOM"
    };

    private final Handler main = new Handler(Looper.getMainLooper());
    private final long[] sliderStickAt = {0L};
    private long graphSelectStickAt;
    private long graphDutyStickAt;
    private long graphDpadAt;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final List<TextView> chips = new ArrayList<>();

    private Prefs prefs;
    private FanProfileStore profileStore;
    private FrameLayout rootView;
    private LinearLayout appSelector;
    private ImageView appSelectorIcon;
    private TextView appSelectorLabel;
    private TextView resetAppChip;
    private TextView fanEnabledChip;
    private TextView autoChip;
    private TextView presetTitle;
    private LinearLayout presetRow1;
    private LinearLayout presetRow2;
    private LinearLayout presetRow3;
    private LinearLayout autoFanRow;
    private TextView autoExitChip;
    private final List<TextView> autoBiasChips = new ArrayList<>();
    private boolean autoMode;
    private AppPickerStripView appPicker;
    private String selectedAppPkg = "";
    private boolean resumed;
    private boolean localCurve;
    private boolean curveManualHeld;
    private FanCurveView curveView;
    private FanBackView backView;
    private TextView demoChip;
    private boolean demoActive;
    private long demoStart;
    private TextView rpmValue;
    private TextView dutyValue;
    private TextView tempValue;
    private TextView gpuValue;
    private TextView status;
    private TextView curveHint;
    private TextView srcCpu, srcGpu, srcMax, srcInfo;
    private int fanSource;
    private SeekBar manualBar;
    private TextView manualValue;
    private GradientDrawable manualThumb;
    private LinearLayout holdRow;
    private SeekBar holdBar;
    private TextView holdValue;
    private SeekBar holdDutyBar;
    private TextView holdDutyValue;
    private int holdTarget = 65;
    private int holdDuty = 100;
    private String holdDragBaseCurve;
    private int holdDragBaseDuty;
    private String holdDragTargetCurve;
    private int holdDragTarget;
    private float currentTemp = 40f;

    private int mode;
    private int manualPct;
    private String curve;
    private final FanCurveController curveController = new FanCurveController();
    private final FanTempGuard tempGuard = new FanTempGuard();
    private final TextView[] responseChips = new TextView[4];
    private boolean polling;
    private boolean suppress;
    private boolean applying;
    private int lastDuty = -1;
    private final Runnable manualApply = new Runnable() {
        @Override
        public void run() {
            if (!prefs.fanControlEnabled() || prefs.autoPerfEnabled()) return;
            final int percent = manualPct;
            worker.execute(new Runnable() {
                @Override
                public void run() {
                    if (!VendorFan.setPercent(percent)) {
                        PerfTuner.setFanManual(percent);
                    }
                }
            });
        }
    };
    private final Runnable curveServiceUpdate = new Runnable() {
        @Override
        public void run() {
            if (mode != MODE_CURVE || prefs.autoPerfEnabled()) return;
            if (profileStore != null && profileStore.hasOverrides()) startLocalCurve();
            else FanControl.update(FanActivity.this);
        }
    };
    private final Runnable localCurveTick = new Runnable() {
        @Override
        public void run() {
            if (!localCurve || !resumed || mode != MODE_CURVE
                    || !prefs.fanControlEnabled() || prefs.autoPerfEnabled()) return;
            if (ExternalTuner.ownsFan(FanActivity.this)) {
                // Another tuner drives the fan for its game; take it back cleanly.
                curveController.reset();
                curveManualHeld = false;
                main.postDelayed(this, 1500L);
                return;
            }
            final String currentCurve = curve;
            worker.execute(new Runnable() {
                @Override
                public void run() {
                    float[] temps = PerfTuner.readTemperaturesRaw();
                    float temp = FanCurve.sourceTemp(temps[0], temps[1],
                            new Prefs(FanActivity.this).fanTempSource());
                    temp = tempGuard.resolve(temp);
                    curveController.setResponse(new Prefs(FanActivity.this).fanResponse());
                    int duty = curveController.next(currentCurve, temp,
                            SystemClock.uptimeMillis());
                    if (duty >= 0) {
                        if (!VendorFan.setPercent(duty)) {
                            if (curveManualHeld) PerfTuner.setFanDuty(duty);
                            else {
                                PerfTuner.setFanManual(duty);
                                curveManualHeld = true;
                            }
                        }
                    } else if (curveManualHeld && PerfTuner.fanManualDrifted(
                            FanActivity.this, curveController.applied())) {
                        if (!VendorFan.setPercent(curveController.applied())) {
                            PerfTuner.setFanManual(curveController.applied());
                        }
                    }
                }
            });
            main.postDelayed(this, 1500L);
        }
    };

    private final Runnable demoTick = new Runnable() {
        @Override
        public void run() {
            if (!demoActive || backView == null) return;
            long t = android.os.SystemClock.uptimeMillis() - demoStart;
            float p = (t % 16000L) / 16000f;
            float heat;
            if (p < 0.12f) {
                heat = 0.06f + 0.06f * (p / 0.12f);
            } else if (p < 0.55f) {
                float q = (p - 0.12f) / 0.43f;
                heat = 0.12f + 0.84f * (q * q * (3f - 2f * q));
            } else if (p < 0.70f) {
                heat = 0.96f + 0.04f * (float) Math.sin((p - 0.70f) * 90f);
            } else {
                float q = (p - 0.70f) / 0.30f;
                heat = 0.96f * (1f - q * q * (3f - 2f * q));
            }
            int duty = Math.round(4f + 96f * heat);
            int rpm = Math.round(500f + 9300f * heat);
            float cpu = 33f + 48f * heat;
            float gpu = 31f + 44f * heat;
            backView.setTelemetry(rpm, duty, cpu, gpu);
            if (rpmValue != null) {
                rpmValue.setText(String.format(Locale.US, "%,d", rpm));
                dutyValue.setText(duty + "%");
                tempValue.setText(Math.round(cpu) + "°");
                if (gpuValue != null) gpuValue.setText(Math.round(gpu) + "°");
                dutyValue.setTextColor(HeatColor.ramp(
                        HeatColor.fanSeverity(duty, rpm, Math.max(cpu, gpu))));
                tempValue.setTextColor(HeatColor.ramp(
                        HeatColor.severity(0, Math.max(cpu, gpu))));
            }
            if (curveView != null) curveView.setLive(cpu, duty, rpm);
            main.postDelayed(this, 50L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ThemeColors.initialize(this);
        accent = ThemeColors.accent();
        prefs = new Prefs(this);
        profileStore = new FanProfileStore(this);
        FanProfile global = FanProfile.fromPrefs(prefs);
        mode = global.mode;
        manualPct = global.manualPct;
        curve = global.curve;
        fanSource = prefs.fanTempSource();
        holdTarget = prefs.fanHoldTargetC();
        holdDuty = prefs.fanHoldDuty();
        buildUi();
        styleSourceChips();
        hideBars();
        updateAppSelector();
        syncModeUi();
        updateAutoUi();
        PerAppFanService.setTunerVisible(true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        PerAppFanService.setTunerVisible(true);
        updateFanEnabledChip();
        updateAutoUi();
        hideBars();
        hidePerformanceOverlay();
        polling = true;
        main.post(poll);
        if (profileStore.hasOverrides()) {
            FanControl.stop(this);
            PerAppFanService.start(this);
            if (mode == MODE_CURVE) startLocalCurve(); else stopLocalCurve();
        } else {
            stopLocalCurve();
            if (PerAppFanService.isRunning()) PerAppFanService.stop(this);
            if (managedFanMode()) {
                FanControl.start(this);
            } else {
                // Re-apply OFF/LOW/MANUAL on every resume.  Merely stopping
                // the controller leaves the blower at its last duty, which is
                // why OFF sometimes appeared not to work.
                applyProfileFanMode();
            }
        }
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                View preset = presetFocusView();
                if (preset != null) preset.requestFocus();
            }
        }, 140L);
    }

    @Override
    protected void onPause() {
        resumed = false;
        polling = false;
        if (demoActive) stopFanDemo(false);
        stopLocalCurve();
        if (appPicker != null) {
            appPicker.dismiss();
            appPicker = null;
        }
        main.removeCallbacks(poll);
        main.removeCallbacks(manualApply);
        main.removeCallbacks(curveServiceUpdate);
        PerAppFanService.setTunerVisible(false);
        if (profileStore != null && profileStore.hasOverrides()) {
            PerAppFanService.refresh(this);
        } else if (managedFanMode()) {
            FanControl.start(this);
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        PerAppFanService.setTunerVisible(false);
        if (profileStore != null && profileStore.hasOverrides()) {
            PerAppFanService.refresh(this);
        }
        stopLocalCurve();
        worker.shutdownNow();
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (appPicker != null) {
            if (appPicker.handleKey(event)) return true;
            return super.dispatchKeyEvent(event);
        }
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_BUTTON_A
                || code == KeyEvent.KEYCODE_DPAD_CENTER
                || code == KeyEvent.KEYCODE_ENTER) {
            if (event.getAction() == KeyEvent.ACTION_DOWN
                    && event.getRepeatCount() == 0) {
                View focused = getCurrentFocus();
                if (focused != null && focused != curveView
                        && !(focused instanceof SeekBar) && focused.isClickable()) {
                    focused.performClick();
                }
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_BUTTON_L1 || code == KeyEvent.KEYCODE_BUTTON_R1) {
            if (event.getAction() == KeyEvent.ACTION_DOWN
                    && event.getRepeatCount() == 0) {
                jumpCard(code == KeyEvent.KEYCODE_BUTTON_R1 ? 1 : -1);
            }
            return true;
        }
        View focus = getCurrentFocus();
        if (focus == curveView) {
            if (ControllerNav.isSyntheticStickDpad(event)) return true;
            ControllerNav.noteExternalDpad(event);
            if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (event.getAction() == KeyEvent.ACTION_DOWN
                        && event.getRepeatCount() == 0) {
                    if (code == KeyEvent.KEYCODE_DPAD_UP) focusPreset();
                    else focusManual();
                }
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    long now = android.os.SystemClock.uptimeMillis();
                    if (event.getRepeatCount() == 0 || now - graphDpadAt >= 90L) {
                        graphDpadAt = now;
                        curveView.moveSelection(
                                code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                    }
                }
                return true;
            }
        }
        if (focus == manualBar) {
            if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_UP
                    || code == KeyEvent.KEYCODE_DPAD_RIGHT || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (event.getAction() == KeyEvent.ACTION_DOWN
                        && event.getRepeatCount() == 0) {
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_UP) {
                        focusGraph();
                    } else {
                        focusPreset();
                    }
                }
                return true;
            }
        }
        int chipIndex = chipIndexForFocus(focus);
        if (chipIndex >= 0) {
            int chipRow = chipIndex / 3;
            if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (event.getAction() == KeyEvent.ACTION_DOWN
                        && event.getRepeatCount() == 0) {
                    if (code == KeyEvent.KEYCODE_DPAD_UP) {
                        if (chipRow == 0) focusGraph();
                        else focusChipAt(chipIndex - 3);
                    } else {
                        if (chipRow >= 2) focusManual();
                        else focusChipAt(chipIndex + 3);
                    }
                }
                return true;
            }
        }
        boolean manualAutoFocused = focus == autoChip;
        if (manualAutoFocused) {
            if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (event.getAction() == KeyEvent.ACTION_DOWN
                        && event.getRepeatCount() == 0) {
                    if (code == KeyEvent.KEYCODE_DPAD_UP) focusChipAt(5);
                    else focusManual();
                }
                return true;
            }
        }
        boolean autoBiasFocused = focus == autoExitChip;
        if (!autoBiasFocused) {
            for (TextView chip : autoBiasChips) {
                if (chip == focus) {
                    autoBiasFocused = true;
                    break;
                }
            }
        }
        if (autoBiasFocused) {
            if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (event.getAction() == KeyEvent.ACTION_DOWN
                        && event.getRepeatCount() == 0) {
                    if (code == KeyEvent.KEYCODE_DPAD_UP) focusGraph();
                    else focusManual();
                }
                return true;
            }
        }
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_BUTTON_B) {
            if (event.getAction() == KeyEvent.ACTION_DOWN
                    && event.getRepeatCount() == 0) finishAnimated();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (SliderStick.isGamepad(event)
                && event.getActionMasked() == MotionEvent.ACTION_MOVE) {
            View focus = getCurrentFocus();
            if (focus == curveView) {
                float lx = event.getAxisValue(MotionEvent.AXIS_X);
                long now = android.os.SystemClock.uptimeMillis();
                if (ControllerNav.externalDpadRecent()) return true;
                if (Math.abs(lx) > 0.56f && now - graphSelectStickAt >= 170L) {
                    graphSelectStickAt = now;
                    curveView.moveSelection(lx > 0f ? 1 : -1);
                    return true;
                }
                float ry = StickScroll.rightY(event);
                if (StickScroll.active(ry) && now - graphDutyStickAt >= 55L) {
                    graphDutyStickAt = now;
                    float power = Math.min(1f, (Math.abs(ry) - 0.18f) / 0.82f);
                    int steps = 1 + (power > 0.60f ? 1 : 0) + (power > 0.88f ? 1 : 0);
                    curveView.adjustSelectedDuty(ry < 0f ? steps : -steps);
                    return true;
                }
            }
            if (focus instanceof SeekBar) {
                float rx = SliderStick.rightX(event);
                if (SliderStick.active(rx)) {
                    SliderStick.adjust((SeekBar) focus, rx, sliderStickAt, focus);
                    return true;
                }
            }
        }
        return super.dispatchGenericMotionEvent(event);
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

    // ------------------------------------------------------------------
    // UI
    // ------------------------------------------------------------------

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        rootView = root;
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
        column.addView(buildHeader(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View divider = new View(this);
        divider.setBackgroundColor(0x22FFFFFF);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        dlp.topMargin = dp(7);
        column.addView(divider, dlp);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.TOP);
        LinearLayout.LayoutParams contentLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);

        // The graph gets the full width and its own card.
        LinearLayout curveCard = card(content, "", "");
        LinearLayout.LayoutParams curveLp = (LinearLayout.LayoutParams) curveCard.getLayoutParams();
        curveLp.height = 0;
        curveLp.weight = 1f;
        curveLp.topMargin = 0;
        curveCard.setLayoutParams(curveLp);
        curveCard.setPadding(0, 0, 0, 0);
        curveView = new FanCurveView(this);
        curveView.setCurve(displayedCurve());
        curveView.setListener(new FanCurveView.Listener() {
            @Override
            public void onCurveChanged(String value) {
                if (prefs.autoPerfEnabled()) return;
                if (mode == MODE_HOLD) {
                    // HOLD keeps the guard curve editable; the dragged point
                    // becomes the hold point. Never read the last point: that
                    // is the 100 °C / 100 % guard stop and would max the fan.
                    prefs.setFanHoldCurve(value);
                    List<int[]> pts = FanCurve.points(value);
                    int t = curveView != null ? curveView.selectedTemp() : -1;
                    int d = curveView != null ? curveView.selectedDuty() : -1;
                    if ((t < 0 || d < 0) && !pts.isEmpty()) {
                        int[] closest = pts.get(0);
                        for (int[] p : pts) {
                            if (Math.abs(p[0] - holdTarget) < Math.abs(closest[0] - holdTarget)) {
                                closest = p;
                            }
                        }
                        t = closest[0];
                        d = closest[1];
                    }
                    if (t >= 0 && d >= 0) {
                        t = Math.max(30, Math.min(95, t));
                        d = Math.max(0, Math.min(100, d));
                        holdTarget = t;
                        holdDuty = d;
                        prefs.setFanHoldTargetC(t);
                        prefs.setFanHoldDuty(d);
                        if (holdBar != null) holdBar.setProgress(t - 30);
                        if (holdDutyBar != null) holdDutyBar.setProgress(d);
                        if (holdValue != null) holdValue.setText(t + "°C");
                        if (holdDutyValue != null) holdDutyValue.setText(d + "%");
                        if (curveView != null) curveView.setTarget(t, d);
                    }
                    curveController.reset();
                    updateLiveHint();
                    return;
                }
                if (FanCurve.isPresetMode(mode)) {
                    // Editing a preset updates that preset's own default; it
                    // does not fork into the editable CUSTOM profile.
                    prefs.setFanPresetCurve(mode, value);
                    curveController.reset();
                    updateLiveHint();
                    return;
                }
                if (mode == MODE_CUSTOM) {
                    prefs.setFanCurve(value);
                    curve = value;
                    curveController.reset();
                    updateLiveHint();
                    if (prefs.fanControlEnabled()) FanControl.update(FanActivity.this);
                    return;
                }
                if (mode == PerfTuner.FAN_SMART) {
                    // Editing STOCK turns it into a Pavo-managed curve while the
                    // saved value lasts; long-press STOCK returns to firmware.
                    prefs.setFanStockCurve(value);
                    curveController.reset();
                    updateLiveHint();
                    if (prefs.fanControlEnabled()) FanControl.update(FanActivity.this);
                    return;
                }
                updateLiveHint();
            }
        });
        curveView.setHoldListener(new FanCurveView.HoldListener() {
            @Override public void onHoldMoved(int temp, int duty) {
                if (prefs.autoPerfEnabled()) return;
                holdTarget = temp;
                holdDuty = duty;
                prefs.setFanHoldTargetC(temp);
                prefs.setFanHoldDuty(duty);
                if (holdBar != null) holdBar.setProgress(temp - 30);
                if (holdDutyBar != null) holdDutyBar.setProgress(duty);
                if (holdValue != null) holdValue.setText(temp + "°C");
                if (holdDutyValue != null) holdDutyValue.setText(duty + "%");
                curveView.setTarget(temp, duty);
                updateLiveHint();
            }

            @Override public void onHoldReleased() {
                if (prefs.autoPerfEnabled()) return;
                prefs.resetFanHoldCurve();
                refreshCurveDisplay();
                if (mode == MODE_HOLD) FanControl.update(FanActivity.this);
                updateLiveHint();
            }
        });
        curveCard.addView(curveView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.TOP);
        LinearLayout.LayoutParams bottomLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bottomLp.topMargin = dp(5);
        content.addView(bottom, bottomLp);

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1.12f);
        leftLp.rightMargin = dp(5);
        bottom.addView(left, leftLp);

        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.08f);
        rightLp.leftMargin = dp(5);
        bottom.addView(right, rightLp);

        LinearLayout controlsCard = card(left, "", "");
        LinearLayout.LayoutParams controlsLp =
                (LinearLayout.LayoutParams) controlsCard.getLayoutParams();
        controlsLp.topMargin = dp(0);
        controlsLp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        controlsLp.weight = 0f;
        controlsCard.setLayoutParams(controlsLp);
        controlsCard.setPadding(dp(14), dp(9), dp(14), dp(9));

        LinearLayout sourceRow = segmentTrack();
        controlsCard.addView(sourceRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        srcCpu = sourceChip(sourceRow, "CPU", 0);
        srcGpu = sourceChip(sourceRow, "GPU", 1);
        srcMax = sourceChip(sourceRow, "BOTH", 2);

        LinearLayout responseRow = segmentTrack();
        LinearLayout.LayoutParams responseLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        responseLp.topMargin = dp(6);
        controlsCard.addView(responseRow, responseLp);
        addResponseChip(responseRow, "FAST", FanCurveController.RESPONSE_FAST);
        addResponseChip(responseRow, "BALANCED", FanCurveController.RESPONSE_BALANCED);
        addResponseChip(responseRow, "SMOOTH", FanCurveController.RESPONSE_SMOOTH);
        addResponseChip(responseRow, "VERY SMOOTH", FanCurveController.RESPONSE_VERY_SMOOTH);
        styleSourceChips();
        styleResponseChips();

        curveHint = text("", 9f, MUTED, false);
        curveHint.setPadding(0, dp(5), 0, 0);
        controlsCard.addView(curveHint);

        // HOLD controls: target and speed side by side.
        int holdColor = 0xFF4DD0E1;
        holdRow = new LinearLayout(this);
        holdRow.setOrientation(LinearLayout.VERTICAL);
        holdRow.setPadding(0, dp(2), 0, 0);

        LinearLayout targetCol = new LinearLayout(this);
        targetCol.setOrientation(LinearLayout.VERTICAL);
        holdRow.addView(targetCol, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout targetTop = new LinearLayout(this);
        targetTop.setOrientation(LinearLayout.HORIZONTAL);
        targetTop.setGravity(Gravity.CENTER_VERTICAL);
        TextView holdLabel = text(Loc.s(this, "HOLD"), 9f, MUTED, true);
        targetTop.addView(holdLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        holdValue = text(holdTarget + "°C", 10f, holdColor, true);
        targetTop.addView(holdValue);
        targetCol.addView(targetTop, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        holdBar = new SeekBar(this);
        holdBar.setMax(65);
        holdBar.setProgress(Math.max(0, Math.min(65, holdTarget - 30)));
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
        holdBar.setMinimumHeight(dp(24));
        holdBar.setPadding(dp(10), 0, dp(10), 0);
        targetCol.addView(holdBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout dutyCol = new LinearLayout(this);
        dutyCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams dutyColLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dutyColLp.topMargin = dp(2);
        holdRow.addView(dutyCol, dutyColLp);

        LinearLayout dutyTop = new LinearLayout(this);
        dutyTop.setOrientation(LinearLayout.HORIZONTAL);
        dutyTop.setGravity(Gravity.CENTER_VERTICAL);
        TextView dutyLabel = text(Loc.s(this, "SPEED"), 9f, MUTED, true);
        dutyTop.addView(dutyLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        holdDutyValue = text(holdDuty + "%", 10f, holdColor, true);
        dutyTop.addView(holdDutyValue);
        dutyCol.addView(dutyTop, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        holdDutyBar = new SeekBar(this);
        holdDutyBar.setMax(100);
        holdDutyBar.setProgress(Math.max(0, Math.min(100, holdDuty)));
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
        holdDutyBar.setMinimumHeight(dp(24));
        holdDutyBar.setPadding(dp(10), 0, dp(10), 0);
        dutyCol.addView(holdDutyBar, new LinearLayout.LayoutParams(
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
                if (holdValue != null) holdValue.setText(t + "°C");
                if (!fromUser || suppress || prefs.autoPerfEnabled()) {
                    holdTarget = t;
                    return;
                }
                changeHoldTarget(t);
                Haptics.tick(seekBar);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                holdDragTargetCurve = prefs.fanHoldCurve();
                holdDragTarget = holdTarget;
                Haptics.key(seekBar);
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                holdDragTargetCurve = null;
                Haptics.click(seekBar);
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
                if (holdDutyValue != null) holdDutyValue.setText(d + "%");
                if (!fromUser || suppress || prefs.autoPerfEnabled()) {
                    holdDuty = d;
                    return;
                }
                changeHoldDuty(d);
                Haptics.tick(seekBar);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                holdDragBaseCurve = prefs.fanHoldCurve();
                holdDragBaseDuty = holdDuty;
                Haptics.key(seekBar);
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                holdDragBaseCurve = null;
                Haptics.click(seekBar);
            }
        });
        holdRow.setVisibility(View.GONE);
        controlsCard.addView(holdRow);

        LinearLayout statsCard = card(right, "STATUS", "");
        LinearLayout.LayoutParams statsCardLp =
                (LinearLayout.LayoutParams) statsCard.getLayoutParams();
        statsCardLp.topMargin = dp(0);
        statsCard.setPadding(dp(14), dp(4), dp(14), dp(4));
        LinearLayout stats = new LinearLayout(this);
        stats.setOrientation(LinearLayout.HORIZONTAL);
        stats.setGravity(Gravity.END);
        rpmValue = stat(stats, "RPM", "—", 1f);
        dutyValue = stat(stats, "SPEED", "—", 1f);
        tempValue = stat(stats, "CPU", "—", 1.0f);
        gpuValue = stat(stats, "GPU", "—", 1.0f);
        statsCard.addView(stats, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout presets = card(right, "SYSTEM PRESET", "");
        if (presets.getChildCount() > 0 && presets.getChildAt(0) instanceof TextView) {
            presetTitle = (TextView) presets.getChildAt(0);
        }
        LinearLayout.LayoutParams presetsLp = (LinearLayout.LayoutParams) presets.getLayoutParams();
        presetsLp.topMargin = dp(4);
        presets.setPadding(dp(14), dp(10), dp(14), dp(10));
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
        row2Lp.topMargin = dp(6);
        presets.addView(row2, row2Lp);
        LinearLayout.LayoutParams row3Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        row3Lp.topMargin = dp(6);
        presets.addView(row3, row3Lp);
        for (int i = 0; i < MODE_VALUES.length; i++) {
            LinearLayout row = i < 3 ? row1 : i < 6 ? row2 : row3;
            addModeChip(row, Loc.s(this, MODE_LABELS[i]), MODE_VALUES[i], i == 2);
        }
        addAutoPresetChip(row3);
        autoFanRow = new LinearLayout(this);
        autoFanRow.setOrientation(LinearLayout.HORIZONTAL);
        autoFanRow.setVisibility(View.GONE);
        presets.addView(autoFanRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        for (String bias : AutoPerfTuner.FAN_BIAS_IDS) {
            addAutoBiasChip(autoFanRow, bias);
        }
        autoExitChip = createAutoChip();
        LinearLayout.LayoutParams exitLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        autoFanRow.addView(autoExitChip, exitLp);
        styleAutoPresetChip(autoExitChip);

        View leftFill = new View(this);
        left.addView(leftFill, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        LinearLayout manual = card(left, "", "");
        LinearLayout.LayoutParams manualLp = (LinearLayout.LayoutParams) manual.getLayoutParams();
        manualLp.topMargin = dp(4);
        manual.setPadding(dp(12), dp(6), dp(12), dp(6));
        LinearLayout manualRow = new LinearLayout(this);
        manualRow.setOrientation(LinearLayout.HORIZONTAL);
        manualRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView ml = text("MANUAL SPEED", 9.5f, accent, true);
        ml.setLetterSpacing(0.08f);
        manualRow.addView(ml, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        manualBar = new SeekBar(this);
        manualBar.setMax(90);
        manualBar.setProgress(Math.max(0, Math.min(90, manualPct - 10)));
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
        manualBar.setMinimumHeight(dp(32));
        manualBar.setPadding(dp(8), dp(2), dp(8), dp(2));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        barLp.leftMargin = dp(8);
        barLp.rightMargin = dp(8);
        manualRow.addView(manualBar, barLp);
        manualValue = text(manualPct + "%", 11f, accent, true);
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
                if (fromUser && prefs.autoPerfEnabled()) return;
                manualPct = progress + 10;
                manualValue.setText(manualPct + "%");
                updateManualAppearance();
                if (fromUser && !suppress) {
                    if (mode != PerfTuner.FAN_MANUAL) selectMode(PerfTuner.FAN_MANUAL);
                    saveCurrentProfile();
                    if (mode == PerfTuner.FAN_MANUAL) {
                        refreshCurveDisplay();
                        updateLiveHint();
                    }
                    main.removeCallbacks(manualApply);
                    main.postDelayed(manualApply, 90L);
                    Haptics.tick(seekBar);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                Haptics.key(seekBar);
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                Haptics.click(seekBar);
            }
        });
        updateManualAppearance();

        column.addView(content, contentLp);
        setContentView(root);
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

    private void selectContext(String pkg) {
        if (profileStore == null) return;
        selectedAppPkg = pkg == null ? "" : pkg;
        FanProfile profile = selectedAppPkg.isEmpty()
                ? FanProfile.fromPrefs(prefs) : profileStore.app(selectedAppPkg);
        if (profile == null) profile = FanProfile.fromPrefs(prefs).copy();
        mode = normalizeMode(profile.mode);
        manualPct = profile.manualPct;
        curve = profile.curve;
        curveController.reset();
        suppress = true;
        if (manualBar != null) {
            manualBar.setProgress(Math.max(0, Math.min(90, manualPct - 10)));
            manualValue.setText(manualPct + "%");
        }
        suppress = false;
        syncModeUi();
        updateManualAppearance();
        updateAppSelector();
        applyProfileFanMode();
        syncBackgroundServices();
        if (appSelector != null) {
            appSelector.post(new Runnable() {
                @Override
                public void run() {
                    appSelector.requestFocus();
                }
            });
        }
    }

    private void updateAppSelector() {
        if (appSelectorIcon == null || appSelectorLabel == null) return;
        String label = Loc.s(this, "ALL APPS");
        Bitmap bitmap = null;
        if (!selectedAppPkg.isEmpty()) {
            try {
                android.content.pm.PackageManager pm = getPackageManager();
                label = String.valueOf(pm.getApplicationLabel(
                        pm.getApplicationInfo(selectedAppPkg, 0)));
                bitmap = Apps.drawableToBitmap(
                        pm.getApplicationIcon(selectedAppPkg), dp(26));
            } catch (Throwable ignored) {
                label = selectedAppPkg;
            }
        }
        if (bitmap == null) {
            try {
                bitmap = Apps.drawableToBitmap(getDrawable(R.mipmap.ic_launcher), dp(26));
            } catch (Throwable ignored) {
            }
        }
        appSelectorIcon.setImageBitmap(bitmap);
        appSelectorLabel.setText(label);
        if (resetAppChip != null) {
            resetAppChip.setVisibility(selectedAppPkg.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    private void resetSelectedApp() {
        if (selectedAppPkg.isEmpty() || profileStore == null || prefs.autoPerfEnabled()) return;
        profileStore.removeApp(selectedAppPkg);
        if (profileStore.hasOverrides()) PerAppFanService.refresh(this);
        else PerAppFanService.stop(this);
        LToast.makeText(this, "Using global fan profile", Toast.LENGTH_SHORT).show();
        selectContext("");
    }

    private void saveCurrentProfile() {
        if (suppress || profileStore == null) return;
        FanProfile profile = new FanProfile(mode, manualPct, curve);
        if (selectedAppPkg.isEmpty()) {
            profile.saveToPrefs(prefs);
        } else {
            profileStore.setApp(selectedAppPkg, profile);
        }
        syncBackgroundServices();
    }

    /** Presets, HOLD, CUSTOM, High and an edited STOCK use Pavo's controller. */
    private boolean managedFanMode() {
        return FanProfile.isLoopMode(prefs, mode);
    }

    private void applyProfileFanMode() {
        if (prefs.autoPerfEnabled()) return;
        stopLocalCurve();
        if (mode == PerfTuner.FAN_SMART && !prefs.hasFanStockCurve()) {
            // Untouched STOCK = system controls the fan (odin3-fand here).
            if (profileStore.hasOverrides()) {
                FanControl.stop(this);
                PerAppFanService.refresh(this);
            } else {
                FanControl.handBack(this);
            }
            return;
        }
        if (!prefs.fanControlEnabled()) return;
        if (managedFanMode()) {
            if (profileStore.hasOverrides()) {
                // The per-app watcher owns the fan while overrides exist; start
                // it here so a new HOLD/preset mode is applied immediately.
                PerAppFanService.refresh(this);
            } else {
                FanControl.start(this);
            }
            return;
        }
        if (!profileStore.hasOverrides()) FanControl.stop(this);
        final int target = mode;
        final int percent = manualPct;
        worker.execute(new Runnable() {
            @Override
            public void run() {
                if (target == PerfTuner.FAN_OFF) {
                    PerfTuner.setFanOff(FanActivity.this);
                } else if (target == PerfTuner.FAN_MANUAL) {
                    if (!VendorFan.setPercent(percent)) {
                        PerfTuner.setFanManual(percent);
                    }
                } else {
                    PerfTuner.setFanMode(FanActivity.this, target);
                }
            }
        });
    }

    /** Pavo fan control on/off. Off hands the fan back to the firmware. */
    private void toggleFanControl() {
        if (prefs.autoPerfEnabled()) return;
        boolean next = !prefs.fanControlEnabled();
        prefs.setFanControlEnabled(next);
        updateFanEnabledChip();
        main.removeCallbacks(manualApply);
        main.removeCallbacks(curveServiceUpdate);
        if (next) {
            applyProfileFanMode();
        } else {
            stopLocalCurve();
            FanControl.release(this);
        }
    }

    private void updateFanEnabledChip() {
        if (fanEnabledChip == null || prefs == null) return;
        boolean on = prefs.fanControlEnabled();
        fanEnabledChip.setText(on ? "FAN ON" : "FAN OFF");
        fanEnabledChip.setTextColor(on ? GREEN : AMBER);
        fanEnabledChip.setBackground(Ui.rounded(on ? 0x2216C784 : 0x22FFC857,
                dp(10), on ? 0x5569D98B : 0x55FFC857, dp(1)));
    }

    /** Auto owns the fan while on; manual controls are locked until it is off. */
    private void updateAutoUi() {
        if (prefs == null) return;
        autoMode = prefs.autoPerfEnabled();
        styleAutoPresetChip(autoChip);
        if (autoExitChip != null) styleAutoPresetChip(autoExitChip);
        styleAutoBiasChips();
        if (presetTitle != null) {
            presetTitle.setText(Loc.s(this, autoMode ? "AUTO FAN" : "SYSTEM PRESET"));
        }
        if (presetRow1 != null) presetRow1.setVisibility(autoMode ? View.GONE : View.VISIBLE);
        if (presetRow2 != null) presetRow2.setVisibility(autoMode ? View.GONE : View.VISIBLE);
        if (presetRow3 != null) presetRow3.setVisibility(autoMode ? View.GONE : View.VISIBLE);
        if (autoFanRow != null) autoFanRow.setVisibility(autoMode ? View.VISIBLE : View.GONE);
        boolean allow = !autoMode;
        for (TextView chip : chips) {
            chip.setEnabled(allow);
            chip.setFocusable(allow);
            chip.setAlpha(allow ? 1f : 0.38f);
        }
        for (TextView chip : autoBiasChips) {
            chip.setEnabled(autoMode);
            chip.setFocusable(autoMode);
            chip.setAlpha(1f);
        }
        if (autoExitChip != null) {
            autoExitChip.setEnabled(autoMode);
            autoExitChip.setFocusable(autoMode);
            autoExitChip.setAlpha(1f);
        }
        TextView[] src = {srcCpu, srcGpu, srcMax};
        for (TextView chip : src) {
            if (chip == null) continue;
            chip.setEnabled(allow);
            chip.setFocusable(allow);
            chip.setAlpha(allow ? 1f : 0.38f);
        }
        for (TextView chip : responseChips) {
            if (chip == null) continue;
            chip.setEnabled(allow);
            chip.setFocusable(allow);
            chip.setAlpha(allow ? 1f : 0.38f);
        }
        if (manualBar != null) {
            manualBar.setEnabled(allow);
            manualBar.setFocusable(allow);
            manualBar.setAlpha(!allow ? 0.38f : (mode == PerfTuner.FAN_MANUAL ? 1f : 0.62f));
        }
        if (holdBar != null) {
            holdBar.setEnabled(allow);
            holdBar.setFocusable(allow);
            holdBar.setAlpha(allow ? 1f : 0.38f);
        }
        if (holdDutyBar != null) {
            holdDutyBar.setEnabled(allow);
            holdDutyBar.setFocusable(allow);
            holdDutyBar.setAlpha(allow ? 1f : 0.38f);
        }
        if (fanEnabledChip != null) {
            fanEnabledChip.setEnabled(allow);
            fanEnabledChip.setFocusable(allow);
            fanEnabledChip.setAlpha(allow ? 1f : 0.38f);
        }
        if (appSelector != null) {
            appSelector.setEnabled(allow);
            appSelector.setFocusable(allow);
            appSelector.setAlpha(allow ? 1f : 0.38f);
        }
        if (resetAppChip != null) {
            resetAppChip.setEnabled(allow);
            resetAppChip.setFocusable(allow);
        }
        if (curveView != null) {
            curveView.setEnabled(allow);
            curveView.setFocusable(allow);
            curveView.setAlpha(allow ? 1f : 0.38f);
            curveView.setEditable(curveEditable());
            curveView.setHoldDraggable(allow && mode == MODE_HOLD);
        }
        updateLiveHint();
    }

    private void syncBackgroundServices() {
        if (profileStore == null || prefs.autoPerfEnabled()) return;
        if (profileStore.hasOverrides()) {
            FanControl.stop(this);
            PerAppFanService.start(this);
            stopLocalCurve();
        } else {
            if (PerAppFanService.isRunning()) PerAppFanService.stop(this);
            stopLocalCurve();
            if (managedFanMode()) FanControl.start(this);
            else if (mode == PerfTuner.FAN_SMART) FanControl.handBack(this);
            else FanControl.stop(this);
        }
    }

    private void startLocalCurve() {
        if (!resumed || mode != MODE_CURVE || profileStore == null
                || !profileStore.hasOverrides() || localCurve) return;
        localCurve = true;
        curveController.reset();
        main.removeCallbacks(localCurveTick);
        main.post(localCurveTick);
    }

    private void stopLocalCurve() {
        localCurve = false;
        main.removeCallbacks(localCurveTick);
    }

    private View buildHeader() {
        FrameLayout header = new FrameLayout(this);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView title = text("FAN CONTROL", 19f, TEXT, false);
        title.setTypeface(Fonts.display());
        title.setLetterSpacing(0.04f);
        title.setGravity(Gravity.CENTER);
        titles.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView sub = text(String.format(Loc.s(this, "%s  ·  ACTIVE COOLING"),
                DeviceProfile.get(this).name.toUpperCase()), 10f, MUTED, false);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, dp(3), 0, 0);
        titles.addView(sub, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        header.addView(titles, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout leftControls = new LinearLayout(this);
        leftControls.setOrientation(LinearLayout.HORIZONTAL);
        leftControls.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout.LayoutParams leftLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START | Gravity.CENTER_VERTICAL);
        header.addView(leftControls, leftLp);

        appSelector = new LinearLayout(this);
        appSelector.setOrientation(LinearLayout.HORIZONTAL);
        appSelector.setGravity(Gravity.CENTER_VERTICAL);
        appSelector.setPadding(dp(6), dp(4), dp(8), dp(4));
        appSelector.setBackground(Ui.rounded(0x1EFFFFFF, dp(11), 0x33FFFFFF, dp(1)));
        appSelector.setClickable(true);
        appSelector.setFocusable(true);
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
            public boolean onTouch(View v, android.view.MotionEvent event) {
                switch (event.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        v.setPressed(true);
                        v.requestFocus();
                        return true;
                    case android.view.MotionEvent.ACTION_UP:
                        v.setPressed(false);
                        appSelector.performClick();
                        return true;
                    case android.view.MotionEvent.ACTION_CANCEL:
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
        appSelectorLabel = text("ALL APPS", 8.5f, TEXT, true);
        if (appSelectorLabel instanceof LTextView) ((LTextView) appSelectorLabel).setLocalize(false);
        appSelectorLabel.setSingleLine(true);
        appSelectorLabel.setEllipsize(TextUtils.TruncateAt.END);
        appSelectorLabel.setMaxWidth(dp(82));
        appSelectorLabel.setPadding(dp(5), 0, 0, 0);
        appSelector.addView(appSelectorLabel);
        LinearLayout.LayoutParams appLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        appLp.rightMargin = dp(6);
        leftControls.addView(appSelector, appLp);

        resetAppChip = text("USE GLOBAL", 8f, StatusColors.WARN, true);
        resetAppChip.setLetterSpacing(0.04f);
        resetAppChip.setGravity(Gravity.CENTER);
        resetAppChip.setPadding(dp(7), dp(5), dp(7), dp(5));
        resetAppChip.setBackground(Ui.rounded(0x22FFC857, dp(10),
                0x55FFC857, dp(1)));
        resetAppChip.setVisibility(View.GONE);
        resetAppChip.setFocusable(true);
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
            public boolean onTouch(View v, android.view.MotionEvent event) {
                switch (event.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        v.setPressed(true);
                        v.requestFocus();
                        return true;
                    case android.view.MotionEvent.ACTION_UP:
                        v.setPressed(false);
                        resetAppChip.performClick();
                        return true;
                    case android.view.MotionEvent.ACTION_CANCEL:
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
        leftControls.addView(resetAppChip, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        fanEnabledChip = text("FAN ON", 8f, GREEN, true);
        fanEnabledChip.setLetterSpacing(0.04f);
        fanEnabledChip.setGravity(Gravity.CENTER);
        fanEnabledChip.setPadding(dp(7), dp(5), dp(7), dp(5));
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
                else updateFanEnabledChip();
            }
        });
        LinearLayout.LayoutParams fanEnabledLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fanEnabledLp.leftMargin = dp(6);
        leftControls.addView(fanEnabledChip, fanEnabledLp);
        updateFanEnabledChip();

        LinearLayout rightControls = new LinearLayout(this);
        rightControls.setOrientation(LinearLayout.HORIZONTAL);
        rightControls.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout.LayoutParams rightLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL);
        header.addView(rightControls, rightLp);

        status = text("...", 10f, AMBER, true);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(12), dp(6), dp(12), dp(6));
        status.setBackground(Ui.rounded(0x22FFC857, dp(12), 0x66FFC857, dp(1)));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.rightMargin = dp(10);
        rightControls.addView(status, slp);
        TextView close = text("×", 24f, 0xCCFFFFFF, false);
        close.setGravity(Gravity.CENTER);
        close.setIncludeFontPadding(false);
        close.setFocusable(false);
        close.setPadding(dp(10), 0, dp(2), 0);
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finishAnimated();
            }
        });
        rightControls.addView(close);
        return header;
    }

    private LinearLayout card(LinearLayout parent, String title, String hint) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(9), dp(14), dp(9));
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
        lp.topMargin = dp(9);
        parent.addView(box, lp);
        return box;
    }

    private void addResponseChip(LinearLayout row, String label, final int value) {
        TextView chip = text(label, 8f, TEXT, true);
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setMinHeight(dp(26));
        chip.setPadding(dp(3), dp(2), dp(3), dp(2));
        chip.setFocusable(true);
        chip.setClickable(true);
        chip.setDefaultFocusHighlightEnabled(false);
        chip.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, android.view.MotionEvent event) {
                switch (event.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        v.setPressed(true);
                        v.requestFocus();
                        return true;
                    case android.view.MotionEvent.ACTION_UP:
                        v.setPressed(false);
                        v.performClick();
                        return true;
                    case android.view.MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        return true;
                    default:
                        return false;
                }
            }
        });
        chip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Haptics.click(v);
                if (prefs.autoPerfEnabled()) return;
                prefs.setFanResponse(value);
                styleResponseChips();
                FanControl.update(FanActivity.this);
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

    private void styleResponseChips() {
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
        }
    }

    private LinearLayout segmentTrack() {
        LinearLayout track = new LinearLayout(this);
        track.setOrientation(LinearLayout.HORIZONTAL);
        track.setPadding(dp(2), dp(2), dp(2), dp(2));
        track.setBackground(Ui.rounded(0x14FFFFFF, dp(10), 0x22FFFFFF, dp(1)));
        return track;
    }

    private TextView sourceChip(LinearLayout row, String label, int value) {
        TextView chip = text(label, 8f, TEXT, true);
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setMinHeight(dp(26));
        chip.setPadding(dp(3), dp(2), dp(3), dp(2));
        chip.setFocusable(true);
        chip.setClickable(true);
        chip.setDefaultFocusHighlightEnabled(false);
        chip.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, android.view.MotionEvent event) {
                switch (event.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        v.setPressed(true);
                        v.requestFocus();
                        return true;
                    case android.view.MotionEvent.ACTION_UP:
                        v.setPressed(false);
                        v.performClick();
                        return true;
                    case android.view.MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        return true;
                    default:
                        return false;
                }
            }
        });
        chip.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Haptics.click(v);
                if (prefs.autoPerfEnabled()) return;
                new Prefs(FanActivity.this).setFanTempSource(value);
                fanSource = value;
                styleSourceChips();
                curveController.reset();
                FanControl.update(FanActivity.this);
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
        TextView[] chips = {srcCpu, srcGpu, srcMax};
        for (int i = 0; i < chips.length; i++) {
            TextView chip = chips[i];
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
        }
    }

    private TextView createAutoChip() {
        final TextView chip = text(Loc.s(this, "AUTO") + " " + Loc.s(this, "OFF"),
                10.5f, TEXT, true);
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setMinHeight(dp(36));
        chip.setPadding(dp(4), dp(7), dp(4), dp(7));
        chip.setFocusable(true);
        chip.setClickable(true);
        chip.setDefaultFocusHighlightEnabled(false);
        final long[] downAt = {0L};
        chip.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, android.view.MotionEvent event) {
                switch (event.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        downAt[0] = SystemClock.uptimeMillis();
                        v.setPressed(true);
                        v.requestFocus();
                        return true;
                    case android.view.MotionEvent.ACTION_UP:
                        boolean held = SystemClock.uptimeMillis() - downAt[0]
                                >= android.view.ViewConfiguration.getLongPressTimeout();
                        v.setPressed(false);
                        if (held) v.performLongClick();
                        else v.performClick();
                        return true;
                    case android.view.MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        return true;
                    default:
                        return true;
                }
            }
        });
        chip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                boolean next = !prefs.autoPerfEnabled();
                AutoPerfMode.setEnabled(FanActivity.this, next);
                updateAutoUi();
                refreshCurveDisplay();
                updateLiveHint();
                main.removeCallbacks(poll);
                if (polling) main.post(poll);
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
        chip.setMinHeight(dp(40));
        chip.setPadding(dp(4), dp(7), dp(4), dp(7));
        chip.setFocusable(true);
        chip.setClickable(true);
        chip.setDefaultFocusHighlightEnabled(false);
        final long[] downAt = {0L};
        chip.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, android.view.MotionEvent event) {
                switch (event.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        downAt[0] = SystemClock.uptimeMillis();
                        v.setPressed(true);
                        v.requestFocus();
                        return true;
                    case android.view.MotionEvent.ACTION_UP:
                        v.setPressed(false);
                        v.performClick();
                        return true;
                    case android.view.MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        return true;
                    default:
                        return true;
                }
            }
        });
        chip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                if (!prefs.autoPerfEnabled()) return;
                AutoPerfMode.setFanBias(FanActivity.this, bias);
                styleAutoBiasChips();
                refreshCurveDisplay();
                updateLiveHint();
                main.removeCallbacks(poll);
                if (polling) main.post(poll);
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
        if (chip == null) return;
        boolean selected = prefs != null && prefs.autoPerfEnabled();
        int color = accent;
        chip.setText(Loc.s(this, "AUTO") + " "
                + Loc.s(this, selected ? "ON" : "OFF"));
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
    }

    private void addModeChip(LinearLayout row, String label, int value, boolean selected) {
        final TextView chip = text(label, 10.5f, TEXT, true);
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setMinHeight(dp(36));
        chip.setPadding(dp(4), dp(7), dp(4), dp(7));
        chip.setFocusable(true);
        chip.setFocusable(true);
        chip.setClickable(true);
        chip.setDefaultFocusHighlightEnabled(false);
        final long[] downAt = {0L};
        chip.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, android.view.MotionEvent event) {
                switch (event.getActionMasked()) {
                    case android.view.MotionEvent.ACTION_DOWN:
                        downAt[0] = SystemClock.uptimeMillis();
                        v.setPressed(true);
                        v.requestFocus();
                        return true;
                    case android.view.MotionEvent.ACTION_UP:
                        boolean held = SystemClock.uptimeMillis() - downAt[0]
                                >= android.view.ViewConfiguration.getLongPressTimeout();
                        v.setPressed(false);
                        if (held) chip.performLongClick();
                        else chip.performClick();
                        return true;
                    case android.view.MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        return true;
                    default:
                        return true;
                }
            }
        });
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
                    if (prefs.autoPerfEnabled()) return true;
                    if (value == PerfTuner.FAN_SMART) {
                        prefs.resetFanStockCurve();
                        if (mode == PerfTuner.FAN_SMART) {
                            curveController.reset();
                            refreshCurveDisplay();
                            updateLiveHint();
                            applyProfileFanMode();
                        }
                    } else if (value == MODE_CUSTOM) {
                        prefs.setFanCurve(FanCurve.DEFAULT);
                        curve = FanCurve.DEFAULT;
                        if (mode == MODE_CUSTOM) {
                            curveController.reset();
                            refreshCurveDisplay();
                            updateLiveHint();
                            FanControl.update(FanActivity.this);
                        }
                    } else if (value == MODE_HOLD) {
                        prefs.setFanHoldTargetC(65);
                        prefs.setFanHoldDuty(100);
                        prefs.resetFanHoldCurve();
                        holdTarget = 65;
                        holdDuty = 100;
                        if (holdBar != null) holdBar.setProgress(35);
                        if (holdValue != null) holdValue.setText("65°C");
                        if (holdDutyBar != null) holdDutyBar.setProgress(100);
                        if (holdDutyValue != null) holdDutyValue.setText("100%");
                        if (mode == MODE_HOLD) {
                            refreshCurveDisplay();
                            updateLiveHint();
                            FanControl.update(FanActivity.this);
                        }
                    } else {
                        prefs.resetFanPresetCurve(value);
                        if (mode == value) {
                            curveController.reset();
                            refreshCurveDisplay();
                            updateLiveHint();
                            FanControl.update(FanActivity.this);
                        }
                    }
                    LToast.makeText(FanActivity.this,
                            Loc.s(FanActivity.this, modeLabel(value)) + " "
                                    + Loc.s(FanActivity.this, "RESET"),
                            Toast.LENGTH_SHORT).show();
                    return true;
                }
            });
        }
        chip.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                if (hasFocus) Haptics.tick(v);
                styleChip(chip, mode == value, value);
            }
        });
        chips.add(chip);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        lp.rightMargin = dp(5);
        row.addView(chip, lp);
    }

    private void styleChip(TextView chip, boolean selected, int value) {
        int color = presetColor(value);
        if (selected) {
            chip.setTextColor(0xFF071018);
            chip.setBackground(chip.isFocused()
                    ? Ui.rounded(color, dp(14), 0xCCFFFFFF, dp(2))
                    : Ui.rounded(color, dp(14)));
        } else if (chip.isFocused()) {
            chip.setTextColor(0xFFFFFFFF);
            chip.setBackground(Ui.rounded(HeatColor.withAlpha(color, 0x30), dp(14), color, dp(1)));
        } else {
            chip.setTextColor(HeatColor.mixColor(color, 0xFFFFFFFF, 0.38f));
            chip.setBackground(Ui.rounded(HeatColor.withAlpha(color, 0x1C), dp(14),
                    HeatColor.withAlpha(color, 0x77), dp(1)));
        }
    }

    private void styleChips() {
        for (int i = 0; i < chips.size() && i < MODE_VALUES.length; i++) {
            styleChip(chips.get(i), mode == MODE_VALUES[i], MODE_VALUES[i]);
        }
    }

    private TextView stat(LinearLayout row, String label, String value, float weight) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.END);
        TextView l = text(label, 7.5f, MUTED, true);
        l.setGravity(Gravity.END);
        TextView v = text(value, 10.5f, TEXT, true);
        v.setSingleLine(true);
        v.setGravity(Gravity.END);
        v.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        box.addView(l, textLp);
        box.addView(v, textLp);
        row.addView(box, new LinearLayout.LayoutParams(
                dp(68), ViewGroup.LayoutParams.WRAP_CONTENT));
        return v;
    }

    private void syncModeUi() {
        suppress = true;
        styleChips();
        styleSourceChips();
        if (curveView != null) {
            curveView.setEditable(curveEditable());
            refreshCurveDisplay();
        }
        if (holdRow != null) {
            holdRow.setVisibility(mode == MODE_HOLD ? View.VISIBLE : View.GONE);
        }
        if (manualBar != null) {
            manualBar.setAlpha(mode == PerfTuner.FAN_MANUAL ? 1f : 0.62f);
        }
        suppress = false;
        updateLiveHint();
    }

    private int selectedIndex() {
        for (int i = 0; i < MODE_VALUES.length; i++) {
            if (MODE_VALUES[i] == mode) return i;
        }
        return -1;
    }

    private void selectMode(int value) {
        if (prefs.autoPerfEnabled()) return;
        mode = normalizeMode(value);
        styleChips();
        styleSourceChips();
        if (curveView != null) {
            curveView.setEditable(curveEditable());
            refreshCurveDisplay();
        }
        if (holdRow != null) {
            holdRow.setVisibility(mode == MODE_HOLD ? View.VISIBLE : View.GONE);
        }
        if (manualBar != null) manualBar.setAlpha(mode == PerfTuner.FAN_MANUAL ? 1f : 0.62f);
        previewFanTarget();
        saveCurrentProfile();
        applyProfileFanMode();
        if (mode == MODE_HOLD && selectedAppPkg.isEmpty()) {
            prefs.setTunerServicesEnabled(true);
            prefs.setPerfHoldEnabled(true);
            PerfTuneService.start(this);
        }
        updateLiveHint();
    }

    /** Graph shape for the currently active preset. */
    private String displayedCurve() {
        if (prefs != null && prefs.autoPerfEnabled()) {
            return AutoPerfTuner.fanCurveForBias(prefs.autoPerfFanBias());
        }
        switch (mode) {
            case PerfTuner.FAN_OFF:
                return FanCurve.flat(0);
            case PerfTuner.FAN_LOW:
                return FanCurve.flat(10);
            case PerfTuner.FAN_SMART:
                return FanCurve.stockCurve(prefs);
            case PerfTuner.FAN_HIGH:
                return FanCurve.flat(100);
            case PerfTuner.FAN_MANUAL:
                return FanCurve.flat(manualPct);
            case MODE_SMALL:
            case MODE_MEDIUM:
            case MODE_LARGE:
                return FanCurve.presetCurve(prefs, mode);
            case MODE_HOLD:
                return FanCurve.holdDisplayCurve(holdTarget, holdDuty);
            case MODE_CUSTOM:
                return FanCurve.customCurve(prefs);
            case MODE_CURVE:
            default:
                return curve;
        }
    }

    private boolean curveEditable() {
        return !prefs.autoPerfEnabled()
                && (mode == PerfTuner.FAN_SMART || mode == MODE_CUSTOM
                || mode == MODE_HOLD || FanCurve.isPresetMode(mode));
    }

    private void refreshCurveDisplay() {
        if (curveView != null) {
            boolean auto = prefs.autoPerfEnabled();
            curveView.setCurve(displayedCurve(), mode != MODE_HOLD);
            curveView.setEditable(curveEditable());
            curveView.setHoldDraggable(!auto && mode == MODE_HOLD);
            curveView.setTarget(mode == MODE_HOLD ? holdTarget : 0f,
                    mode == MODE_HOLD ? holdDuty : -1);
        }
    }

    private String modeLabel(int value) {
        for (int i = 0; i < MODE_VALUES.length; i++) {
            if (MODE_VALUES[i] == value) return MODE_LABELS[i];
        }
        return "SYSTEM";
    }

    private int presetDuty(int value) {
        float temp = currentTemp > 0 ? currentTemp : 40f;
        switch (value) {
            case PerfTuner.FAN_OFF:
                return 0;
            case PerfTuner.FAN_LOW:
                return 10;
            case PerfTuner.FAN_SMART:
                return FanCurve.dutyAt(FanCurve.stockCurve(prefs), temp);
            case PerfTuner.FAN_HIGH:
                return 100;
            case PerfTuner.FAN_MANUAL:
                return manualPct;
            case MODE_SMALL:
            case MODE_MEDIUM:
            case MODE_LARGE:
                return FanCurve.dutyAt(FanCurve.presetCurve(prefs, mode), temp);
            case MODE_HOLD:
                return FanCurve.dutyAt(FanCurve.holdFlatCurve(holdTarget, holdDuty), temp);
            case MODE_CUSTOM:
                return FanCurve.dutyAt(FanCurve.customCurve(prefs), temp);
            case MODE_CURVE:
            default:
                return FanCurve.dutyAt(curve, temp);
        }
    }

    /** Moves the hold point without discarding the edited approach curve. */
    private void changeHoldTarget(int newTarget) {
        if (prefs.autoPerfEnabled()) return;
        int t = Math.max(30, Math.min(95, newTarget));
        String custom = holdDragTargetCurve != null
                ? holdDragTargetCurve : prefs.fanHoldCurve();
        int baseTarget = holdDragTargetCurve != null ? holdDragTarget : holdTarget;
        if (custom != null && !custom.isEmpty()) {
            prefs.setFanHoldCurve(FanCurve.stretchCurve(custom, t));
        } else {
            prefs.resetFanHoldCurve();
        }
        holdTarget = t;
        prefs.setFanHoldTargetC(t);
        if (holdValue != null) holdValue.setText(t + "°C");
        if (holdBar != null) holdBar.setProgress(t - 30);
        refreshCurveDisplay();
        updateLiveHint();
        if (mode == MODE_HOLD) FanControl.update(this);
    }

    /** Changes only the hold point's duty; the approach curve is untouched. */
    private void changeHoldDuty(int newDuty) {
        if (prefs.autoPerfEnabled()) return;
        int d = Math.max(0, Math.min(100, newDuty));
        String custom = holdDragBaseCurve != null
                ? holdDragBaseCurve : prefs.fanHoldCurve();
        int baseDuty = holdDragBaseCurve != null ? holdDragBaseDuty : holdDuty;
        if (custom != null && !custom.isEmpty()) {
            List<int[]> pts = FanCurve.points(custom);
            int base = pts.isEmpty() ? baseDuty : pts.get(pts.size() - 1)[1];
            if (base > 0) {
                prefs.setFanHoldCurve(FanCurve.scaleDuties(custom, d / (float) base));
            } else {
                prefs.setFanHoldCurve(FanCurve.setLastDuty(custom, d));
            }
        } else {
            prefs.resetFanHoldCurve();
        }
        holdDuty = d;
        prefs.setFanHoldDuty(d);
        if (holdDutyValue != null) holdDutyValue.setText(d + "%");
        if (holdDutyBar != null) holdDutyBar.setProgress(d);
        refreshCurveDisplay();
        updateLiveHint();
        if (mode == MODE_HOLD) FanControl.update(this);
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
        if (value == MODE_CUSTOM || value == MODE_CURVE) return 0xFFB98CFF;
        return HeatColor.ramp(HeatColor.severity(presetDuty(value), currentTemp));
    }

    private void updateManualAppearance() {
        int color = HeatColor.ramp(HeatColor.severity(manualPct, currentTemp));
        if (manualValue != null) manualValue.setTextColor(color);
        if (manualBar != null) manualBar.setProgressTintList(ColorStateList.valueOf(color));
        if (manualThumb != null) manualThumb.setColor(color);
    }

    private void previewFanTarget() {
        if (backView == null) return;
        if (mode == PerfTuner.FAN_OFF) {
            backView.setTelemetry(0, 0, currentTemp, currentTemp);
            return;
        }
        int duty = presetDuty(mode);
        if (duty <= 0) return;
        int estimate = PerfTuner.estimatedRpm(duty);
        backView.setTelemetry(estimate, duty, currentTemp, currentTemp);
    }

    private int normalizeMode(int value) {
        if (value == MODE_SMALL || value == MODE_MEDIUM
                || value == MODE_LARGE || value == MODE_HOLD || value == MODE_CUSTOM
                || value == PerfTuner.FAN_MANUAL
                || value == PerfTuner.FAN_OFF || value == PerfTuner.FAN_LOW
                || value == PerfTuner.FAN_SMART || value == PerfTuner.FAN_HIGH) {
            return value;
        }
        return PerfTuner.FAN_SMART;
    }

    private int chipIndexForFocus(View focus) {
        if (focus == null) return -1;
        for (int i = 0; i < chips.size() && i < MODE_VALUES.length; i++) {
            if (chips.get(i) == focus) return i;
        }
        return -1;
    }

    private void focusGraph() {
        if (curveView != null) {
            curveView.requestFocus();
            Haptics.tick(curveView);
        }
    }

    private void focusManual() {
        if (manualBar != null) {
            manualBar.requestFocus();
            Haptics.tick(manualBar);
        }
    }

    private View presetFocusView() {
        if (prefs != null && prefs.autoPerfEnabled()) {
            String bias = prefs.autoPerfFanBias();
            for (int i = 0; i < autoBiasChips.size()
                    && i < AutoPerfTuner.FAN_BIAS_IDS.length; i++) {
                if (AutoPerfTuner.FAN_BIAS_IDS[i].equals(bias)) {
                    return autoBiasChips.get(i);
                }
            }
            return autoExitChip;
        }
        int index = selectedIndex();
        return index >= 0 && index < chips.size() ? chips.get(index) : null;
    }

    private void focusPresetDelayed() {
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                View preset = presetFocusView();
                if (preset != null) preset.requestFocus();
            }
        }, 60L);
    }

    private void focusPreset() {
        View preset = presetFocusView();
        if (preset != null) {
            preset.requestFocus();
            Haptics.tick(preset);
        }
    }

    private void focusChipAt(int index) {
        if (index >= 0 && index < chips.size()) {
            chips.get(index).requestFocus();
            Haptics.tick(chips.get(index));
        }
    }

    private void jumpCard(int direction) {
        View preset = presetFocusView();
        View[] anchors = {curveView, manualBar, preset};
        View focus = getCurrentFocus();
        int current = -1;
        for (int i = 0; i < anchors.length; i++) {
            if (anchors[i] == focus) {
                current = i;
                break;
            }
        }
        if (current < 0) current = 0;
        current = (current + (direction > 0 ? 1 : -1) + anchors.length) % anchors.length;
        View target = anchors[current];
        if (target != null) {
            target.requestFocus();
            Haptics.tick(target);
        }
    }

    private void updateLiveHint() {
        if (curveHint == null) return;
        if (prefs != null && prefs.autoPerfEnabled()) {
            curveHint.setVisibility(View.VISIBLE);
            curveHint.setText(Loc.s(this, "AUTO") + " · "
                    + AutoPerfMode.fanBiasLabel(this, prefs.autoPerfFanBias()));
            curveHint.setTextColor(0xB3FFFFFF);
            return;
        }
        curveHint.setVisibility(mode == MODE_HOLD ? View.GONE : View.VISIBLE);
        String curveNav = "%s · right stick speed · D-pad/left stick point · L1/R1 cards";
        if (mode == MODE_CURVE) {
            curveHint.setText(String.format(Loc.s(this, curveNav), Loc.s(this, "CURVE")));
            curveHint.setTextColor(0xB3FFFFFF);
        } else if (mode == MODE_CUSTOM) {
            curveHint.setText(String.format(Loc.s(this, curveNav),
                    Loc.s(this, modeLabel(mode))));
            curveHint.setTextColor(0xB3FFFFFF);
        } else if (mode == PerfTuner.FAN_SMART && prefs.hasFanStockCurve()) {
            curveHint.setText(String.format(Loc.s(this, curveNav),
                    Loc.s(this, "STOCK") + " · " + Loc.s(this, "MODIFIED")));
            curveHint.setTextColor(0xB3FFFFFF);
        } else if (FanCurve.isPresetMode(mode)) {
            curveHint.setText(String.format(Loc.s(this, curveNav),
                    Loc.s(this, modeLabel(mode))));
            curveHint.setTextColor(0xB3FFFFFF);
        } else if (mode == MODE_HOLD) {
            curveHint.setText(String.format(Loc.s(this, curveNav),
                    Loc.s(this, "HOLD") + " " + holdTarget + "°C · "
                            + holdDuty + "%"));
            curveHint.setTextColor(0xB3FFFFFF);
        } else if (mode == PerfTuner.FAN_MANUAL) {
            curveHint.setText(String.format(Loc.s(this,
                    "MANUAL %d%% · right stick speed · D-pad/left stick point · L1/R1"),
                    manualPct));
            curveHint.setTextColor(MUTED);
        } else {
            curveHint.setText(String.format(Loc.s(this,
                    "SYSTEM %s · right stick speed · D-pad/left stick point · L1/R1"),
                    Loc.s(this, modeLabel(mode))));
            curveHint.setTextColor(MUTED);
        }
    }

    // ------------------------------------------------------------------
    // Live telemetry
    // ------------------------------------------------------------------

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (!polling) return;
            worker.execute(new Runnable() {
                @Override
                public void run() {
                    final boolean stockChanged =
                            FanCurve.refreshSystemStockCurve(FanActivity.this);
                    PerfTuner.Root.ensure();
                    final PerfTuner.State state = PerfTuner.readState(FanActivity.this);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (stockChanged && mode == PerfTuner.FAN_SMART
                                    && !prefs.hasFanStockCurve()) {
                                refreshCurveDisplay();
                            }
                            applyState(state);
                            if (polling) main.postDelayed(poll, 850L);
                        }
                    });
                }
            });
        }
    };

    private void startFanDemo() {
        if (demoActive) return;
        demoActive = true;
        demoStart = android.os.SystemClock.uptimeMillis();
        polling = false;
        main.removeCallbacks(poll);
        main.removeCallbacks(demoTick);
        styleDemoChip();
        main.post(demoTick);
    }

    private void stopFanDemo(boolean restartPolling) {
        if (!demoActive && demoChip != null) return;
        demoActive = false;
        main.removeCallbacks(demoTick);
        styleDemoChip();
        if (restartPolling && resumed) {
            polling = true;
            main.removeCallbacks(poll);
            main.post(poll);
        }
    }

    private void styleDemoChip() {
        if (demoChip == null) return;
        demoChip.setText(demoActive ? "STOP" : "DEMO");
        if (demoChip.isFocused()) {
            demoChip.setBackground(Ui.focusRing(this, dp(8)));
        } else if (demoActive) {
            demoChip.setTextColor(0xFF061015);
            demoChip.setBackground(Ui.rounded(accent, dp(8), 0x00000000, dp(1)));
        } else {
            demoChip.setTextColor(accent);
            demoChip.setBackground(Ui.rounded(ThemeColors.withAlpha(0x1A), dp(8),
                    ThemeColors.withAlpha(0x55), dp(1)));
        }
    }

    private void applyState(PerfTuner.State state) {
        if (demoActive) return;
        if (state == null || state.fan == null) return;
        PerfTuner.Fan fan = state.fan;
        boolean fanRunning = fan.state != 0 && mode != PerfTuner.FAN_OFF;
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
        // Follow the controller's damped temperature so the graph marker,
        // the curve and the live fan speed agree. The raw junction sensors
        // jump tens of degrees in a second; plotting them made the fan look
        // disconnected from the curve.
        float temp = FanEngine.controlTemp();
        if (temp <= 0f) temp = curveController.filteredTemp();
        if (temp <= 0f) {
            temp = FanCurve.sourceTemp(state.cpuTemp, state.gpuTemp,
                    prefs.fanTempSource());
        }
        if (temp > 0) currentTemp = temp;
        if (backView != null) {
            backView.setTelemetry(displayRpm, actualDuty, state.cpuTemp, state.gpuTemp);
        }
        if (displayRpm > 0) {
            rpmValue.setText((estimated ? "~" : "") + String.format(Locale.US, "%,d", displayRpm));
            rpmValue.setContentDescription(estimated
                    ? "Estimated from the fan drive level" : "Measured fan speed");
        } else {
            rpmValue.setText(fanRunning ? "0" : "—");
            rpmValue.setContentDescription(fanRunning ? "Fan stopped" : "Fan speed unavailable");
        }
        dutyValue.setText(actualDuty + "%");
        tempValue.setText(temp > 0 ? Math.round(temp) + "°" : "—");
        if (gpuValue != null) {
            gpuValue.setText(state.gpuTemp > 0 ? Math.round(state.gpuTemp) + "°" : "—");
            gpuValue.setTextColor(state.gpuTemp > 0
                    ? HeatColor.ramp(HeatColor.severity(0, state.gpuTemp)) : 0x55FFFFFF);
        }
        if (srcInfo != null) {
            String cpu = state.cpuTemp > 0 ? Math.round(state.cpuTemp) + "°" : "—";
            String gpu = state.gpuTemp > 0 ? Math.round(state.gpuTemp) + "°" : "—";
            srcInfo.setText(String.format(Loc.s(this, "CPU %s  ·  GPU %s"), cpu, gpu));
        }
        int dutyColor = HeatColor.ramp(HeatColor.fanSeverity(actualDuty, displayRpm, currentTemp));
        int heatColor = HeatColor.ramp(HeatColor.severity(0, currentTemp));
        dutyValue.setTextColor(dutyColor);
        tempValue.setTextColor(heatColor);
        updateManualAppearance();
        styleChips();
        styleSourceChips();
        updateAutoUi();
        curveView.setLive(temp, actualDuty, displayRpm);
        if (state.root) {
            String ex = PerfTuner.Root.executionName();
            status.setText(ex == null ? "ROOT" : ex);
            status.setTextColor(GREEN);
            status.setBackground(Ui.rounded(0x1816C784, dp(12), 0x4469D98B, dp(1)));
        } else {
            status.setText("OFFLINE");
            status.setTextColor(RED);
            status.setBackground(Ui.rounded(0x22FF5C6C, dp(12), 0x66FF8A80, dp(1)));
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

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
