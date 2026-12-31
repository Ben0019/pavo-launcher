package com.ben.pavo;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Built-in Pavo app: system-wide haptic strength, previews and switches. */
public final class HapticsActivity extends PavoGlassActivity {
    private static final String TOUCH_KEY = "haptic_feedback_intensity";
    private static final String NOTIFY_KEY = "notification_vibration_intensity";
    private static final String ALARM_KEY = "alarm_vibration_intensity";
    private static final String RING_KEY = "ring_vibration_intensity";
    private static final String OLD_RING_KEY = "ringtone_vibration_intensity";
    private static final String HAPTIC_ENABLED_KEY = "haptic_feedback_enabled";
    private static final String RING_ENABLED_KEY = "vibrate_when_ringing";

    private static final int DEFAULT_LEVEL = 2;
    private static final int DEFAULT_STRENGTH = 70;

    private static final int TEXT = 0xF2FFFFFF;
    private static final int MUTED = 0x88FFFFFF;
    private static final int GREEN = 0xFF69D98B;
    private static final int AMBER = 0xFFFFC857;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<Row> rows = new ArrayList<>();
    private final List<View> verticalOrder = new ArrayList<>();
    private final List<TextView> previewChips = new ArrayList<>();
    private final Map<String, Integer> confirmed = new HashMap<>();
    private final Map<String, Integer> pendingWrites = new LinkedHashMap<>();
    private final Set<String> inFlight = new HashSet<>();
    private final long[] sliderStickAt = {0L};
    private final long[] scrollStickAt = {0L};

    private ExecutorService io;
    private Prefs prefs;
    private Context appContext;
    private ControllerNav nav;
    private ControllerNav.RootLayout rootView;
    private ScrollView scrollView;
    private TextView status;
    private TextView closeButton;
    private IntensityRow touchRow;
    private IntensityRow notifyRow;
    private IntensityRow alarmRow;
    private IntensityRow ringRow;
    private ToggleRow hapticSwitch;
    private ToggleRow ringSwitch;
    private ActionRow resetRow;

    private int accent = 0xFFA9BEFF;
    private boolean tight;
    private boolean updating;
    private boolean destroyed;
    private boolean initialFocus;
    private boolean decorated;
    private boolean dataLoaded;
    private boolean writable;
    private long lastNavAt;
    private long lastSliderKeyAt;
    private int readSeq;

    private static final class SettingsData {
        int touch;
        int notify;
        int alarm;
        int ring;
        boolean systemHapticOn;
        boolean ringOn;
        boolean available;
        boolean rootFallback;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ThemeColors.initialize(this);
        accent = ThemeColors.accent();
        prefs = new Prefs(this);
        appContext = getApplicationContext();
        io = Executors.newSingleThreadExecutor();
        tight = Ui.widthDp(this) < 700;
        buildUi();
        hideBars();
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideBars();
        hidePerformanceOverlay();
        refreshSettings();
    }

