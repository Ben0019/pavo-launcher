package com.ben.pavo;

import android.app.Dialog;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Built-in Pavo app: panel, colour, motion and launcher display settings. */
public final class DisplayActivity extends PavoGlassActivity {
    private int accent = 0xFFA9BEFF;
    private static final int TEXT = 0xF2FFFFFF;
    private static final int MUTED = 0x88FFFFFF;
    private static final int GREEN = StatusColors.OK;
    private static final int AMBER = StatusColors.WARN;
    private static final int RED = StatusColors.ALERT;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final long[] sliderStickAt = {0L};
    private final long[] scrollStickAt = {0L};
    private final List<Row> rows = new ArrayList<>();
    private final List<View> verticalOrder = new ArrayList<>();
    private final List<Row> systemRows = new ArrayList<>();
    private ExecutorService io;
    private Prefs prefs;
    private ControllerNav nav;
    private ControllerNav.RootLayout rootView;
    private ScrollView scrollView;
    private Dialog confirmDialog;

    private boolean updating;
    private boolean destroyed;
    private boolean root;
    private boolean initialFocus;
    private boolean decorated;
    private boolean dataLoaded;
    private long lastNavAt;
    private long lastSliderKeyAt;
    private long refreshSeq;
    private Runnable pendingRefresh;
    private volatile boolean hdrSynced;

    private TextView status;
    private TextView footerStatus;
    private TextView info;
    private TextView closeButton;
    private ChoiceRow refreshRow;
    private ChoiceRow resolutionRow;
    private ChoiceRow aspectRow;
    private ChoiceRow orientationRow;
    private ChoiceRow densityRow;
    private ToggleRow burnInRow;
    private SliderRow saturationRow;
    private SliderRow glowRow;
    private SliderRow brightnessRow;
    private ToggleRow autoBrightnessRow;
    private ToggleRow nightLightRow;
    private SliderRow panelSaturationRow;
    private SliderRow panelTemperatureRow;
    private SliderRow panelRedRow;
    private SliderRow panelGreenRow;
    private SliderRow panelBlueRow;
    private ToggleRow panelHdrRow;