    @Override
    protected void onPause() {
        flushWritesNow();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (!destroyed) flushWritesNow();
        destroyed = true;
        handler.removeCallbacksAndMessages(null);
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

    // ------------------------------------------------------------------ UI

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

        LinearLayout strength = section(body, "STRENGTH",
                "Applies to every app.");
        touchRow = new IntensityRow(strength, "Touch feedback", TOUCH_KEY);
        notifyRow = new IntensityRow(strength, "Notifications", NOTIFY_KEY);
        alarmRow = new IntensityRow(strength, "Alarms", ALARM_KEY);
        ringRow = new IntensityRow(strength, "Ringtones", RING_KEY);

        LinearLayout test = section(body, "TEST", "Uses the current touch strength.");
        LinearLayout testRow = new LinearLayout(this);
        testRow.setOrientation(LinearLayout.HORIZONTAL);
        testRow.setPadding(0, dp(4), 0, dp(2));
        test.addView(testRow);
        addPreview(testRow, "TICK", 12, 170);
        addPreview(testRow, "CLICK", 28, 255);
        addPreview(testRow, "THUD", 45, 255);
        addPreview(testRow, "LONG", 120, 210);

        LinearLayout system = section(body, "SYSTEM", null);
        hapticSwitch = new ToggleRow(system, "Haptic feedback", HAPTIC_ENABLED_KEY, true);
        ringSwitch = new ToggleRow(system, "Vibrate when ringing", RING_ENABLED_KEY, false);

        LinearLayout resetSection = section(body, "RESET", null);
        resetRow = new ActionRow(resetSection, "Restore default strength", new Runnable() {
            @Override
            public void run() {
                resetStrength();
            }
        });

        status = text("CHECKING", 9f, AMBER, true);
        status.setPadding(dp(4), dp(8), dp(4), dp(4));
        status.setMinHeight(dp(44));
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setFocusable(true);
        status.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                refreshSettings();
            }
        });
        status.setContentDescription(Loc.s(this, "Haptics status"));
        body.addView(status);

        setContentView(rootView);
        buildVerticalOrder();
        setRowsEnabled(false);
        updatePreviewsEnabled();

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
        if (touchRow != null) verticalOrder.add(touchRow.view);
        if (notifyRow != null) verticalOrder.add(notifyRow.view);
        if (alarmRow != null) verticalOrder.add(alarmRow.view);
        if (ringRow != null) verticalOrder.add(ringRow.view);
        if (!previewChips.isEmpty()) verticalOrder.add(previewChips.get(0));
        if (hapticSwitch != null) verticalOrder.add(hapticSwitch.view);
        if (ringSwitch != null) verticalOrder.add(ringSwitch.view);
        if (resetRow != null) verticalOrder.add(resetRow.view);
        if (status != null) verticalOrder.add(status);
    }

    private View buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("HAPTICS", tight ? 18f : 22f, TEXT, true);
        title.setTypeface(Fonts.display());
        title.setLetterSpacing(0.06f);
        title.setGravity(Gravity.CENTER);
        top.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView close = text("\u2715", 12f, 0xCCFFFFFF, false);
        closeButton = close;
        close.setGravity(Gravity.CENTER);
        close.setPadding(dp(10), dp(6), dp(10), dp(6));
        close.setMinWidth(dp(44));
        close.setMinHeight(dp(44));
        close.setFocusable(true);
        close.setFocusableInTouchMode(true);
        close.setDefaultFocusHighlightEnabled(false);
        close.setContentDescription(Loc.s(this, "Close"));
        close.setBackground(Ui.rounded(0x16FFFFFF, dp(10), 0x22FFFFFF, dp(1)));
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finishAnimated();
            }
        });
        close.setId(View.generateViewId());
        top.addView(close);
        header.addView(top, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView sub = text("SYSTEM WIDE", 8.5f, MUTED, false);
        sub.setGravity(Gravity.CENTER);
        sub.setLetterSpacing(0.1f);
        sub.setPadding(0, dp(2), 0, dp(2));
        header.addView(sub);
        return header;
    }

    private void addPreview(LinearLayout parent, final String label,
                            final int ms, final int amp) {
        TextView chip = text(label, 9f, 0xCCFFFFFF, true);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(4), dp(9), dp(4), dp(9));
        chip.setMinHeight(dp(44));
        chip.setMinimumHeight(dp(44));
        chip.setBackground(Ui.rounded(0x16FFFFFF, dp(11), 0x22FFFFFF, dp(1)));
        chip.setFocusable(true);
        chip.setFocusableInTouchMode(true);
        chip.setDefaultFocusHighlightEnabled(false);
        chip.setContentDescription(Loc.s(this, "Preview") + " " + Loc.s(this, label));
        chip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!v.isEnabled()) return;
                v.requestFocus();
                Haptics.preview(HapticsActivity.this, ms, amp / 255f);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.rightMargin = dp(5);
        parent.addView(chip, lp);
        previewChips.add(chip);
    }

    private LinearLayout section(LinearLayout parent, String title, String subtitle) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(tight ? 10 : 12), dp(tight ? 5 : 7),
                dp(tight ? 10 : 12), dp(tight ? 5 : 7));
        card.setBackground(Ui.rounded(0x300B0E14, dp(16), 0x2EFFFFFF, dp(1)));
        TextView t = text(title, 10f, accent, true);
        t.setLetterSpacing(0.13f);
        t.setPadding(dp(2), 0, dp(2), 0);
        card.addView(t);
        if (subtitle != null && !tight) {
            TextView s = text(subtitle, 8.8f, MUTED, false);
            s.setPadding(dp(2), dp(1), dp(2), dp(3));
            card.addView(s);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(9);
        parent.addView(card, lp);
        return card;
    }

    // ------------------------------------------------------------------ rows

    private abstract class Row {
        final View view;
        final String labelText;

        Row(LinearLayout parent, String label) {
            labelText = Loc.s(HapticsActivity.this, label);
            view = makeRowView(parent, label);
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
                        info.setChecked(((ToggleRow) Row.this).isOn());
                        info.setStateDescription(Loc.s(HapticsActivity.this,
                                ((ToggleRow) Row.this).isOn() ? "ON" : "OFF"));
                    } else if (Row.this instanceof IntensityRow) {
                        IntensityRow ir = (IntensityRow) Row.this;
                        info.setScrollable(true);
                        info.setStateDescription(levelLabel(ir.level()));
                        info.setRangeInfo(AccessibilityNodeInfo.RangeInfo.obtain(
                                AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT,
                                1, 3, ir.level()));
                        if (host.isEnabled()) {
                            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
                            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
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
                        if (Row.this instanceof IntensityRow && host.isEnabled()) {
                            ((IntensityRow) Row.this).step(1);
                            return true;
                        }
                    } else if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
                        if (Row.this instanceof IntensityRow && host.isEnabled()) {
                            ((IntensityRow) Row.this).step(-1);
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
        row.setPadding(dp(10), dp(6), dp(10), dp(6));
        row.setMinimumHeight(dp(46));
        row.setBackground(Ui.rounded(0x16FFFFFF, dp(12), 0x22FFFFFF, dp(1)));
        TextView name = text(label, 11f, TEXT, false);
        name.setPadding(dp(2), 0, dp(6), 0);
        row.addView(name, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        parent.addView(row, lp);
        return row;
    }

    private final class IntensityRow extends Row {
        private final SeekBar bar;
        private final TextView value;
        private final String key;
        private boolean dragging;

        IntensityRow(LinearLayout parent, String label, String key) {
            super(parent, label);
            this.key = key;
            LinearLayout row = (LinearLayout) view;
            bar = new SeekBar(HapticsActivity.this);
            bar.setMax(2);
            bar.setProgress(DEFAULT_LEVEL - 1);
            bar.setFocusable(false);
            bar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            bar.setSplitTrack(false);
            bar.setPadding(dp(9), 0, dp(9), 0);
            bar.setMinimumHeight(dp(40));
            bar.setEnabled(false);
            bar.setProgressTintList(android.content.res.ColorStateList.valueOf(accent));
            bar.setThumbTintList(android.content.res.ColorStateList.valueOf(accent));
            bar.setProgressBackgroundTintList(
                    android.content.res.ColorStateList.valueOf(0x33FFFFFF));
            row.addView(bar, new LinearLayout.LayoutParams(0, dp(44), 1f));
            value = text(levelLabel(DEFAULT_LEVEL), 9.5f, accent, true);
            value.setGravity(Gravity.END);
            value.setMinWidth(dp(72));
            row.addView(value);
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    int level = Math.max(1, Math.min(3, progress + 1));
                    value.setText(levelLabel(level));
                    updateAccessibility();
                    if (fromUser && !updating) {
                        onLevelChanged(level);
                    }
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {
                    dragging = true;
                }

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                    dragging = false;
                    flushWritesNow();
                }
            });
            updateAccessibility();
        }

        boolean isDragging() {
            return dragging;
        }

        int level() {
            return Math.max(1, Math.min(3, bar.getProgress() + 1));
        }

        void setLevel(int level) {
            int l = Math.max(1, Math.min(3, level));
            updating = true;
            bar.setProgress(l - 1);
            value.setText(levelLabel(l));
            updating = false;
            updateAccessibility();
        }

        void step(int dir) {
            if (!writable || !view.isEnabled()) return;
            int current = level();
            int next = Math.max(1, Math.min(3, current + dir));
            if (next == current) return;
            setLevel(next);
            onLevelChanged(next);
            Haptics.tick(view);
        }

        private void onLevelChanged(int level) {
            if (!writable || !view.isEnabled()) return;
            if (TOUCH_KEY.equals(key)) {
                prefs.setHapticsStrength(strengthForLevel(level));
            }
            queueWrite(key, level, false);
            updatePreviewsEnabled();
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
        boolean isSlider() {
            return true;
        }

        @Override
        boolean adjustStick(float x, long[] lastAt) {
            if (!writable || !view.isEnabled()) return false;
            return SliderStick.adjust(bar, x, lastAt, view);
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
            return labelText + " " + levelLabel(level());
        }

        @Override
        String accessibilityClass() {
            return "android.widget.SeekBar";
        }

        @Override
        void updateAccessibility() {
            view.setContentDescription(accessibilityText());
            view.setStateDescription(levelLabel(level()));
        }
    }

    private final class ToggleRow extends Row {
        private final TextView value;
        private final String key;
        private final boolean hapticMaster;
        private boolean on;

        ToggleRow(LinearLayout parent, String label, String key, boolean hapticMaster) {
            super(parent, label);
            this.key = key;
            this.hapticMaster = hapticMaster;
            LinearLayout row = (LinearLayout) view;
            value = text("ON", 9.5f, accent, true);
            value.setGravity(Gravity.END);
            value.setMinWidth(dp(52));
            row.addView(value);
            setOn(false);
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
            if (!writable || !view.isEnabled()) return;
            boolean next = !on;
            setOn(next);
            if (hapticMaster) {
                prefs.setHapticsEnabled(next);
            }
            queueWrite(key, next ? 1 : 0, true);
            updatePreviewsEnabled();
            Haptics.tick(view);
        }

        boolean isOn() {
            return on;
        }

        void setOn(boolean valueOn) {
            on = valueOn;
            value.setText(on ? "ON" : "OFF");
            value.setTextColor(on ? accent : MUTED);
            view.setSelected(on);
            updateAccessibility();
        }

        @Override
        CharSequence accessibilityText() {
            return labelText + " " + Loc.s(HapticsActivity.this, on ? "ON" : "OFF");
        }

        @Override
        String accessibilityClass() {
            return "android.widget.Switch";
        }

        @Override
        void updateAccessibility() {
            view.setContentDescription(accessibilityText());
            view.setStateDescription(Loc.s(HapticsActivity.this, on ? "ON" : "OFF"));
        }
    }

    private final class ActionRow extends Row {
        private final Runnable action;

        ActionRow(LinearLayout parent, String label, Runnable action) {
            super(parent, label);
            this.action = action;
            LinearLayout row = (LinearLayout) view;
            TextView go = text("RUN", 9.5f, accent, true);
            go.setGravity(Gravity.END);
            row.addView(go);
            updateAccessibility();
        }

        @Override
        void activate() {
            if (!writable || !view.isEnabled()) return;
            if (action != null) action.run();
        }

        @Override
        String accessibilityClass() {
            return "android.widget.Button";
        }
    }

    // ------------------------------------------------------------------ settings I/O

    private void refreshSettings() {
        if (destroyed || io == null) return;
        final int seq = ++readSeq;
        io.execute(new Runnable() {
            @Override
            public void run() {
                final SettingsData data = readSettingsOnIo();
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || seq != readSeq) return;
                        applyData(data);
                    }
                });
            }
        });
    }

    private SettingsData readSettingsOnIo() {
        migrateLegacyRingKey();
        SettingsData d = new SettingsData();
        d.touch = readLevel(TOUCH_KEY, DEFAULT_LEVEL);
        d.notify = readLevel(NOTIFY_KEY, DEFAULT_LEVEL);
        d.alarm = readLevel(ALARM_KEY, DEFAULT_LEVEL);
        String ringRaw = readRaw(RING_KEY);
        if (ringRaw == null || ringRaw.trim().isEmpty()
                || "null".equals(ringRaw.trim())) {
            ringRaw = readRaw(OLD_RING_KEY);
        }
        d.ring = parseLevel(ringRaw, DEFAULT_LEVEL);
        d.systemHapticOn = readEnabled(HAPTIC_ENABLED_KEY, true);
        d.ringOn = readEnabled(RING_ENABLED_KEY, true);
        d.available = PServer.available();
        d.rootFallback = PServer.isRootFallback();
        return d;
    }

    private void migrateLegacyRingKey() {
        String oldRaw = readRaw(OLD_RING_KEY);
        if (oldRaw == null || oldRaw.trim().isEmpty()
                || "null".equals(oldRaw.trim())) return;
        String newRaw = readRaw(RING_KEY);
        if (newRaw == null || newRaw.trim().isEmpty() || "null".equals(newRaw.trim())) {
            int oldLevel = parseLevel(oldRaw, DEFAULT_LEVEL);
            if (writeSystemSetting(RING_KEY, oldLevel)) {
                deleteSystemSetting(OLD_RING_KEY);
            }
        } else {
            deleteSystemSetting(OLD_RING_KEY);
        }
    }

    private void applyData(SettingsData d) {
        if (destroyed || d == null) return;
        dataLoaded = true;
        writable = d.available;

        if (!pendingWrites.containsKey(HAPTIC_ENABLED_KEY)
                && !inFlight.contains(HAPTIC_ENABLED_KEY)) {
            prefs.setHapticsEnabled(d.systemHapticOn);
            confirmed.put(HAPTIC_ENABLED_KEY, d.systemHapticOn ? 1 : 0);
            hapticSwitch.setOn(d.systemHapticOn);
        }
        if (!pendingWrites.containsKey(RING_ENABLED_KEY)
                && !inFlight.contains(RING_ENABLED_KEY)) {
            confirmed.put(RING_ENABLED_KEY, d.ringOn ? 1 : 0);
            ringSwitch.setOn(d.ringOn);
        }
        if (!pendingWrites.containsKey(TOUCH_KEY) && !inFlight.contains(TOUCH_KEY)
                && !touchRow.isDragging()) {
            prefs.setHapticsStrength(strengthForLevel(d.touch));
            confirmed.put(TOUCH_KEY, d.touch);
            touchRow.setLevel(d.touch);
        }
        if (!pendingWrites.containsKey(NOTIFY_KEY) && !inFlight.contains(NOTIFY_KEY)
                && !notifyRow.isDragging()) {
            confirmed.put(NOTIFY_KEY, d.notify);
            notifyRow.setLevel(d.notify);
        }
        if (!pendingWrites.containsKey(ALARM_KEY) && !inFlight.contains(ALARM_KEY)
                && !alarmRow.isDragging()) {
            confirmed.put(ALARM_KEY, d.alarm);
            alarmRow.setLevel(d.alarm);
        }
        if (!pendingWrites.containsKey(RING_KEY) && !inFlight.contains(RING_KEY)
                && !ringRow.isDragging()) {
            confirmed.put(RING_KEY, d.ring);
            ringRow.setLevel(d.ring);
        }

        setRowsEnabled(writable);
        if (writable) {
            updateStatus(true, d.rootFallback);
        } else {
            updateStatus(false, d.rootFallback);
        }
        updatePreviewsEnabled();
        if (rootView.getWidth() > 0) {
            nav.decorateFocusables();
            decorated = true;
        }
        maybeFocusInitial();
    }

    private String readRaw(String key) {
        try {
            return Settings.System.getString(appContext.getContentResolver(), key);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int parseLevel(String raw, int def) {
        if (raw == null) return def;
        String value = raw.trim();
        if (value.isEmpty() || "null".equals(value)) return def;
        try {
            int v = Integer.parseInt(value);
            return Math.max(1, Math.min(3, v));
        } catch (Throwable ignored) {
            return def;
        }
    }

    private int readLevel(String key, int def) {
        return parseLevel(readRaw(key), def);
    }

    private boolean readEnabled(String key, boolean def) {
        String raw = readRaw(key);
        if (raw == null) return def;
        String value = raw.trim();
        if (value.isEmpty() || "null".equals(value)) return def;
        if ("0".equals(value) || "false".equalsIgnoreCase(value)) return false;
        if ("1".equals(value) || "true".equalsIgnoreCase(value)) return true;
        try {
            return Integer.parseInt(value) != 0;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private void queueWrite(String key, int value, boolean immediate) {
        if (!writable) return;
        pendingWrites.put(key, value);
        handler.removeCallbacks(flushWritesTask);
        if (immediate) flushWritesNow();
        else handler.postDelayed(flushWritesTask, 140L);
    }

    private final Runnable flushWritesTask = new Runnable() {
        @Override
        public void run() {
            flushWritesNow();
        }
    };

    private void flushWritesNow() {
        handler.removeCallbacks(flushWritesTask);
        if (destroyed || pendingWrites.isEmpty() || io == null) return;
        final Map<String, Integer> batch = new LinkedHashMap<>(pendingWrites);
        pendingWrites.clear();
        for (String key : batch.keySet()) inFlight.add(key);
        io.execute(new Runnable() {
            @Override
            public void run() {
                final Map<String, Boolean> results = new LinkedHashMap<>();
                boolean failed = false;
                for (Map.Entry<String, Integer> e : batch.entrySet()) {
                    boolean ok = writeSystemSetting(e.getKey(), e.getValue());
                    results.put(e.getKey(), ok);
                    if (!ok) failed = true;
                }
                final boolean availableNow = failed ? PServer.available() : true;
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed) return;
                        boolean anyFailed = false;
                        for (Map.Entry<String, Integer> e : batch.entrySet()) {
                            String key = e.getKey();
                            int value = e.getValue();
                            boolean ok = Boolean.TRUE.equals(results.get(key));
                            inFlight.remove(key);
                            if (pendingWrites.containsKey(key)) continue;
                            if (ok) {
                                confirmed.put(key, value);
                            } else {
                                anyFailed = true;
                                revertKey(key, value);
                            }
                        }
                        if (anyFailed) {
                            if (!availableNow) {
                                writable = false;
                                setRowsEnabled(false);
                                updateStatus(false, PServer.isRootFallback());
                            }
                            toast("Could not save haptic setting");
                        }
                        updatePreviewsEnabled();
                    }
                });
            }
        });
    }

    private void revertKey(String key, int attempted) {
        Integer prevBox = confirmed.get(key);
        if (TOUCH_KEY.equals(key)) {
            int prev = prevBox != null ? prevBox : DEFAULT_LEVEL;
            if (touchRow.level() == attempted || pendingWrites.get(key) == null) {
                touchRow.setLevel(prev);
            }
            prefs.setHapticsStrength(strengthForLevel(prev));
        } else if (NOTIFY_KEY.equals(key)) {
            notifyRow.setLevel(prevBox != null ? prevBox : DEFAULT_LEVEL);
        } else if (ALARM_KEY.equals(key)) {
            alarmRow.setLevel(prevBox != null ? prevBox : DEFAULT_LEVEL);
        } else if (RING_KEY.equals(key)) {
            ringRow.setLevel(prevBox != null ? prevBox : DEFAULT_LEVEL);
        } else if (HAPTIC_ENABLED_KEY.equals(key)) {
            boolean prev = prevBox == null || prevBox != 0;
            hapticSwitch.setOn(prev);
            prefs.setHapticsEnabled(prev);
        } else if (RING_ENABLED_KEY.equals(key)) {
            ringSwitch.setOn(prevBox == null || prevBox != 0);
        }
    }

    private void resetStrength() {
        if (!writable) {
            toast("PServer unavailable");
            return;
        }
        flushWritesNow();
        final int seq = ++readSeq;
        if (io == null) return;
        io.execute(new Runnable() {
            @Override
            public void run() {
                boolean ok = true;
                String[] keys = {TOUCH_KEY, NOTIFY_KEY, ALARM_KEY, RING_KEY, OLD_RING_KEY};
                for (String key : keys) {
                    ok &= deleteSystemSetting(key);
                }
                final SettingsData data = readSettingsOnIo();
                final boolean resetOk = ok;
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed) return;
                        if (resetOk) {
                            prefs.setHapticsStrength(DEFAULT_STRENGTH);
                            prefs.setHapticsEnabled(data.systemHapticOn);
                        }
                        if (seq == readSeq) applyData(data);
                        toast(resetOk ? "Haptic strength reset"
                                : "Could not reset haptic strength");
                    }
                });
            }
        });
    }

    private boolean writeSystemSetting(String key, int value) {
        String marker = "__PAVO_VAL__";
        String cmd = "settings put system " + key + " " + value
                + " && printf '" + marker + "%s\\n' \"$(settings get system "
                + key + ")\"";
        String out = runPrivileged(cmd, 2500L);
        if (rcOk(out)) {
            String got = markerValue(out, marker);
            try {
                if (got != null && Integer.parseInt(got.trim()) == value) return true;
            } catch (Throwable ignored) {
            }
        }
        // Only works on builds that grant WRITE_SETTINGS, but harmless to try.
        try {
            Settings.System.putInt(appContext.getContentResolver(), key, value);
            return Settings.System.getInt(appContext.getContentResolver(), key,
                    Integer.MIN_VALUE) == value;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean deleteSystemSetting(String key) {
        String marker = "__PAVO_VAL__";
        String cmd = "settings delete system " + key
                + " && printf '" + marker + "%s\\n' \"$(settings get system "
                + key + ")\"";
        String out = runPrivileged(cmd, 2500L);
        if (!rcOk(out)) return false;
        String got = markerValue(out, marker);
        return got == null || got.isEmpty() || "null".equals(got);
    }

    private static String runPrivileged(String command, long timeoutMs) {
        if (command == null || command.isEmpty()) return null;
        if (!PerfTuner.Root.ensure()) return null;
        String script = command + "\n__rc=$?\necho __PAVO_RC__$__rc\n";
        try {
            return PServer.exec(script, timeoutMs);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean rcOk(String out) {
        if (out == null) return false;
        int idx = out.lastIndexOf("__PAVO_RC__");
        if (idx < 0) return false;
        int start = idx + "__PAVO_RC__".length();
        int end = out.indexOf('\n', start);
        String tail = (end < 0 ? out.substring(start)
                : out.substring(start, end)).trim();
        return "0".equals(tail);
    }

    private static String markerValue(String out, String marker) {
        if (out == null || marker == null) return null;
        int idx = out.lastIndexOf(marker);
        if (idx < 0) return null;
        int start = idx + marker.length();
        int end = out.indexOf('\n', start);
        return (end < 0 ? out.substring(start) : out.substring(start, end)).trim();
    }

    private void setRowsEnabled(boolean enabled) {
        for (Row row : rows) row.setEnabled(enabled);
    }

    private void updatePreviewsEnabled() {
        boolean on = hapticSwitch != null && hapticSwitch.isOn()
                && touchRow != null && strengthForLevel(touchRow.level()) > 0;
        for (TextView chip : previewChips) {
            chip.setEnabled(on);
            chip.setAlpha(on ? 1f : 0.4f);
        }
    }

    private void updateStatus(boolean connected, boolean rootFallback) {
        if (status == null) return;
        String text;
        if (connected) {
            text = rootFallback ? "ROOT CONNECTED" : "PSERVER CONNECTED";
        } else {
            text = rootFallback ? "ROOT UNAVAILABLE" : "PSERVER UNAVAILABLE";
        }
        status.setText(text);
        status.setTextColor(connected ? GREEN : AMBER);
        status.setContentDescription(Loc.s(this, text));
    }

    private static int strengthForLevel(int level) {
        if (level <= 1) return 35;
        if (level >= 3) return 100;
        return 70;
    }

    private String levelLabel(int level) {
        if (level <= 1) return Loc.s(this, "LOW");
        if (level >= 3) return Loc.s(this, "HIGH");
        return Loc.s(this, "MEDIUM");
    }

    // ------------------------------------------------------------------ input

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
                Row row = rowFor(focused);
                if (row != null) {
                    if (row.view.isEnabled()) row.activate();
                } else if (focused != null) {
                    focused.performClick();
                }
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (down) {
                ControllerNav.noteExternalDpad(event);
                int dir = code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1;
                View focused = getCurrentFocus();
                Row row = rowFor(focused);
                if (row != null) {
                    if (row.view.isEnabled()) {
                        if (row.isSlider()) {
                            long now = SystemClock.uptimeMillis();
                            if (!repeat || now - lastSliderKeyAt >= 55L) {
                                lastSliderKeyAt = now;
                                if (dir > 0) row.right();
                                else row.left();
                            }
                        } else if (!repeat) {
                            if (dir > 0) row.right();
                            else row.left();
                        }
                    }
                } else if (previewChips.contains(focused)) {
                    if (!repeat) movePreview(dir);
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
            moveVertical(code == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : -1);
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private Row rowFor(View v) {
        for (Row row : rows) if (row.view == v) return row;
        return null;
    }

    private void moveVertical(int delta) {
        View focused = getCurrentFocus();
        int index = focusIndex(focused);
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

    private int focusIndex(View focused) {
        if (focused == null) return -1;
        if (previewChips.contains(focused) && !previewChips.isEmpty()) {
            return verticalOrder.indexOf(previewChips.get(0));
        }
        return verticalOrder.indexOf(focused);
    }

    private void movePreview(int dir) {
        if (previewChips.isEmpty()) return;
        View focused = getCurrentFocus();
        int index = previewChips.indexOf(focused);
        if (index < 0) index = 0;
        int next = index;
        for (int i = 0; i < previewChips.size(); i++) {
            next = Math.max(0, Math.min(previewChips.size() - 1, next + dir));
            TextView candidate = previewChips.get(next);
            if (candidate.isEnabled()) {
                candidate.requestFocus();
                Haptics.tick(candidate);
                return;
            }
            if (next == 0 || next == previewChips.size() - 1) break;
        }
    }

    private void maybeFocusInitial() {
        if (initialFocus || destroyed || !dataLoaded) return;
        View target = null;
        for (View v : verticalOrder) {
            if (v == null || v == closeButton) continue;
            if (v.isEnabled() && v.getVisibility() == View.VISIBLE) {
                target = v;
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

    // ------------------------------------------------------------------ util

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

    private void toast(final String message) {
        LToast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private int dp(float value) {
        return Ui.dp(this, value);
    }
}