    private int selectedHeight;
    private int selectedAspect;
    private int[] refreshValues = new int[]{0, 60, 120};
    private int[] resolutionHeights = new int[]{0};
    private float nativeAspect = 16f / 9f;
    private int nativeShort;
    private String lastConfigKey = "";
    private int pendingBrightnessPercent = -1;
    private boolean colorPending;
    private boolean tight;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ThemeColors.initialize(this);
        accent = ThemeColors.accent();
        io = Executors.newSingleThreadExecutor();
        prefs = new Prefs(this);
        tight = Ui.widthDp(this) < 700;
        buildUi();
        hideBars();
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideBars();
        hidePerformanceOverlay();
        hdrSynced = false;
        if (nav != null) nav.cancel();
        refresh(0L);
    }

    @Override
    protected void onPause() {
        for (Row row : rows) {
            if (row instanceof ChoiceRow) ((ChoiceRow) row).commit();
        }
        handler.removeCallbacks(brightnessTask);
        if (pendingBrightnessPercent >= 0) applyBrightnessNow();
        handler.removeCallbacks(panelColorTask);
        if (colorPending) applyColorNow();
        if (nav != null) nav.cancel();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(brightnessTask);
        if (pendingBrightnessPercent >= 0) applyBrightnessNow();
        handler.removeCallbacks(panelColorTask);
        if (colorPending) applyColorNow();
        destroyed = true;
        handler.removeCallbacksAndMessages(null);
        if (confirmDialog != null && confirmDialog.isShowing()) {
            try {
                confirmDialog.dismiss();
            } catch (Throwable ignored) {
            }
        }
        confirmDialog = null;
        if (io != null) io.shutdown();
        if (nav != null) nav.release();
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

    // ------------------------------------------------------------------
    // UI
    // ------------------------------------------------------------------

    private void buildUi() {
        rootView = new ControllerNav.RootLayout(this);
        rootView.setFocusable(false);
        rootView.setBackgroundColor(Color.TRANSPARENT);
        applyInsets(rootView);
        nav = new ControllerNav(this, rootView);
        rootView.setNavigator(nav);

        GlassPanel card = new GlassPanel(this, null, accent, 0x4D0B0E14, 26, true);
        card.setClearGlass(true);
        card.setClearBodyAlpha(0);
        card.setSurfaceAlpha(prefs.builtinTransparency() / 100f);
        card.setPadding(dp(tight ? 16 : 22), dp(tight ? 8 : 12),
                dp(tight ? 16 : 22), dp(tight ? 7 : 10));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        cardLp.setMargins(dp(14), dp(12), dp(14), dp(12));
        rootView.addView(card, cardLp);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        card.addView(column, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        column.addView(buildHeader(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(this);
        scrollView = scroll;
        scroll.setFillViewport(false);
        scroll.setVerticalScrollBarEnabled(true);
        scroll.setClipToPadding(false);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, dp(5), 0, dp(5));
        scroll.addView(body, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        column.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        info = text("READING DISPLAY…", 10.5f, MUTED, false);
        info.setPadding(dp(4), dp(3), dp(4), dp(5));
        body.addView(info);

        LinearLayout panelSection = section(body, "PANEL", "Current mode and capability");

        refreshRow = new ChoiceRow(panelSection, "Refresh rate",
                new String[]{Loc.s(this, "Auto"), "60 Hz", "120 Hz"}, 0,
                new ChoiceCallback() {
                    @Override
                    public void onSelected(int index) {
                        if (index == 0) {
                            runSystem(new SystemOp() {
                                @Override
                                public boolean run() {
                                    return DisplayTuner.setRefresh(DisplayActivity.this, 0, true);
                                }
                            }, true, null, null);
                        } else if (index < refreshValues.length) {
                            final int hz = refreshValues[index];
                            if (hz < 30) return;
                            runSystem(new SystemOp() {
                                @Override
                                public boolean run() {
                                    return DisplayTuner.setRefresh(DisplayActivity.this, hz, false);
                                }
                            }, true, null, null);
                        }
                    }
                });
        systemRows.add(refreshRow);
        resolutionRow = new ChoiceRow(panelSection, "Resolution",
                new String[]{Loc.s(this, "Native")}, 0, new ChoiceCallback() {
                    @Override
                    public void onSelected(int index) {
                        if (index == 0) {
                            selectedHeight = 0;
                            runSystem(new SystemOp() {
                                @Override
                                public boolean run() {
                                    return DisplayTuner.resetResolution(DisplayActivity.this);
                                }
                            }, true, "Resolution reset", null);
                        } else if (index < resolutionHeights.length) {
                            selectedHeight = resolutionHeights[index];
                            applyResolution();
                        }
                    }
                });
        systemRows.add(resolutionRow);
        String detectedAspect = aspectLabel(nativeAspect);
        String nativeChip = detectedAspect.isEmpty()
                ? Loc.s(this, "Native")
                : String.format(Loc.displayLocale(this), Loc.s(this, "Native %s"), detectedAspect);
        aspectRow = new ChoiceRow(panelSection, "Aspect ratio",
                new String[]{nativeChip, "16:9", "16:10", "3:2", "4:3", "21:9"}, 0,
                new ChoiceCallback() {
                    @Override
                    public void onSelected(int index) {
                        selectedAspect = index;
                        if (index == 0) {
                            selectedHeight = 0;
                            runSystem(new SystemOp() {
                                @Override
                                public boolean run() {
                                    return DisplayTuner.resetResolution(DisplayActivity.this);
                                }
                            }, true, "Resolution reset", null);
                        } else {
                            if (selectedHeight <= 0) {
                                selectedHeight = nativeShort > 0 ? nativeShort : 1080;
                            }
                            applyAspectResolution();
                        }
                    }
                });
        systemRows.add(aspectRow);
        orientationRow = new ChoiceRow(panelSection, "Orientation",
                new String[]{"Auto", "Landscape", "Portrait"}, 0, new ChoiceCallback() {
                    @Override
                    public void onSelected(int index) {
                        final String mode = index == 0 ? "auto"
                                : index == 1 ? "landscape" : "portrait";
                        runSystem(new SystemOp() {
                            @Override
                            public boolean run() {
                                return DisplayTuner.setRotation(DisplayActivity.this, mode);
                            }
                        }, true, null, null);
                    }
                });
        systemRows.add(orientationRow);
        densityRow = new ChoiceRow(panelSection, "Display size",
                new String[]{"Native", "320", "360", "420", "480"}, 0,
                new ChoiceCallback() {
                    @Override
                    public void onSelected(int index) {
                        final int dpi = index == 0 ? 0 : index == 1 ? 320
                                : index == 2 ? 360 : index == 3 ? 420 : 480;
                        runSystem(new SystemOp() {
                            @Override
                            public boolean run() {
                                return DisplayTuner.setDensity(DisplayActivity.this, dpi);
                            }
                        }, true, null, null);
                    }
                });
        systemRows.add(densityRow);
        brightnessRow = new SliderRow(panelSection, "Brightness", 1, 100, 50, 1,
                new SliderCallback() {
                    @Override
                    public void onValue(int value) {
                        scheduleBrightness(value);
                    }

                    @Override
                    public void onFinished() {
                        applyBrightnessNow();
                    }
                });
        systemRows.add(brightnessRow);
        autoBrightnessRow = new ToggleRow(panelSection, "Auto brightness", false,
                new ToggleCallback() {
                    @Override
                    public void onChanged(final boolean value) {
                        runSystem(new SystemOp() {
                            @Override
                            public boolean run() {
                                return DisplayTuner.setAutoBrightness(DisplayActivity.this, value);
                            }
                        }, true, null, null);
                    }
                });
        systemRows.add(autoBrightnessRow);
        nightLightRow = new ToggleRow(panelSection, "Night light", false,
                new ToggleCallback() {
                    @Override
                    public void onChanged(final boolean value) {
                        runSystem(new SystemOp() {
                            @Override
                            public boolean run() {
                                boolean ok = DisplayTuner.setNightLight(DisplayActivity.this, value);
                                if (ok) ok = DisplayTuner.applyCalibration(DisplayActivity.this, prefs);
                                return ok;
                            }
                        }, true, null, null);
                    }
                });
        systemRows.add(nightLightRow);

        LinearLayout calibration = section(body, "CALIBRATION",
                "Global panel saturation, white point and RGB");
        panelSaturationRow = new SliderRow(calibration, "Saturation", 0, 100,
                prefs.panelSaturation(), 5, new SliderCallback() {
            @Override
            public void onValue(int value) {
                prefs.setPanelSaturation(value);
                applyColorSoon();
            }

            @Override
            public void onFinished() {
                applyColorNow();
            }
        });
        systemRows.add(panelSaturationRow);
        panelTemperatureRow = new SliderRow(calibration, "Temperature", 2500, 6500,
                prefs.panelTemperature(), 100, new SliderCallback() {
            @Override
            public void onValue(int value) {
                prefs.setPanelTemperature(value);
                applyColorSoon();
            }

            @Override
            public void onFinished() {
                applyColorNow();
            }
        });
        systemRows.add(panelTemperatureRow);
        panelHdrRow = new ToggleRow(calibration, "HDR", prefs.panelHdrEnabled(),
                new ToggleCallback() {
            @Override
            public void onChanged(final boolean value) {
                runSystem(new SystemOp() {
                    @Override
                    public boolean run() {
                        return DisplayTuner.setHdrEnabled(DisplayActivity.this, value);
                    }
                }, false, null, new Runnable() {
                    @Override
                    public void run() {
                        prefs.setPanelHdrEnabled(value);
                        panelHdrRow.setOn(value);
                    }
                });
            }
        });
        systemRows.add(panelHdrRow);
        panelRedRow = new SliderRow(calibration, "Red", 50, 150,
                prefs.panelRed(), 5, new SliderCallback() {
            @Override
            public void onValue(int value) {
                prefs.setPanelRed(value);
                applyColorSoon();
            }

            @Override
            public void onFinished() {
                applyColorNow();
            }
        });
        systemRows.add(panelRedRow);
        panelGreenRow = new SliderRow(calibration, "Green", 50, 150,
                prefs.panelGreen(), 5, new SliderCallback() {
            @Override
            public void onValue(int value) {
                prefs.setPanelGreen(value);
                applyColorSoon();
            }

            @Override
            public void onFinished() {
                applyColorNow();
            }
        });
        systemRows.add(panelGreenRow);
        panelBlueRow = new SliderRow(calibration, "Blue", 50, 150,
                prefs.panelBlue(), 5, new SliderCallback() {
            @Override
            public void onValue(int value) {
                prefs.setPanelBlue(value);
                applyColorSoon();
            }

            @Override
            public void onFinished() {
                applyColorNow();
            }
        });
        systemRows.add(panelBlueRow);
        ActionRow resetCalibrationRow = new ActionRow(calibration, "Reset calibration",
                "100% saturation · 6500 K · neutral RGB · HDR on",
                new Runnable() {
                    @Override
                    public void run() {
                        confirmAction("RESET CALIBRATION?",
                                "Restore neutral panel color, clear the color matrix and re-enable DWB and HDR?",
                                "RESET", new Runnable() {
                                    @Override
                                    public void run() {
                                        runSystem(new SystemOp() {
                                            @Override
                                            public boolean run() {
                                                return DisplayTuner.resetCalibration();
                                            }
                                        }, true, "Panel calibration reset", new Runnable() {
                                            @Override
                                            public void run() {
                                                prefs.resetPanelCalibration();
                                                bindCalibrationPrefs();
                                            }
                                        });
                                    }
                                });
                    }
                });
        systemRows.add(resetCalibrationRow);

        LinearLayout pavoSection = section(body, "PAVO DISPLAY",
                "Launcher colors and OLED burn-in protection");
        saturationRow = new SliderRow(pavoSection, "Saturation", 0, 200,
                prefs.colorSaturation(), 5, new SliderCallback() {
            @Override
            public void onValue(int value) {
                prefs.setColorSaturation(value);
                ColorTuning.set(prefs.colorSaturation(), prefs.glowStrength());
            }

            @Override
            public void onFinished() {
            }
        });
        glowRow = new SliderRow(pavoSection, "Glow", 0, 200,
                prefs.glowStrength(), 5, new SliderCallback() {
            @Override
            public void onValue(int value) {
                prefs.setGlowStrength(value);
                ColorTuning.set(prefs.colorSaturation(), prefs.glowStrength());
            }

            @Override
            public void onFinished() {
            }
        });
        burnInRow = new ToggleRow(pavoSection, "Burn-in protection",
                prefs.burnInProtection(), new ToggleCallback() {
            @Override
            public void onChanged(boolean value) {
                prefs.setBurnInProtection(value);
            }
        });
        new ActionRow(pavoSection, "Reset launcher colors",
                "Back to 100% saturation and glow", new Runnable() {
                    @Override
                    public void run() {
                        confirmAction("RESET COLORS?",
                                "Restore launcher saturation and glow to 100%?",
                                "RESET", new Runnable() {
                                    @Override
                                    public void run() {
                                        prefs.setColorSaturation(100);
                                        prefs.setGlowStrength(100);
                                        ColorTuning.set(100, 100);
                                        updating = true;
                                        saturationRow.setValue(100, false);
                                        glowRow.setValue(100, false);
                                        updating = false;
                                        showToast("Launcher colors reset");
                                    }
                                });
                    }
                });
        // Pavo rows are safe without root.

        LinearLayout resetSection = section(body, "RESET", "Return the panel to stock");
        ActionRow resetDisplayRow = new ActionRow(resetSection, "Reset display",
                "Native size, density, auto refresh and rotation", new Runnable() {
            @Override
            public void run() {
                confirmAction("RESET DISPLAY?",
                        "Restore native resolution, density, automatic refresh and rotation?",
                        "RESET", new Runnable() {
                            @Override
                            public void run() {
                                runSystem(new SystemOp() {
                                    @Override
                                    public boolean run() {
                                        return DisplayTuner.resetDisplay(DisplayActivity.this);
                                    }
                                }, true, "Display reset to stock", null);
                            }
                        });
            }
        });
        systemRows.add(resetDisplayRow);

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        TextView hint = text("D-PAD move  ·  ◀ ▶ adjust  ·  A select  ·  B close",
                9f, 0x66FFFFFF, false);
        hint.setMaxLines(2);
        footer.addView(hint, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        footerStatus = text("PSERVER", 9f, AMBER, true);
        footerStatus.setLetterSpacing(0.08f);
        footerStatus.setPadding(dp(8), dp(4), dp(8), dp(4));
        footer.addView(footerStatus);
        column.addView(footer);

        setContentView(rootView);
        buildVerticalOrder();
        setSystemRowsEnabled(false);
        rootView.getViewTreeObserver().addOnGlobalLayoutListener(
                new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override
                    public void onGlobalLayout() {
                        if (rootView.getWidth() <= 0 || rootView.getHeight() <= 0) return;
                        if (rootView.getViewTreeObserver().isAlive()) {
                            rootView.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                        }
                        decorated = true;
                        nav.decorateFocusables();
                        maybeFocusInitial();
                    }
                });
    }

    private void applyInsets(View root) {
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            }
        });
    }

    private void buildVerticalOrder() {
        verticalOrder.clear();
        if (closeButton != null) verticalOrder.add(closeButton);
        for (Row row : rows) verticalOrder.add(row.view);
    }

    private View buildHeader() {
        FrameLayout header = new FrameLayout(this);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView title = text("DISPLAY", tight ? 18f : 20f, TEXT, true);
        title.setTypeface(Fonts.display());
        title.setLetterSpacing(0.05f);
        title.setGravity(Gravity.CENTER);
        titles.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        String deviceName = "";
        try {
            DeviceProfile profile = DeviceProfile.get(this);
            if (profile != null && profile.name != null) {
                deviceName = profile.name.toUpperCase(Locale.ROOT);
            }
        } catch (Throwable ignored) {
        }
        TextView subtitle = text(Loc.s(this, "PANEL  ·  ") + deviceName, 9.5f, MUTED, false);
        subtitle.setLetterSpacing(0.13f);
        subtitle.setGravity(Gravity.CENTER);
        subtitle.setPadding(0, dp(2), 0, 0);
        titles.addView(subtitle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        header.addView(titles, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        status = text("CHECKING", 9f, AMBER, true);
        status.setLetterSpacing(0.06f);
        status.setPadding(dp(9), dp(6), dp(9), dp(6));
        status.setMinHeight(dp(40));
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setBackground(Ui.rounded(0x18FFC857, dp(10), 0x44FFC857, dp(1)));
        status.setContentDescription(Loc.s(this, "Display connection status"));
        status.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                retryRoot();
            }
        });
        header.addView(status, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START | Gravity.CENTER_VERTICAL));

        closeButton = text("\u00D7", 22f, 0xCCFFFFFF, false);
        closeButton.setGravity(Gravity.CENTER);
        closeButton.setIncludeFontPadding(false);
        closeButton.setPadding(dp(8), 0, dp(8), 0);
        closeButton.setMinWidth(dp(44));
        closeButton.setMinHeight(dp(44));
        closeButton.setFocusable(true);
        closeButton.setFocusableInTouchMode(true);
        closeButton.setDefaultFocusHighlightEnabled(false);
        closeButton.setContentDescription(Loc.s(this, "Close"));
        closeButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                finishAnimated();
            }
        });
        header.addView(closeButton, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL));
        return header;
    }

    private LinearLayout section(LinearLayout parent, String title, String subtitle) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(tight ? 10 : 12), dp(tight ? 5 : 7),
                dp(tight ? 10 : 12), dp(tight ? 5 : 7));
        card.setBackground(Ui.rounded(0x300B0E14, dp(16), 0x2EFFFFFF, dp(1)));
        TextView t = text(title, 10f, accent, true);
        t.setLetterSpacing(0.13f);
        card.addView(t);
        if (subtitle != null) {
            TextView s = text(subtitle, 9f, MUTED, false);
            s.setPadding(0, dp(1), 0, dp(2));
            card.addView(s);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        parent.addView(card, lp);
        return card;
    }

    // ------------------------------------------------------------------
    // Rows
    // ------------------------------------------------------------------

    private interface SystemOp {
        boolean run();
    }

    private abstract class Row {
        final View view;
        final String labelText;

        Row(LinearLayout parent, String label) {
            labelText = Loc.s(DisplayActivity.this, label);
            this.view = makeRowView(parent, label);
            view.setFocusable(true);
            view.setFocusableInTouchMode(true);
            view.setDefaultFocusHighlightEnabled(false);
            view.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                @Override
                public void onFocusChange(View v, boolean focused) {
                    if (focused) {
                        v.requestRectangleOnScreen(new Rect(0, 0, v.getWidth(), v.getHeight()), false);
                    } else {
                        onFocusLost();
                    }
                }
            });
            view.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (!v.isEnabled()) return;
                    v.requestFocus();
                    activate();
                }
            });
            rows.add(this);
            view.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override
                public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setContentDescription(accessibilityText());
                    info.setClassName(accessibilityClass());
                    boolean checkable = Row.this instanceof ToggleRow;
                    info.setCheckable(checkable);
                    if (checkable) {
                        boolean on = ((ToggleRow) Row.this).isOn();
                        info.setChecked(on);
                        info.setStateDescription(Loc.s(DisplayActivity.this,
                                on ? "ON" : "OFF"));
                    } else if (Row.this instanceof SliderRow) {
                        SliderRow sr = (SliderRow) Row.this;
                        info.setScrollable(true);
                        info.setStateDescription(sr.valueLabel());
                        info.setRangeInfo(AccessibilityNodeInfo.RangeInfo.obtain(
                                AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT,
                                sr.min, sr.max, sr.currentValue()));
                        if (host.isEnabled()) {
                            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
                            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
                        }
                    } else if (Row.this instanceof ChoiceRow) {
                        ChoiceRow cr = (ChoiceRow) Row.this;
                        info.setStateDescription(cr.selectedLabel());
                        if (host.isEnabled()) {
                            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK);
                        }
                    } else if (Row.this instanceof ActionRow) {
                        if (host.isEnabled()) {
                            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK);
                        }
                    }
                }

                @Override
                public boolean performAccessibilityAction(View host, int action, Bundle args) {
                    if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
                        if (Row.this instanceof SliderRow && host.isEnabled()) {
                            ((SliderRow) Row.this).adjustStep(1);
                            return true;
                        }
                    } else if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
                        if (Row.this instanceof SliderRow && host.isEnabled()) {
                            ((SliderRow) Row.this).adjustStep(-1);
                            return true;
                        }
                    } else if (action == AccessibilityNodeInfo.ACTION_CLICK) {
                        if (host.isEnabled()) {
                            host.performClick();
                            return true;
                        }
                    }
                    return super.performAccessibilityAction(host, action, args);
                }
            });
        }

        void left() {
        }

        void right() {
        }

        void activate() {
        }

        void onFocusLost() {
        }

        boolean isSlider() {
            return false;
        }

        boolean adjustStick(float x, long[] lastAt) {
            return false;
        }

        void adjustStep(int dir) {
        }

        void setEnabled(boolean enabled) {
            view.setEnabled(enabled);
            view.setAlpha(enabled ? 1f : 0.4f);
            updateAccessibility();
        }

        CharSequence accessibilityText() {
            return labelText;
        }

        String accessibilityClass() {
            return "android.view.View";
        }

        void updateAccessibility() {
            view.setContentDescription(accessibilityText());
        }
    }

    private View makeRowView(LinearLayout parent, String label) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(tight ? 3 : 5), dp(8), dp(tight ? 3 : 5));
        row.setMinimumHeight(dp(tight ? 44 : 48));
        row.setBackground(Ui.rounded(0x16FFFFFF, dp(12), 0x22FFFFFF, dp(1)));
        TextView name = text(label, tight ? 10.5f : 11f, 0xE6FFFFFF, false);
        name.setMaxLines(2);
        row.addView(name, new LinearLayout.LayoutParams(
                dp(tight ? 96 : 124), ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(3);
        parent.addView(row, lp);
        return row;
    }

    private interface ChoiceCallback {
        void onSelected(int index);
    }

    private final class ChoiceRow extends Row {
        private TextView[] chips = new TextView[0];
        private final LinearLayout chipRow;
        private String[] options = new String[0];
        private int selected;
        private int applied;
        private final ChoiceCallback callback;

        ChoiceRow(LinearLayout parent, String label, String[] options, int selected,
                  ChoiceCallback callback) {
            super(parent, label);
            this.callback = callback;
            LinearLayout row = (LinearLayout) view;
            chipRow = new LinearLayout(DisplayActivity.this);
            chipRow.setOrientation(LinearLayout.HORIZONTAL);
            chipRow.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(chipRow, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            setOptions(options, selected);
        }

        void setOptions(String[] newOptions, int selectedIndex) {
            options = newOptions == null ? new String[0] : newOptions;
            chipRow.removeAllViews();
            chips = new TextView[options.length];
            for (int i = 0; i < options.length; i++) {
                final int index = i;
                TextView chip = text(options[i], 9f, 0xCCFFFFFF, true);
                chip.setGravity(Gravity.CENTER);
                chip.setPadding(dp(6), dp(6), dp(6), dp(6));
                chip.setMinHeight(dp(tight ? 34 : 38));
                chip.setSingleLine(true);
                chip.setAutoSizeTextTypeUniformWithConfiguration(
                        6, 9, 1, TypedValue.COMPLEX_UNIT_SP);
                chip.setClickable(true);
                chip.setFocusable(false);
                chip.setContentDescription(Loc.s(DisplayActivity.this, options[i]));
                chip.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (!view.isEnabled()) return;
                        view.requestFocus();
                        selected = index;
                        styleSelection();
                        commit();
                    }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, dp(tight ? 34 : 38), 1f);
                if (i > 0) lp.leftMargin = dp(4);
                chipRow.addView(chip, lp);
                chips[i] = chip;
            }
            selected = Math.max(0, Math.min(options.length - 1, selectedIndex));
            applied = selected;
            styleSelection();
            updateAccessibility();
        }

        @Override
        void left() {
            step(-1);
        }

        @Override
        void right() {
            step(1);
        }

        @Override
        void activate() {
            commit();
        }

        @Override
        void onFocusLost() {
            commit();
        }

        private void step(int dir) {
            if (!view.isEnabled() || options.length == 0) return;
            selected = (selected + (dir >= 0 ? 1 : -1) + options.length) % options.length;
            styleSelection();
            updateAccessibility();
        }

        private void commit() {
            if (!view.isEnabled() || selected == applied) return;
            applied = selected;
            if (callback != null) callback.onSelected(selected);
        }

        void selectSilently(int index) {
            if (options.length == 0) return;
            selected = Math.max(0, Math.min(options.length - 1, index));
            applied = selected;
            styleSelection();
            updateAccessibility();
        }

        String selectedLabel() {
            if (selected < 0 || selected >= options.length) return "";
            return Loc.s(DisplayActivity.this, options[selected]);
        }

        private void styleSelection() {
            for (int i = 0; i < chips.length; i++) {
                boolean on = i == selected;
                chips[i].setTextColor(on ? 0xFF061015 : 0xCCFFFFFF);
                chips[i].setBackground(Ui.rounded(on ? accent : 0x18FFFFFF,
                        dp(8), on ? 0xFFFFFFFF : 0x22FFFFFF, dp(1)));
                chips[i].setSelected(on);
            }
        }

        @Override
        void setEnabled(boolean enabled) {
            view.setEnabled(enabled);
            view.setAlpha(enabled ? 1f : 0.4f);
            for (TextView chip : chips) chip.setEnabled(enabled);
            updateAccessibility();
        }

        @Override
        CharSequence accessibilityText() {
            return labelText + " " + selectedLabel();
        }

        @Override
        String accessibilityClass() {
            return "android.widget.Spinner";
        }

        @Override
        void updateAccessibility() {
            view.setContentDescription(accessibilityText());
            view.setStateDescription(selectedLabel());
        }
    }

    private interface ToggleCallback {
        void onChanged(boolean value);
    }

    private final class ToggleRow extends Row {
        private final TextView chip;
        private final ToggleCallback callback;
        private boolean on;

        ToggleRow(LinearLayout parent, String label, boolean on, ToggleCallback callback) {
            super(parent, label);
            this.callback = callback;
            this.on = on;
            chip = text(on ? "ON" : "OFF", 9f, 0xFF061015, true);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(8), dp(6), dp(8), dp(6));
            chip.setMinHeight(dp(34));
            ((LinearLayout) view).addView(chip, new LinearLayout.LayoutParams(
                    dp(72), dp(tight ? 34 : 38)));
            style();
            updateAccessibility();
        }

        @Override
        void left() {
            toggle();
        }

        @Override
        void right() {
            toggle();
        }

        @Override
        void activate() {
            toggle();
        }

        private void toggle() {
            if (!view.isEnabled()) return;
            on = !on;
            style();
            updateAccessibility();
            if (callback != null) callback.onChanged(on);
        }

        void setOn(boolean value) {
            on = value;
            style();
            updateAccessibility();
        }

        boolean isOn() {
            return on;
        }

        private void style() {
            chip.setText(on ? "ON" : "OFF");
            chip.setTextColor(on ? 0xFF061015 : 0xCCFFFFFF);
            chip.setBackground(Ui.rounded(on ? accent : 0x18FFFFFF, dp(8),
                    on ? 0xFFFFFFFF : 0x22FFFFFF, dp(1)));
            view.setSelected(on);
        }

        @Override
        void setEnabled(boolean enabled) {
            view.setEnabled(enabled);
            view.setAlpha(enabled ? 1f : 0.4f);
            chip.setEnabled(enabled);
            updateAccessibility();
        }

        @Override
        CharSequence accessibilityText() {
            return labelText + " " + Loc.s(DisplayActivity.this, on ? "ON" : "OFF");
        }

        @Override
        String accessibilityClass() {
            return "android.widget.Switch";
        }

        @Override
        void updateAccessibility() {
            view.setContentDescription(accessibilityText());
            view.setStateDescription(Loc.s(DisplayActivity.this, on ? "ON" : "OFF"));
        }
    }

    private interface SliderCallback {
        void onValue(int value);

        void onFinished();
    }

    private final class SliderRow extends Row {
        private final SeekBar bar;
        private final TextView value;
        private final SliderCallback callback;
        private final int min;
        private final int max;
        private final int step;
        private boolean dragging;

        SliderRow(LinearLayout parent, String label, int min, int max,
                  int initial, int step, SliderCallback callback) {
            super(parent, label);
            this.min = min;
            this.max = max;
            this.step = Math.max(1, step);
            this.callback = callback;
            LinearLayout row = (LinearLayout) view;
            bar = new SeekBar(DisplayActivity.this);
            bar.setMax(Math.max(0, (max - min) / this.step));
            bar.setProgress(progressFor(quantize(initial)));
            bar.setFocusable(false);
            bar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            bar.setSplitTrack(false);
            bar.setPadding(dp(9), 0, dp(9), 0);
            bar.setMinimumHeight(dp(40));
            bar.setProgressTintList(android.content.res.ColorStateList.valueOf(accent));
            bar.setThumbTintList(android.content.res.ColorStateList.valueOf(accent));
            bar.setProgressBackgroundTintList(
                    android.content.res.ColorStateList.valueOf(0x33FFFFFF));
            row.addView(bar, new LinearLayout.LayoutParams(0, dp(44), 1f));
            value = text(label(currentValue()), 9.5f, accent, true);
            value.setGravity(Gravity.END);
            value.setMinWidth(dp(72));
            row.addView(value);
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    int valueNow = currentValue();
                    value.setText(label(valueNow));
                    updateAccessibility();
                    if (fromUser && !updating && SliderRow.this.callback != null) {
                        SliderRow.this.callback.onValue(valueNow);
                    }
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {
                    dragging = true;
                }

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                    dragging = false;
                    if (SliderRow.this.callback != null) {
                        SliderRow.this.callback.onFinished();
                    }
                }
            });
            updateAccessibility();
        }

        boolean isDragging() {
            return dragging;
        }

        int quantize(int value) {
            int clamped = Math.max(min, Math.min(max, value));
            long steps = Math.round((clamped - min) / (float) step);
            int q = (int) (min + steps * step);
            return Math.max(min, Math.min(max, q));
        }

        int progressFor(int quantized) {
            return Math.max(0, Math.min(bar.getMax(), (quantized - min) / step));
        }

        int currentValue() {
            return quantize(min + bar.getProgress() * step);
        }

        String valueLabel() {
            return label(currentValue());
        }

        @Override
        void left() {
            adjust(-step);
        }

        @Override
        void right() {
            adjust(step);
        }

        @Override
        void activate() {
        }

        @Override
        boolean isSlider() {
            return true;
        }

        @Override
        boolean adjustStick(float x, long[] lastAt) {
            if (!view.isEnabled()) return false;
            return SliderStick.adjust(bar, x, lastAt, view);
        }

        @Override
        void adjustStep(int dir) {
            adjust(dir >= 0 ? step : -step);
        }

        private void adjust(int delta) {
            if (!view.isEnabled()) return;
            int current = currentValue();
            int next = quantize(current + delta);
            if (next == current) return;
            setValue(next, true);
        }

        void setValue(int valueNow, boolean notify) {
            int q = quantize(valueNow);
            boolean prev = updating;
            updating = true;
            bar.setProgress(progressFor(q));
            updating = prev;
            int actual = currentValue();
            value.setText(label(actual));
            updateAccessibility();
            if (notify && callback != null) callback.onValue(actual);
        }

        private String label(int valueNow) {
            if (min == 2500) {
                return String.format(Loc.displayLocale(DisplayActivity.this),
                        Loc.s(DisplayActivity.this, "%d K"), valueNow);
            }
            return String.format(Loc.displayLocale(DisplayActivity.this),
                    Loc.s(DisplayActivity.this, "%d%%"), valueNow);
        }

        @Override
        void setEnabled(boolean enabled) {
            view.setEnabled(enabled);
            view.setAlpha(enabled ? 1f : 0.4f);
            bar.setEnabled(enabled);
            updateAccessibility();
        }

        @Override
        CharSequence accessibilityText() {
            return labelText + " " + valueLabel();
        }

        @Override
        String accessibilityClass() {
            return "android.widget.SeekBar";
        }

        @Override
        void updateAccessibility() {
            view.setContentDescription(accessibilityText());
            view.setStateDescription(valueLabel());
        }
    }

    private final class ActionRow extends Row {
        private final Runnable action;

        ActionRow(LinearLayout parent, String label, String detail, Runnable action) {
            super(parent, label);
            this.action = action;
            LinearLayout row = (LinearLayout) view;
            TextView d = text(detail, 9f, MUTED, false);
            d.setGravity(Gravity.END);
            d.setMaxLines(2);
            row.addView(d);
            updateAccessibility();
        }

        @Override
        void activate() {
            if (!view.isEnabled() || action == null) return;
            Haptics.click(view);
            action.run();
        }

        @Override
        void setEnabled(boolean enabled) {
            view.setEnabled(enabled);
            view.setAlpha(enabled ? 1f : 0.4f);
            updateAccessibility();
        }

        @Override
        String accessibilityClass() {
            return "android.widget.Button";
        }
    }

    // ------------------------------------------------------------------
    // State
    // ------------------------------------------------------------------

    private void refresh(long delay) {
        if (destroyed) return;
        if (pendingRefresh != null) handler.removeCallbacks(pendingRefresh);
        final long seq = ++refreshSeq;
        pendingRefresh = new Runnable() {
            @Override
            public void run() {
                pendingRefresh = null;
                if (destroyed) return;
                startRefresh(seq);
            }
        };
        handler.postDelayed(pendingRefresh, Math.max(0L, delay));
    }

    private void startRefresh(final long seq) {
        if (io == null || destroyed) return;
        io.execute(new Runnable() {
            @Override
            public void run() {
                final boolean ok = DisplayTuner.available();
                if (ok) {
                    if (!hdrSynced) {
                        int hdr = DisplayTuner.readHdrState();
                        if (hdr >= 0) {
                            prefs.setPanelHdrEnabled(hdr == 0);
                            hdrSynced = true;
                        }
                    }
                    DisplayTuner.applyCalibration(DisplayActivity.this, prefs);
                }
                final DisplayTuner.Snapshot snapshot = DisplayTuner.read(DisplayActivity.this);
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || seq != refreshSeq) return;
                        root = ok;
                        bind(snapshot);
                    }
                });
            }
        });
    }

    private void retryRoot() {
        if (destroyed || io == null) return;
        status.setText("CHECKING");
        status.setTextColor(AMBER);
        io.execute(new Runnable() {
            @Override
            public void run() {
                PerfTuner.Root.resetCheck();
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!destroyed) refresh(0L);
                    }
                });
            }
        });
    }

    private String aspectLabel(float ratio) {
        if (ratio <= 0f) return "";
        float[] known = {16f / 9f, 16f / 10f, 3f / 2f, 4f / 3f, 21f / 9f};
        String[] labels = {"16:9", "16:10", "3:2", "4:3", "21:9"};
        for (int i = 0; i < known.length; i++) {
            if (Math.abs(ratio - known[i]) < 0.02f) return labels[i];
        }
        return String.format(Loc.displayLocale(this), Loc.s(this, "%.2f:1"), ratio);
    }

    private void configureOptions(DisplayTuner.Snapshot s) {
        int[] rates = s.refreshRates;
        if (rates == null || rates.length == 0) rates = new int[]{60, 120};
        int nativeSide = Math.min(s.nativeWidth, s.nativeHeight);
        if (nativeSide <= 0) nativeSide = Math.min(s.width, s.height);
        if (nativeSide > 0) nativeShort = nativeSide;
        if (s.nativeAspect > 0f) nativeAspect = s.nativeAspect;
        String detectedAspect = aspectLabel(nativeAspect);
        String nativeChip = detectedAspect.isEmpty()
                ? Loc.s(this, "Native")
                : String.format(Loc.displayLocale(this), Loc.s(this, "Native %s"), detectedAspect);
        String key = Arrays.toString(rates) + "|" + nativeShort + "|" + nativeChip;
        if (key.equals(lastConfigKey)) return;
        lastConfigKey = key;

        refreshValues = new int[rates.length + 1];
        String[] refreshOptions = new String[rates.length + 1];
        refreshOptions[0] = Loc.s(this, "Auto");
        for (int i = 0; i < rates.length; i++) {
            refreshValues[i + 1] = rates[i];
            refreshOptions[i + 1] = String.format(Loc.displayLocale(this),
                    Loc.s(this, "%d Hz"), rates[i]);
        }
        refreshRow.setOptions(refreshOptions, 0);

        List<Integer> rungs = new ArrayList<>();
        for (int h : new int[]{1440, 1200, 1080, 900, 720}) {
            if (nativeShort > 0 && h < nativeShort) rungs.add(h);
        }
        resolutionHeights = new int[rungs.size() + 1];
        String[] resolutionOptions = new String[rungs.size() + 1];
        resolutionOptions[0] = Loc.s(this, "Native");
        for (int i = 0; i < rungs.size(); i++) {
            resolutionHeights[i + 1] = rungs.get(i);
            resolutionOptions[i + 1] = String.format(Loc.displayLocale(this),
                    Loc.s(this, "%dp"), rungs.get(i));
        }
        resolutionRow.setOptions(resolutionOptions, 0);
        aspectRow.setOptions(new String[]{nativeChip, "16:9", "16:10", "3:2", "4:3", "21:9"}, 0);
    }

    private void applyResolution() {
        if (selectedHeight <= 0) {
            runSystem(new SystemOp() {
                @Override
                public boolean run() {
                    return DisplayTuner.resetResolution(DisplayActivity.this);
                }
            }, true, "Resolution reset", null);
            return;
        }
        applyAspectResolution();
    }

    private void applyAspectResolution() {
        int height = selectedHeight > 0 ? selectedHeight
                : (nativeShort > 0 ? nativeShort : 1080);
        float ratio;
        switch (selectedAspect) {
            case 1: ratio = 16f / 9f; break;
            case 2: ratio = 16f / 10f; break;
            case 3: ratio = 3f / 2f; break;
            case 4: ratio = 4f / 3f; break;
            case 5: ratio = 21f / 9f; break;
            default: ratio = nativeAspect > 0f ? nativeAspect : 16f / 9f; break;
        }
        final int shortSide = height;
        final int longSide = Math.max(shortSide + 1, Math.round(shortSide * ratio));
        runSystem(new SystemOp() {
            @Override
            public boolean run() {
                return DisplayTuner.setResolution(DisplayActivity.this, longSide, shortSide);
            }
        }, true, "Resolution changed · some apps may restart", null);
    }

    private void bind(DisplayTuner.Snapshot s) {
        if (s == null) return;
        dataLoaded = true;
        updating = true;
        configureOptions(s);
        String aspectInfo = aspectLabel(s.nativeAspect);
        String refreshInfo = String.format(Loc.displayLocale(this),
                Loc.s(this, "%.0f Hz"), s.refresh);
        String hdrInfo = prefs.panelHdrEnabled() ? s.hdr : Loc.s(this, "HDR OFF");
        info.setText(aspectInfo.isEmpty()
                ? String.format(Loc.displayLocale(this),
                        Loc.s(this, "%d × %d  ·  %d dpi  ·  %s  ·  %s"),
                        s.width, s.height, s.densityDpi, refreshInfo, hdrInfo)
                : String.format(Loc.displayLocale(this),
                        Loc.s(this, "%d × %d  ·  %s  ·  %d dpi  ·  %s  ·  %s"),
                        s.width, s.height, aspectInfo, s.densityDpi, refreshInfo, hdrInfo));
        String connected = PServer.isRootFallback() ? "ROOT CONNECTED" : "PSERVER CONNECTED";
        String required = PServer.isRootFallback() ? "ROOT REQUIRED" : "PSERVER REQUIRED";
        status.setText(root ? connected : required);
        status.setTextColor(root ? GREEN : RED);
        status.setBackground(Ui.rounded(root ? 0x1816C784 : 0x22FF5C6C,
                dp(10), root ? 0x4469D98B : 0x66FF8A80, dp(1)));

        int refreshIndex = 0;
        if (!s.refreshAuto) {
            int target = s.peakRefresh > 0 ? s.peakRefresh : s.minRefresh;
            int bestDelta = Integer.MAX_VALUE;
            for (int i = 1; i < refreshValues.length; i++) {
                int delta = Math.abs(refreshValues[i] - target);
                if (delta < bestDelta) {
                    bestDelta = delta;
                    refreshIndex = i;
                }
            }
        }
        refreshRow.selectSilently(refreshIndex);

        int shortSide = Math.min(s.width, s.height);
        int longSide = Math.max(s.width, s.height);
        int nativeShortSide = Math.min(s.nativeWidth, s.nativeHeight);
        int nativeLongSide = Math.max(s.nativeWidth, s.nativeHeight);
        boolean nativeSize = nativeShortSide > 0
                && shortSide == nativeShortSide && longSide == nativeLongSide;
        int res = 0;
        if (!nativeSize) {
            for (int i = 1; i < resolutionHeights.length; i++) {
                if (shortSide == resolutionHeights[i]) {
                    res = i;
                    break;
                }
            }
        }
        resolutionRow.selectSilently(res);
        selectedHeight = res > 0 && res < resolutionHeights.length
                ? resolutionHeights[res] : 0;

        int aspect = 0;
        if (!nativeSize) {
            float ratio = longSide / (float) Math.max(1, shortSide);
            if (Math.abs(ratio - 16f / 9f) < 0.035f) aspect = 1;
            else if (Math.abs(ratio - 16f / 10f) < 0.035f) aspect = 2;
            else if (Math.abs(ratio - 3f / 2f) < 0.035f) aspect = 3;
            else if (Math.abs(ratio - 4f / 3f) < 0.035f) aspect = 4;
            else if (Math.abs(ratio - 21f / 9f) < 0.045f) aspect = 5;
        }
        selectedAspect = aspect;
        aspectRow.selectSilently(aspect);

        boolean portrait;
        if (s.naturalLandscape) portrait = s.rotation == 1 || s.rotation == 3;
        else portrait = s.rotation == 0 || s.rotation == 2;
        int orientation = s.autoRotate ? 0 : (portrait ? 2 : 1);
        orientationRow.selectSilently(orientation);

        int dens = 0;
        if (s.densityDpi == 320) dens = 1;
        else if (s.densityDpi == 360) dens = 2;
        else if (s.densityDpi == 420) dens = 3;
        else if (s.densityDpi == 480) dens = 4;
        densityRow.selectSilently(dens);

        if (!panelSaturationRow.isDragging()) {
            panelSaturationRow.setValue(prefs.panelSaturation(), false);
        }
        if (!panelTemperatureRow.isDragging()) {
            panelTemperatureRow.setValue(prefs.panelTemperature(), false);
        }
        if (!panelRedRow.isDragging()) {
            panelRedRow.setValue(prefs.panelRed(), false);
        }
        if (!panelGreenRow.isDragging()) {
            panelGreenRow.setValue(prefs.panelGreen(), false);
        }
        if (!panelBlueRow.isDragging()) {
            panelBlueRow.setValue(prefs.panelBlue(), false);
        }
        panelHdrRow.setOn(prefs.panelHdrEnabled());
        saturationRow.setValue(prefs.colorSaturation(), false);
        glowRow.setValue(prefs.glowStrength(), false);
        burnInRow.setOn(prefs.burnInProtection());
        if (!brightnessRow.isDragging() && pendingBrightnessPercent < 0) {
            brightnessRow.setValue(s.brightnessPercent, false);
        }
        autoBrightnessRow.setOn(s.autoBrightness);
        nightLightRow.setOn(s.nightLight);
        updating = false;
        setSystemRowsEnabled(root);
        if (footerStatus != null) {
            footerStatus.setText(root ? connected : required);
            footerStatus.setTextColor(root ? GREEN : RED);
        }
        if (rootView.getWidth() > 0) {
            nav.decorateFocusables();
            decorated = true;
        }
        maybeFocusInitial();
    }

    private void bindCalibrationPrefs() {
        updating = true;
        panelSaturationRow.setValue(prefs.panelSaturation(), false);
        panelTemperatureRow.setValue(prefs.panelTemperature(), false);
        panelRedRow.setValue(prefs.panelRed(), false);
        panelGreenRow.setValue(prefs.panelGreen(), false);
        panelBlueRow.setValue(prefs.panelBlue(), false);
        panelHdrRow.setOn(prefs.panelHdrEnabled());
        updating = false;
    }

    private void setSystemRowsEnabled(boolean enabled) {
        for (Row row : systemRows) row.setEnabled(enabled);
    }

    private void maybeFocusInitial() {
        if (initialFocus || destroyed || !dataLoaded) return;
        View target = null;
        for (Row row : rows) {
            if (row.view.isEnabled() && row.view.getVisibility() == View.VISIBLE) {
                target = row.view;
                break;
            }
        }
        if (target == null) target = closeButton;
        if (target == null) return;
        if (!decorated && rootView.getWidth() > 0) {
            decorated = true;
            nav.decorateFocusables();
        }
        if (target.requestFocus() || target.isFocused()) initialFocus = true;
    }

    private void runSystem(final SystemOp op, final boolean slowRefresh,
                           final String successMessage, final Runnable onSuccess) {
        if (op == null || destroyed) return;
        if (!root) {
            showToast("PServer unavailable");
            return;
        }
        if (io == null) return;
        io.execute(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                try {
                    ok = op.run();
                } catch (Throwable ignored) {
                    ok = false;
                }
                final boolean result = ok;
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (result && onSuccess != null && !destroyed) {
                            onSuccess.run();
                        }
                        if (result && successMessage != null) {
                            showToast(successMessage);
                        } else if (!result) {
                            showToast("Could not apply display change");
                        }
                        if (!destroyed) refresh(slowRefresh ? 650L : 350L);
                    }
                });
            }
        });
    }

    private void scheduleBrightness(int percent) {
        pendingBrightnessPercent = Math.max(1, Math.min(100, percent));
        handler.removeCallbacks(brightnessTask);
        handler.postDelayed(brightnessTask, 120L);
    }

    private final Runnable brightnessTask = new Runnable() {
        @Override
        public void run() {
            applyBrightnessNow();
        }
    };

    private void applyBrightnessNow() {
        handler.removeCallbacks(brightnessTask);
        int percent = pendingBrightnessPercent;
        pendingBrightnessPercent = -1;
        if (percent < 0 || destroyed || !root || io == null) return;
        io.execute(new Runnable() {
            @Override
            public void run() {
                final boolean ok = DisplayTuner.setBrightness(
                        DisplayActivity.this, percent);
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed) return;
                        if (!ok) showToast("Could not change brightness");
                        else refresh(250L);
                    }
                });
            }
        });
    }

    private final Runnable panelColorTask = new Runnable() {
        @Override
        public void run() {
            applyColorNow();
        }
    };

    /** Coalesce the rapid stream of D-pad slider steps into one root write. */
    private void applyColorSoon() {
        if (destroyed || !root) return;
        colorPending = true;
        handler.removeCallbacks(panelColorTask);
        handler.postDelayed(panelColorTask, 60L);
    }

    private void applyColorNow() {
        handler.removeCallbacks(panelColorTask);
        colorPending = false;
        if (destroyed || !root || io == null) return;
        io.execute(new Runnable() {
            @Override
            public void run() {
                final boolean ok = DisplayTuner.applyPanelColor(
                        DisplayActivity.this, prefs);
                if (!ok) {
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!destroyed) showToast("Could not apply panel calibration");
                        }
                    });
                }
            }
        });
    }

    // ------------------------------------------------------------------
    // Confirmation dialog
    // ------------------------------------------------------------------

    private void confirmAction(String title, String message, String confirmLabel,
                               final Runnable onConfirm) {
        if (destroyed) return;
        if (confirmDialog != null && confirmDialog.isShowing()) return;
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);
        final ControllerNav dialogNav = new ControllerNav(this, null);
        ControllerNav.RootLayout root = new ControllerNav.RootLayout(this);
        root.setNavigator(dialogNav);
        root.setFocusable(false);
        root.setBackgroundColor(Color.TRANSPARENT);
        View veil = new View(this);
        veil.setBackgroundColor(0x66000000);
        root.addView(veil, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        GlassPanel card = new GlassPanel(this, null, accent, 0x660B0E14, 24, true);
        card.setFrosted(true);
        card.setPadding(dp(18), dp(16), dp(18), dp(14));
        card.setClickable(true);
        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
            }
        });
        int maxW = Math.min(getResources().getDisplayMetrics().widthPixels - dp(40), dp(430));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                Math.max(dp(260), maxW), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        root.addView(card, cardLp);

        TextView titleView = text(title, 12.5f, TEXT, true);
        titleView.setLetterSpacing(0.10f);
        card.addView(titleView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView messageView = text(message, 10f, 0xB8FFFFFF, false);
        messageView.setLineSpacing(0f, 1.12f);
        messageView.setPadding(0, dp(8), 0, dp(14));
        card.addView(messageView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        TextView cancel = dialogButton("CANCEL");
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                0, dp(44), 1f);
        cancelLp.rightMargin = dp(8);
        actions.addView(cancel, cancelLp);

        TextView confirm = dialogButton(confirmLabel);
        confirm.setTextColor(0xFFFFFFFF);
        confirm.setBackground(Ui.rounded(0xE6FF3D3D, dp(10),
                0x99FF8A80, dp(1)));
        confirm.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                if (onConfirm != null) onConfirm.run();
            }
        });
        actions.addView(confirm, new LinearLayout.LayoutParams(0, dp(44), 1f));
        card.addView(actions, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dialog.setContentView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.width = WindowManager.LayoutParams.MATCH_PARENT;
            lp.height = WindowManager.LayoutParams.MATCH_PARENT;
            lp.dimAmount = 0f;
            window.setAttributes(lp);
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        confirmDialog = dialog;
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                dialogNav.release();
                if (confirmDialog == dialog) confirmDialog = null;
            }
        });
        dialog.show();
        dialogNav.attachDialog(dialog, card);
        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface d, int keyCode, KeyEvent event) {
                if ((keyCode == KeyEvent.KEYCODE_BUTTON_B || keyCode == KeyEvent.KEYCODE_BACK)
                        && event.getAction() == KeyEvent.ACTION_DOWN
                        && event.getRepeatCount() == 0) {
                    dialog.dismiss();
                    return true;
                }
                return false;
            }
        });
        Window shown = dialog.getWindow();
        if (shown != null) {
            shown.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN);
            WindowInsetsController c = shown.getDecorView().getWindowInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                c.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        }
        card.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (dialog.isShowing()) {
                    dialogNav.decorateFocusables();
                    if (!cancel.isFocused()) cancel.requestFocus();
                }
            }
        }, 140L);
    }

    private TextView dialogButton(String label) {
        TextView button = text(label, 9.5f, 0xFFFFFFFF, true);
        button.setGravity(Gravity.CENTER);
        button.setFocusable(true);
        button.setFocusableInTouchMode(true);
        button.setClickable(true);
        button.setMinHeight(dp(44));
        button.setDefaultFocusHighlightEnabled(false);
        button.setBackground(Ui.rounded(0x1FFFFFFF, dp(10), 0x44FFFFFF, dp(1)));
        return button;
    }

    // ------------------------------------------------------------------
    // Controller
    // ------------------------------------------------------------------

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (SliderStick.isGamepad(event)
                && event.getActionMasked() == MotionEvent.ACTION_MOVE) {
            Row row = rowFor(getCurrentFocus());
            if (row != null && row.isSlider() && row.view.isEnabled()) {
                float rx = SliderStick.rightX(event);
                if (SliderStick.active(rx) && row.adjustStick(rx, sliderStickAt)) {
                    return true;
                }
            }
            float ry = StickScroll.rightY(event);
            if (StickScroll.active(ry)
                    && StickScroll.scroll(scrollView, ry, scrollStickAt)) return true;
        }
        if (nav != null && nav.dispatchGenericMotionEvent(event)) return true;
        return super.dispatchGenericMotionEvent(event);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (ControllerNav.isSyntheticStickDpad(event)) return true;
        int code = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        boolean repeat = down && event.getRepeatCount() > 0;
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_BUTTON_B) {
            if (down && !repeat) finishAnimated();
            return true;
        }
        if (code == KeyEvent.KEYCODE_BUTTON_A
                || code == KeyEvent.KEYCODE_DPAD_CENTER
                || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            if (down && !repeat) {
                View focused = getCurrentFocus();
                if (focused == closeButton) {
                    finishAnimated();
                } else {
                    Row row = rowFor(focused);
                    if (row != null) {
                        if (row.view.isEnabled()) row.activate();
                    } else if (focused != null) {
                        focused.performClick();
                    }
                }
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (down) {
                ControllerNav.noteExternalDpad(event);
                int dir = code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1;
                Row row = rowFor(getCurrentFocus());
                if (row != null) {
                    if (row.view.isEnabled()) {
                        if (row.isSlider()) {
                            long now = SystemClock.uptimeMillis();
                            if (!repeat || now - lastSliderKeyAt >= 55L) {
                                lastSliderKeyAt = now;
                                if (dir > 0) row.right();
                                else row.left();
                                Haptics.tick(row.view);
                            }
                        } else if (!repeat) {
                            if (dir > 0) row.right();
                            else row.left();
                            if (!(row instanceof ActionRow)) Haptics.tick(row.view);
                        }
                    }
                }
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
            if (!down) return true;
            ControllerNav.noteExternalDpad(event);
            long now = SystemClock.uptimeMillis();
            if (repeat && now - lastNavAt < 65L) return true;
            lastNavAt = now;
            moveFocus(code == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : -1);
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private Row rowFor(View v) {
        for (Row row : rows) if (row.view == v) return row;
        return null;
    }

    private void moveFocus(int delta) {
        View focused = getCurrentFocus();
        int index = verticalOrder.indexOf(focused);
        if (index < 0) index = delta > 0 ? -1 : verticalOrder.size();
        int next = index;
        for (int i = 0; i < verticalOrder.size(); i++) {
            next = Math.max(0, Math.min(verticalOrder.size() - 1, next + delta));
            View candidate = verticalOrder.get(next);
            if (candidate != null && candidate.isEnabled()
                    && candidate.getVisibility() == View.VISIBLE) {
                if (candidate.requestFocus() || candidate.isFocused()) {
                    Haptics.tick(candidate);
                    return;
                }
            }
            if (next == 0 || next == verticalOrder.size() - 1) break;
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private TextView text(String value, float size, int color, boolean medium) {
        TextView t = new LTextView(this);
        t.setText(value);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        t.setTextColor(color);
        if (medium) {
            t.setTypeface(Fonts.uiMedium());
        }
        return t;
    }

    private void showToast(String message) {
        try {
            LToast.makeText(getApplicationContext(), message, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    private int dp(float value) {
        return Ui.dp(this, value);
    }
}
