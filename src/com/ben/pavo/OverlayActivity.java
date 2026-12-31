package com.ben.pavo;

import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.StateListDrawable;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/** Built-in app for the performance overlay and the floating (sideview) app drawer. */
public final class OverlayActivity extends PavoGlassActivity {

    private static final int TEXT = 0xF2FFFFFF;
    private static final int MUTED = 0xB8FFFFFF;
    private static final int GREEN = 0xFF69D98B;
    private static final int CARD_FILL = 0x12FFFFFF;
    private static final int CARD_BORDER = 0x22FFFFFF;
    private static final int CARD_RADIUS = 18;
    private static final int CARD_PADDING = 10;

    private static final String[] METRICS = {
            "CPU TEMP", "CPU CLOCK", "CPU LOAD", "GPU TEMP", "GPU CLOCK",
            "GPU LOAD", "FPS", "FPS GRAPH", "RAM", "BATTERY", "FAN"
    };

    private final List<TextView> metricChips = new ArrayList<>();
    private final List<TextView> refreshChips = new ArrayList<>();
    private final List<TextView> columnChips = new ArrayList<>();

    private Prefs prefs;
    private int accent;
    private TextView status;
    private TextView overlayChip;
    private TextView stripChip;
    private TextView handleChip;
    private TextView quickShortcutRow;
    private TextView quickComboRow;
    private TextView shortcutRow;
    private TextView recentsLongRow;
    private TextView recentsShortRow;
    private TextView recentsChip;
    private TextView perfShortcutRow;
    private TextView perfComboRow;
    private TextView drawerComboRow;
    private boolean suppress;
    private boolean compact;
    private boolean pendingOverlay;
    private long lastHaptic;
    private SharedPreferences.OnSharedPreferenceChangeListener prefListener;
    private final android.os.Handler handler = new android.os.Handler(
            android.os.Looper.getMainLooper());
    private final long[] lastScrollAt = {0L};
    private ControllerNav nav;
    private ControllerNav.RootLayout rootLayout;
    private boolean resumed;
    private ScrollView overlayPageScroll;
    private LinearLayout[] overlayGridRows;
    private int gridRowHeight;
    private final Runnable focusFirstRunnable = new Runnable() {
        @Override
        public void run() {
            if (!resumed || isFinishing() || isDestroyed() || nav == null) return;
            nav.decorateFocusables();
            if (getCurrentFocus() == null) nav.focusFirst();
        }
    };

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (nav != null && nav.dispatchGenericMotionEvent(event)) return true;
        if (SliderStick.isGamepad(event)
                && event.getActionMasked() == MotionEvent.ACTION_MOVE) {
            View focus = getCurrentFocus();
            float ry = StickScroll.rightY(event);
            if (StickScroll.active(ry)) {
                View target = StickScroll.scrollParent(focus);
                if (target != null) {
                    StickScroll.scroll(target, ry, lastScrollAt);
                    return true;
                }
            }
        }
        return super.dispatchGenericMotionEvent(event);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (PavoInputService.isSystemFallbackButton(this, event)) return true;
        if (nav != null && nav.dispatchKeyEvent(event)) return true;
        if (event.getAction() == KeyEvent.ACTION_DOWN
                && event.getRepeatCount() == 0
                && (event.getKeyCode() == KeyEvent.KEYCODE_BUTTON_B
                || event.getKeyCode() == KeyEvent.KEYCODE_BACK)) {
            finishAnimated();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private final Runnable visibilityPoll = new Runnable() {
        @Override
        public void run() {
            if (!resumed || isFinishing() || isDestroyed()) return;
            refreshState();
            handler.postDelayed(this, 900L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ThemeColors.initialize(this);
        accent = ThemeColors.accent();
        prefs = new Prefs(this);
        compact = Ui.layoutHeightDp(this) < 660;
        buildUi();
        nav = new ControllerNav(this, rootLayout);
        rootLayout.setNavigator(nav);
        nav.setInitialFocus(overlayChip);
        hideBars();
        refreshState();
    }

    @Override
    protected void onPause() {
        resumed = false;
        handler.removeCallbacks(visibilityPoll);
        handler.removeCallbacks(focusFirstRunnable);
        if (nav != null) nav.cancel();
        if (prefListener != null) {
            prefs.shared().unregisterOnSharedPreferenceChangeListener(prefListener);
            prefListener = null;
        }
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        hideBars();
        QuickPanelEdgeHandle.attach(this);
        // Keep the HUD off this configuration screen, but the status stays LIVE
        // because hiddenForBuiltinApp distinguishes this from a user-off overlay.
        hidePerformanceOverlay();
        // The overlay and drawer can also be toggled from the controller
        // shortcuts while this screen is open; follow the stored state.
        prefListener = new SharedPreferences.OnSharedPreferenceChangeListener() {
            @Override
            public void onSharedPreferenceChanged(SharedPreferences sp, String key) {
                if (key == null || !(key.startsWith("perf_") || key.startsWith("drawer_")
                        || key.startsWith("quick_") || key.startsWith("recents_"))) {
                    return;
                }
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (resumed && !isFinishing() && !isDestroyed()) refreshState();
                    }
                });
            }
        };
        prefs.shared().registerOnSharedPreferenceChangeListener(prefListener);
        handler.removeCallbacks(visibilityPoll);
        handler.postDelayed(visibilityPoll, 900L);
        handler.removeCallbacks(focusFirstRunnable);
        handler.postDelayed(focusFirstRunnable, 120L);
        if (pendingOverlay && Settings.canDrawOverlays(this)) {
            pendingOverlay = false;
            prefs.setPerfOverlay(true);
            PerfOverlayService.start(this);
        }
        refreshState();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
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

    // ------------------------------------------------------------------ shell

    private void buildUi() {
        ControllerNav.RootLayout root = new ControllerNav.RootLayout(this);
        rootLayout = root;
        GlassPanel card = new GlassPanel(this, null, accent, 0x4D0B0E14, 26, true);
        card.setClearGlass(true);
        card.setClearBodyAlpha(0);
        card.setSurfaceAlpha(prefs.builtinTransparency() / 100f);
        card.setPadding(dp(compact ? 14 : 16), dp(compact ? 5 : 6),
                dp(compact ? 14 : 16), dp(compact ? 4 : 6));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        cardLp.setMargins(dp(12), dp(8), dp(12), dp(8));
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
        dlp.topMargin = dp(2);
        column.addView(divider, dlp);

        ScrollView pageScroll = new ScrollView(this);
        pageScroll.setFillViewport(true);
        pageScroll.setVerticalScrollBarEnabled(false);
        pageScroll.setClipToPadding(false);
        pageScroll.setPadding(0, 0, 0, dp(18));
        LinearLayout.LayoutParams pageLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        pageLp.topMargin = dp(2);
        column.addView(pageScroll, pageLp);
        overlayPageScroll = pageScroll;

        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        pageScroll.addView(grid, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        overlayGridRows = new LinearLayout[3];
        for (int i = 0; i < 3; i++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBaselineAligned(false);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) rlp.topMargin = dp(4);
            grid.addView(row, rlp);
            overlayGridRows[i] = row;
        }
        buildOverlaySection(overlayGridRows[0]);
        buildMetricsSection(overlayGridRows[0]);
        buildQuickControlsSection(overlayGridRows[1]);
        buildDrawerSection(overlayGridRows[1]);
        buildShortcutsSection(overlayGridRows[2]);
        buildRecentsSection(overlayGridRows[2]);
        pageScroll.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b,
                    int ol, int ot, int or, int ob) {
                if (r - l != or - ol || b - t != ob - ot) fitOverlayGrid();
            }
        });
        pageScroll.post(new Runnable() {
            @Override public void run() { fitOverlayGrid(); }
        });
        setContentView(root);
    }

    /**
     * Lays the six cards out as an aligned grid: a row of three large cards
     * (overlay settings, metrics, quick controls) above a row of three
     * shortcut/style cards. Cards in a row share the tallest card's height, so
     * every edge lines up instead of the old staggered masonry.
     */
    private void reflowColumns(LinearLayout content, LinearLayout a,
                               LinearLayout b, LinearLayout c, int cols) {
        List<View> cards = new ArrayList<>();
        for (LinearLayout column : new LinearLayout[]{a, b, c}) {
            while (column.getChildCount() > 0) {
                cards.add(column.getChildAt(0));
                column.removeViewAt(0);
            }
        }
        if (cards.isEmpty()) return;

        // Build order: overlay, metrics, shortcuts, quick, drawer, drawer style.
        List<View> ordered = new ArrayList<>();
        int[] order = {0, 1, 3, 2, 6, 4, 5};
        for (int index : order) {
            if (index < cards.size()) ordered.add(cards.get(index));
        }

        content.removeAllViews();
        content.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(grid, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        content.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int columns = Math.max(1, Math.min(3, cols));
        int gap = dp(5);
        final List<LinearLayout> rows = new ArrayList<>();
        LinearLayout row = null;
        for (int i = 0; i < ordered.size(); i++) {
            if (i % columns == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setBaselineAligned(false);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                if (i > 0) rlp.topMargin = dp(compact ? 3 : 4);
                grid.addView(row, rlp);
                rows.add(row);
            }
            View card = ordered.get(i);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i % columns > 0) lp.leftMargin = gap;
            row.addView(card, lp);
        }

        // Keep each card at its natural height instead of stretching shorter
        // cards (such as METRICS) to the tallest card and spreading their rows.
    }

    /** Makes every card in a row as tall as the tallest card in that row. */
    private void equalizeRows(List<LinearLayout> rows, int columns, int gap) {
        int gridW = rows.isEmpty() || rows.get(0).getParent() == null
                ? 0 : ((View) rows.get(0).getParent()).getWidth();
        if (gridW <= 0) return;
        int cardW = Math.max(0, (gridW - (columns - 1) * gap) / columns);
        if (cardW <= 0) return;
        for (LinearLayout row : rows) {
            int tallest = 0;
            for (int i = 0; i < row.getChildCount(); i++) {
                View card = row.getChildAt(i);
                card.measure(View.MeasureSpec.makeMeasureSpec(cardW,
                                View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                tallest = Math.max(tallest, card.getMeasuredHeight());
            }
            for (int i = 0; i < row.getChildCount(); i++) {
                View card = row.getChildAt(i);
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) card.getLayoutParams();
                if (lp.height != tallest) {
                    lp.height = tallest;
                    card.setLayoutParams(lp);
                }
                if (card instanceof LinearLayout) {
                    stripSpacers((LinearLayout) card);
                    distributeVertically((LinearLayout) card);
                }
            }
        }
    }

    private void stripSpacers(LinearLayout card) {
        for (int i = card.getChildCount() - 1; i >= 0; i--) {
            View child = card.getChildAt(i);
            if (child != null && child.getTag() == DISTRIBUTE_SPACER) {
                card.removeViewAt(i);
            }
        }
    }

    private static final Object DISTRIBUTE_SPACER = new Object();

    /** Space-between inside a card: children keep their size, gaps share the rest. */
    private void distributeVertically(LinearLayout card) {
        int count = card.getChildCount();
        if (count < 2) return;
        for (int i = count - 1; i >= 1; i--) {
            View spacer = new View(this);
            spacer.setTag(DISTRIBUTE_SPACER);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            card.addView(spacer, i, lp);
        }
    }

    private View wrapScroll(LinearLayout column) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.addView(column, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    /** Keep the six cards in a symmetrical equal-width, equal-height 2×3 grid. */
    private void fitOverlayGrid() {
        if (overlayPageScroll == null || overlayGridRows == null) return;
        int width = overlayPageScroll.getWidth() - overlayPageScroll.getPaddingLeft()
                - overlayPageScroll.getPaddingRight();
        int avail = overlayPageScroll.getHeight() - overlayPageScroll.getPaddingTop()
                - overlayPageScroll.getPaddingBottom();
        if (width <= 0 || avail <= 0) return;
        int colGap = dp(5);
        int rowGap = dp(4);
        int cardW = (width - colGap) / 2;
        if (cardW <= 0) return;
        int maxNatural = 0;
        for (LinearLayout row : overlayGridRows) {
            for (int i = 0; i < row.getChildCount(); i++) {
                View card = row.getChildAt(i);
                card.measure(View.MeasureSpec.makeMeasureSpec(cardW,
                                View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0,
                                View.MeasureSpec.UNSPECIFIED));
                maxNatural = Math.max(maxNatural, card.getMeasuredHeight());
            }
        }
        int target = Math.max(maxNatural, (avail - rowGap * 2) / 3);
        if (target == gridRowHeight) return;
        gridRowHeight = target;
        for (int i = 0; i < overlayGridRows.length; i++) {
            LinearLayout row = overlayGridRows[i];
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) row.getLayoutParams();
            lp.height = target;
            lp.topMargin = i == 0 ? 0 : rowGap;
            row.setLayoutParams(lp);
        }
    }

    private View buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView title = text("OVERLAY & DRAWER", compact ? 14f : 16.5f, TEXT, false);
        title.setTypeface(Fonts.display());
        title.setLetterSpacing(0.04f);
        if (compact) title.setPadding(0, 0, 0, 0);
        titles.addView(title);
        TextView subtitle = text(String.format(Loc.s(this, "%s  ·  LIVE OVERLAY"),
                DeviceProfile.get(this).name.toUpperCase()), compact ? 9f : 10f, MUTED, false);
        subtitle.setPadding(0, dp(3), 0, 0);
        titles.addView(subtitle);
        header.addView(titles, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        status = text("OFF", compact ? 9.5f : 11f, MUTED, true);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(10), dp(4), dp(10), dp(4));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.rightMargin = dp(10);
        header.addView(status, slp);

        TextView close = text("×", 25f, 0xE6FFFFFF, false);
        close.setGravity(Gravity.CENTER);
        close.setIncludeFontPadding(false);
        close.setMinWidth(dp(40));
        close.setMinHeight(dp(40));
        close.setPadding(dp(4), 0, dp(4), 0);
        close.setContentDescription("Close");
        attachFocus(close);
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                finishAnimated();
            }
        });
        header.addView(close, new LinearLayout.LayoutParams(dp(40), dp(40)));
        return header;
    }

    private LinearLayout sectionBox(String title, String hint) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int cp = Ui.widthDp(this) < 700 ? 9 : CARD_PADDING;
        int vp = 1;
        box.setPadding(dp(cp), dp(vp), dp(cp), dp(vp));
        box.setBackground(Ui.rounded(CARD_FILL, dp(CARD_RADIUS), CARD_BORDER, dp(1)));

        TextView t = text(title, compact ? 9f : 9.5f, accent, true);
        t.setLetterSpacing(0.1f);
        t.setSingleLine(true);
        t.setPadding(dp(2), 0, dp(2), 0);
        box.addView(t);
        return box;
    }

    private LinearLayout section(LinearLayout parent, String title, String hint) {
        LinearLayout box = sectionBox(title, hint);
        LinearLayout.LayoutParams lp;
        if (parent.getOrientation() == LinearLayout.HORIZONTAL) {
            lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            if (parent.getChildCount() > 0) lp.leftMargin = dp(5);
        } else {
            lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(3);
        }
        parent.addView(box, lp);
        return box;
    }

    /** Card that owns an equal share of its column, so every card lines up. */
    private LinearLayout sectionWeighted(LinearLayout parent, String title, String hint) {
        return sectionWeighted(parent, title, hint, 1f);
    }

    private LinearLayout sectionWeighted(LinearLayout parent, String title, String hint,
                                         float weight) {
        LinearLayout box = sectionBox(title, hint);
        LinearLayout.LayoutParams lp;
        if (parent.getOrientation() == LinearLayout.HORIZONTAL) {
            lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            if (parent.getChildCount() > 0) lp.leftMargin = dp(5);
        } else {
            lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(3);
        }
        parent.addView(box, lp);
        return box;
    }

    private LinearLayout.LayoutParams wrapParams() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout horizontalGroup() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP);
        return row;
    }

    private LinearLayout verticalGroup() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        return col;
    }

    private void addColumn(LinearLayout parent, LinearLayout child, float weight, int leftMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        if (leftMarginDp > 0) lp.leftMargin = dp(leftMarginDp);
        parent.addView(child, lp);
    }

    // ------------------------------------------------------------- overlay UI

    private void buildOverlaySection(LinearLayout parent) {
        LinearLayout box = sectionWeighted(parent, "PERFORMANCE OVERLAY",
                "Pinch to resize, long-press for the menu.");
        LinearLayout top = horizontalGroup();
        box.addView(top, wrapParams());
        LinearLayout left = verticalGroup();
        LinearLayout right = verticalGroup();
        addColumn(top, left, 1f, 0);
        addColumn(top, right, 1f, 7);

        overlayChip = toggle(left, "SHOW OVERLAY", prefs.perfOverlay(),
                new Toggle() {
                    @Override
                    public void onChanged(boolean value) {
                        setOverlayEnabled(value);
                    }
                });
        slider(left, "Opacity", 25, 100, prefs.perfOverlayAlpha(), "%",
                new IntValue() {
                    @Override
                    public void onValue(int value) {
                        prefs.setPerfOverlayAlpha(value);
                        PerfOverlayService.refreshIfRunning();
                    }
                });

        slider(right, Loc.s(this, "Size"), 55, 180,
                Math.round(prefs.perfOverlayScale() * 100f), "%",
                new IntValue() {
                    @Override
                    public void onValue(int value) {
                        prefs.setPerfOverlayScale(value / 100f);
                        PerfOverlayService.setOverlayScale(value / 100f);
                    }
                });
        stripChip = toggle(right, Loc.s(this, "STRIP MODE"), prefs.perfOverlayHorizontal(),
                new Toggle() {
                    @Override
                    public void onChanged(boolean value) {
                        prefs.setPerfOverlayHorizontal(value);
                        PerfOverlayService.refreshIfRunning();
                        refreshState();
                    }
                });

        LinearLayout refreshRow = new LinearLayout(this);
        refreshRow.setOrientation(LinearLayout.HORIZONTAL);
        refreshRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(4);
        box.addView(refreshRow, rlp);
        TextView refreshLabel = text("UPDATE RATE", 8.5f, MUTED, true);
        refreshLabel.setLetterSpacing(0.08f);
        refreshLabel.setPadding(dp(2), 0, dp(4), 0);
        refreshRow.addView(refreshLabel);
        int[] rates = {250, 500, 1000, 2000, 5000};
        for (int i = 0; i < rates.length; i++) {
            final int ms = rates[i];
            TextView chip = modeChip(rates[i] < 1000 ? rates[i] / 1000f + "s"
                    : rates[i] / 1000 + "s");
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f);
            chip.setMinHeight(dp(26));
            chip.setPadding(dp(1), dp(1), dp(1), dp(1));
            refreshChips.add(chip);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    haptic(v);
                    prefs.setPerfRefreshMs(ms);
                    PerfOverlayService.refreshIfRunning();
                    refreshState();
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.leftMargin = i == 0 ? dp(2) : dp(2);
            refreshRow.addView(chip, lp);
        }
    }

    private void buildShortcutsSection(LinearLayout parent) {
        LinearLayout shortcuts = sectionWeighted(parent, Loc.s(this, "PERFORMANCE OVERLAY SHORTCUTS"), null);

        perfShortcutRow = text("", 10f, TEXT, false);
        perfShortcutRow.setSingleLine(true);
        perfShortcutRow.setGravity(Gravity.CENTER_VERTICAL);
        perfShortcutRow.setMinHeight(dp(26));
        perfShortcutRow.setPadding(dp(8), dp(2), dp(8), dp(2));
        perfShortcutRow.setBackground(Ui.rounded(0x18FFFFFF, dp(11), 0x22FFFFFF, dp(1)));
        attachFocus(perfShortcutRow);
        perfShortcutRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (PavoInputService.beginKeyCapture(OverlayActivity.this)) {
                    LToast.makeText(OverlayActivity.this,
                            "Press a controller button for the overlay",
                            android.widget.Toast.LENGTH_LONG).show();
                    v.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            refreshState();
                        }
                    }, 4200L);
                } else {
                    LToast.makeText(OverlayActivity.this,
                            "Controller service unavailable. Check PServer or accessibility.",
                            android.widget.Toast.LENGTH_LONG).show();
                }
            }
        });
        LinearLayout.LayoutParams pslp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pslp.topMargin = dp(3);
        shortcuts.addView(perfShortcutRow, pslp);

        perfComboRow = comboRow(shortcuts, true);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        shortcuts.addView(new View(this), clp);
        clearRow(shortcuts, true);
    }

    private void buildRecentsSection(LinearLayout parent) {
        LinearLayout box = sectionWeighted(parent, Loc.s(this, "RECENTS"),
                "Bottom app switcher sheet.");
        LinearLayout cols = horizontalGroup();
        box.addView(cols, wrapParams());
        LinearLayout left = verticalGroup();
        LinearLayout right = verticalGroup();
        addColumn(cols, left, 1f, 0);
        addColumn(cols, right, 1f, 7);

        recentsChip = toggle(left, "SHOW RECENTS", prefs.recentsOverlayEnabled(),
                new Toggle() {
                    @Override
                    public void onChanged(boolean value) {
                        prefs.setRecentsOverlayEnabled(value);
                        if (!value) PavoA11yService.hideRecents();
                        refreshState();
                    }
                });

        slider(left, "Size", 60, 170, prefs.recentsHeightPercent(), "%",
                new IntValue() {
                    @Override
                    public void onValue(int value) {
                        prefs.setRecentsHeightPercent(value);
                    }
                });

        recentsLongRow = recentsCaptureRow(right, true);
        recentsShortRow = recentsCaptureRow(right, false);

        LinearLayout clearRow = new LinearLayout(this);
        clearRow.setOrientation(LinearLayout.HORIZONTAL);
        clearRow.setPadding(dp(2), dp(1), 0, 0);
        TextView clearHold = text("CLEAR HOLD", 9f, 0xCCFFFFFF, true);
        clearHold.setGravity(Gravity.CENTER);
        clearHold.setMinHeight(dp(20));
        clearHold.setContentDescription("CLEAR HOLD");
        clearHold.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                prefs.setRecentsLongRaw("");
                refreshState();
            }
        });
        clearRow.addView(clearHold, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView clearTap = text("CLEAR TAP", 9f, 0xCCFFFFFF, true);
        clearTap.setGravity(Gravity.CENTER);
        clearTap.setMinHeight(dp(20));
        clearTap.setContentDescription("CLEAR TAP");
        clearTap.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                prefs.setRecentsShortRaw("");
                refreshState();
            }
        });
        clearRow.addView(clearTap);
        box.addView(clearRow);
    }

    /** "Hold" and "tap" bindings for the recents sheet. */
    private TextView recentsCaptureRow(LinearLayout box, final boolean hold) {
        TextView row = text("", 10f, TEXT, false);
        row.setSingleLine(true);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinHeight(dp(24));
        row.setPadding(dp(8), dp(2), dp(8), dp(2));
        row.setBackground(Ui.rounded(0x18FFFFFF, dp(11), 0x22FFFFFF, dp(1)));
        attachFocus(row);
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean started = hold
                        ? PavoInputService.beginRecentsLongCapture(OverlayActivity.this)
                        : PavoInputService.beginRecentsShortCapture(OverlayActivity.this);
                if (started) {
                    LToast.makeText(OverlayActivity.this,
                            hold ? "Press a controller button to hold for recents"
                                 : "Press a controller button to tap for recents",
                            android.widget.Toast.LENGTH_LONG).show();
                    v.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            refreshState();
                        }
                    }, 4200L);
                } else {
                    LToast.makeText(OverlayActivity.this,
                            "Controller service unavailable. Check PServer or accessibility.",
                            android.widget.Toast.LENGTH_LONG).show();
                }
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(3);
        box.addView(row, lp);
        return row;
    }

    private void buildMetricsSection(LinearLayout parent) {
        LinearLayout box = sectionWeighted(parent, "METRICS", null, 0.6f);
        LinearLayout row = null;
        for (int i = 0; i < METRICS.length; i++) {
            if (i % 3 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.topMargin = i == 0 ? 0 : dp(2);
                box.addView(row, rlp);
            }
            final int index = i;
            TextView chip = modeChip(METRICS[i]);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, compact ? 8f : 8.5f);
            chip.setMinHeight(dp(23));
            chip.setPadding(dp(2), dp(1), dp(2), dp(1));
            metricChips.add(chip);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    haptic(v);
                    setMetric(index, !isMetric(index));
                    refreshState();
                    PerfOverlayService.refreshIfRunning();
                }
            });
            boolean lastPair = i >= METRICS.length - 2;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, lastPair ? 1.5f : 1f);
            lp.leftMargin = (i % 3 != 0) ? dp(3) : 0;
            row.addView(chip, lp);
        }
    }

    /** Right-edge grab handle: size, opacity and visibility. */
    private void buildQuickControlsSection(LinearLayout parent) {
        LinearLayout box = sectionWeighted(parent, "QUICK CONTROLS", null, 1.4f);
        LinearLayout cols = horizontalGroup();
        box.addView(cols, wrapParams());
        LinearLayout left = verticalGroup();
        LinearLayout right = verticalGroup();
        addColumn(cols, left, 1.08f, 0);
        addColumn(cols, right, 1f, 7);

        handleChip = toggle(left, "SHOW HANDLE", prefs.quickHandleVisible(),
                new Toggle() {
                    @Override
                    public void onChanged(boolean value) {
                        prefs.setQuickHandleVisible(value);
                        QuickPanelEdgeHandle.refresh();
                        refreshState();
                    }
                });
        LinearLayout handleSizes = new LinearLayout(this);
        handleSizes.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout widthCol = verticalGroup();
        LinearLayout heightCol = verticalGroup();
        slider(widthCol, "Width", 2, 16, prefs.quickHandleWidth(), "dp",
                new IntValue() {
                    @Override
                    public void onValue(int value) {
                        prefs.setQuickHandleWidth(value);
                        QuickPanelEdgeHandle.refresh();
                    }
                });
        slider(heightCol, "Height", 40, 400, prefs.quickHandleHeight(), "dp",
                new IntValue() {
                    @Override
                    public void onValue(int value) {
                        prefs.setQuickHandleHeight(value);
                        QuickPanelEdgeHandle.refresh();
                    }
                });
        handleSizes.addView(widthCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams heightColLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        heightColLp.leftMargin = dp(6);
        handleSizes.addView(heightCol, heightColLp);
        left.addView(handleSizes);
        slider(left, "Opacity", 10, 100, prefs.quickHandleAlpha(), "%",
                new IntValue() {
                    @Override
                    public void onValue(int value) {
                        prefs.setQuickHandleAlpha(value);
                        QuickPanelEdgeHandle.refresh();
                    }
                });

        right.setPadding(0, dp(3), 0, 0);
        quickShortcutRow = shortcutRow(right, "begin quick");
        quickShortcutRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (PavoInputService.beginQuickKeyCapture(OverlayActivity.this)) {
                    LToast.makeText(OverlayActivity.this,
                            "Press a controller button for quick controls",
                            android.widget.Toast.LENGTH_LONG).show();
                    v.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            refreshState();
                        }
                    }, 4200L);
                } else {
                    LToast.makeText(OverlayActivity.this,
                            "Controller service unavailable. Check PServer or accessibility.",
                            android.widget.Toast.LENGTH_LONG).show();
                }
            }
        });

        quickComboRow = shortcutRow(right, "begin combo");
        quickComboRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (PavoInputService.beginQuickComboCapture(OverlayActivity.this)) {
                    LToast.makeText(OverlayActivity.this,
                            "Press two controller buttons for quick controls",
                            android.widget.Toast.LENGTH_LONG).show();
                    v.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            refreshState();
                        }
                    }, 4200L);
                } else {
                    LToast.makeText(OverlayActivity.this,
                            "Controller service unavailable. Check PServer or accessibility.",
                            android.widget.Toast.LENGTH_LONG).show();
                }
            }
        });

        LinearLayout clear = new LinearLayout(this);
        clear.setOrientation(LinearLayout.HORIZONTAL);
        clear.setPadding(dp(2), dp(2), 0, 0);
        TextView clearKey = text("CLEAR SHORTCUT", 9f, 0xCCFFFFFF, true);
        clearKey.setGravity(Gravity.CENTER);
        clearKey.setMinHeight(dp(20));
        clearKey.setContentDescription("CLEAR SHORTCUT");
        clearKey.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                prefs.setQuickControllerRaw("");
                refreshState();
            }
        });
        clear.addView(clearKey, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView clearCombo = text("CLEAR COMBO", 9f, 0xCCFFFFFF, true);
        clearCombo.setGravity(Gravity.CENTER);
        clearCombo.setMinHeight(dp(20));
        clearCombo.setContentDescription("CLEAR COMBO");
        clearCombo.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                prefs.setQuickCombo("");
                refreshState();
            }
        });
        clear.addView(clearCombo);
        right.addView(clear);
    }

    /** Empty tappable row used by the quick-controls shortcut fields. */
    private TextView shortcutRow(LinearLayout parent, String tag) {
        TextView row = text("", 10f, TEXT, false);
        row.setSingleLine(true);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinHeight(dp(24));
        row.setEllipsize(TextUtils.TruncateAt.END);
        row.setPadding(dp(8), dp(2), dp(8), dp(2));
        row.setBackground(Ui.rounded(0x18FFFFFF, dp(11), 0x22FFFFFF, dp(1)));
        attachFocus(row);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(3);
        parent.addView(row, lp);
        return row;
    }

    // -------------------------------------------------------------- drawer UI

    private void buildDrawerSection(LinearLayout parent) {
        LinearLayout box = sectionWeighted(parent, Loc.s(this, "SIDEVIEW DRAWER"),
                "Floating app drawer above any app.");
        LinearLayout cols = horizontalGroup();
        box.addView(cols, wrapParams());
        LinearLayout left = verticalGroup();
        LinearLayout right = verticalGroup();
        addColumn(cols, left, 1.02f, 0);
        addColumn(cols, right, 1f, 7);

        action(left, "OPEN DRAWER", new Runnable() {
            @Override
            public void run() {
                PavoInputService.toggleFloatingDrawerFromShortcut(OverlayActivity.this);
            }
        });

        shortcutRow = text("", 10f, TEXT, false);
        shortcutRow.setSingleLine(true);
        shortcutRow.setGravity(Gravity.CENTER_VERTICAL);
        shortcutRow.setMinHeight(dp(26));
        shortcutRow.setEllipsize(TextUtils.TruncateAt.END);
        shortcutRow.setPadding(dp(8), dp(2), dp(8), dp(2));
        shortcutRow.setBackground(Ui.rounded(0x18FFFFFF, dp(11), 0x22FFFFFF, dp(1)));
        attachFocus(shortcutRow);
        shortcutRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (PavoInputService.beginDrawerKeyCapture(OverlayActivity.this)) {
                    LToast.makeText(OverlayActivity.this,
                            "Press a controller button for the app drawer",
                            android.widget.Toast.LENGTH_LONG).show();
                } else {
                    LToast.makeText(OverlayActivity.this,
                            "Controller service unavailable. Check PServer or accessibility.",
                            android.widget.Toast.LENGTH_LONG).show();
                }
            }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(2);
        left.addView(shortcutRow, slp);

        drawerComboRow = comboRow(left, false);
        clearRow(left, false);

        TextView colLabel = text("COLUMNS", 8.5f, MUTED, true);
        colLabel.setLetterSpacing(0.08f);
        colLabel.setPadding(dp(2), 0, 0, 0);
        right.addView(colLabel);
        LinearLayout colRow = new LinearLayout(this);
        colRow.setOrientation(LinearLayout.HORIZONTAL);
        colRow.setPadding(0, dp(1), 0, 0);
        right.addView(colRow);
        for (int i = 0; i < 2; i++) {
            final int columns = i + 1;
            TextView chip = modeChip(columns == 1 ? "1 COLUMN" : "2 COLUMNS");
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f);
            chip.setMinHeight(dp(25));
            chip.setPadding(dp(2), dp(1), dp(2), dp(1));
            columnChips.add(chip);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    haptic(v);
                    prefs.setDrawerOverlayColumns(columns);
                    refreshState();
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.leftMargin = i == 0 ? 0 : dp(4);
            colRow.addView(chip, lp);
        }

        slider(right, "Drawer opacity", 20, 100, prefs.drawerOverlayAlpha(), "%",
                new IntValue() {
                    @Override
                    public void onValue(int value) {
                        prefs.setDrawerOverlayAlpha(value);
                    }
                });
        slider(right, "Icon size", 34, 76, prefs.drawerOverlayIconDp(), " dp",
                new IntValue() {
                    @Override
                    public void onValue(int value) {
                        prefs.setDrawerOverlayIconDp(value);
                    }
                });
    }

    // ------------------------------------------------------------------ state

    private void refreshState() {
        boolean panelShown = prefs.perfOverlay() && PerfOverlayService.showsPanel();
        if (overlayChip != null) {
            setChipSelected(overlayChip, panelShown);
        }
        if (handleChip != null) {
            setChipSelected(handleChip, prefs.quickHandleVisible());
        }
        for (int i = 0; i < metricChips.size(); i++) {
            setChipSelected(metricChips.get(i), isMetric(i));
        }
        if (stripChip != null) {
            setChipSelected(stripChip, prefs.perfOverlayHorizontal());
        }
        int refresh = prefs.perfRefreshMs();
        for (int i = 0; i < refreshChips.size(); i++) {
            int[] rates = {250, 500, 1000, 2000, 5000};
            setChipSelected(refreshChips.get(i), rates[i] == refresh);
        }
        int columns = prefs.drawerOverlayColumns();
        for (int i = 0; i < columnChips.size(); i++) {
            setChipSelected(columnChips.get(i), columns == i + 1);
        }
        if (shortcutRow != null) {
            String mapped = controllerShortcut(
                    PavoA11yService.drawerControllerLabel(prefs));
            shortcutRow.setText(String.format(
                    Loc.s(this, "Shortcut: %s  ·  tap to map"), mapped));
            shortcutRow.setContentDescription(shortcutRow.getText());
        }
        if (recentsChip != null) {
            setChipSelected(recentsChip, prefs.recentsOverlayEnabled());
        }
        if (recentsLongRow != null) {
            String mapped = controllerShortcut(PavoA11yService.recentsLongLabel(prefs));
            recentsLongRow.setText(String.format(
                    Loc.s(this, "Hold: %s  ·  tap to map"), mapped));
            recentsLongRow.setContentDescription(recentsLongRow.getText());
        }
        if (recentsShortRow != null) {
            String mapped = controllerShortcut(PavoA11yService.recentsShortLabel(prefs));
            recentsShortRow.setText(String.format(
                    Loc.s(this, "Tap: %s  ·  tap to map"), mapped));
            recentsShortRow.setContentDescription(recentsShortRow.getText());
        }
        if (perfShortcutRow != null) {
            String mapped = controllerShortcut(
                    PavoA11yService.controllerLabel(prefs));
            perfShortcutRow.setText(String.format(
                    Loc.s(this, "Shortcut: %s  ·  tap to map"), mapped));
            perfShortcutRow.setContentDescription(perfShortcutRow.getText());
        }
        if (quickShortcutRow != null) {
            String mapped = controllerShortcut(
                    PavoA11yService.quickControllerLabel(prefs));
            quickShortcutRow.setText(String.format(
                    Loc.s(this, "Shortcut: %s  ·  tap to map"), mapped));
            quickShortcutRow.setContentDescription(quickShortcutRow.getText());
        }
        if (quickComboRow != null) {
            quickComboRow.setText(comboLabel(prefs.quickCombo()));
            quickComboRow.setContentDescription(quickComboRow.getText());
        }
        if (perfComboRow != null) {
            perfComboRow.setText(comboLabel(prefs.perfCombo()));
            perfComboRow.setContentDescription(perfComboRow.getText());
        }
        if (drawerComboRow != null) {
            drawerComboRow.setText(comboLabel(prefs.drawerCombo()));
            drawerComboRow.setContentDescription(drawerComboRow.getText());
        }
        if (status != null) {
            boolean on = panelShown;
            status.setText(on ? "LIVE" : "OFF");
            status.setTextColor(on ? GREEN : MUTED);
            status.setBackground(Ui.rounded(on ? 0x1816C784 : 0x18FFFFFF, dp(12),
                    on ? 0x4469D98B : 0x33FFFFFF, dp(1)));
            status.setContentDescription(status.getText());
        }
    }

    private void setOverlayEnabled(boolean on) {
        if (!on) {
            prefs.setPerfOverlay(false);
            PerfOverlayService.stop(this);
        } else if (prefs.perfOverlay() && !PerfOverlayService.isPanelVisible()) {
            // Service is alive but the shortcut hid the panel: bring it back.
            PerfOverlayService.toggleOverlayFromShortcut(this);
        } else {
            if (!Settings.canDrawOverlays(this)) {
                pendingOverlay = true;
                LToast.makeText(this, "Allow Pavo to display over other apps",
                        android.widget.Toast.LENGTH_LONG).show();
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + getPackageName())));
                } catch (Throwable ignored) {
                }
                refreshState();
                return;
            }
            prefs.setPerfOverlay(true);
            PerfOverlayService.start(this);
        }
        refreshState();
    }

    // ------------------------------------------------------------------ prefs

    private boolean isMetric(int i) {
        switch (i) {
            case 0: return prefs.perfCpuTemp();
            case 1: return prefs.perfCpuClock();
            case 2: return prefs.perfCpuUsage();
            case 3: return prefs.perfGpuTemp();
            case 4: return prefs.perfGpuClock();
            case 5: return prefs.perfGpuUsage();
            case 6: return prefs.perfFps();
            case 7: return prefs.perfFpsGraph();
            case 8: return prefs.perfRam();
            case 9: return prefs.perfBattery();
            case 10: return prefs.perfFan();
            default: return prefs.perfOverlayHorizontal();
        }
    }

    private void setMetric(int i, boolean on) {
        switch (i) {
            case 0: prefs.setPerfCpuTemp(on); break;
            case 1: prefs.setPerfCpuClock(on); break;
            case 2: prefs.setPerfCpuUsage(on); break;
            case 3: prefs.setPerfGpuTemp(on); break;
            case 4: prefs.setPerfGpuClock(on); break;
            case 5: prefs.setPerfGpuUsage(on); break;
            case 6: prefs.setPerfFps(on); break;
            case 7: prefs.setPerfFpsGraph(on); break;
            case 8: prefs.setPerfRam(on); break;
            case 9: prefs.setPerfBattery(on); break;
            case 10: prefs.setPerfFan(on); break;
            default: prefs.setPerfOverlayHorizontal(on); break;
        }
    }

    private TextView comboRow(LinearLayout parent, final boolean overlay) {
        TextView row = text("", 10f, TEXT, false);
        row.setSingleLine(true);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinHeight(dp(24));
        row.setEllipsize(TextUtils.TruncateAt.END);
        row.setPadding(dp(8), dp(2), dp(8), dp(2));
        row.setBackground(Ui.rounded(0x18FFFFFF, dp(11), 0x22FFFFFF, dp(1)));
        attachFocus(row);
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean ok = overlay
                        ? PavoInputService.beginOverlayComboCapture(OverlayActivity.this)
                        : PavoInputService.beginDrawerComboCapture(OverlayActivity.this);
                if (!ok) {
                    LToast.makeText(OverlayActivity.this,
                            "Controller service unavailable. Check PServer/root.",
                            android.widget.Toast.LENGTH_LONG).show();
                    return;
                }
                v.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        refreshState();
                    }
                }, 4200L);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(3);
        parent.addView(row, lp);
        return row;
    }

    /** Both clear actions on one line so the card stays inside its row. */
    private void clearRow(LinearLayout parent, final boolean overlay) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(2), dp(1), 0, 0);

        TextView shortcut = text("CLEAR SHORTCUT", 9f, 0xCCFFFFFF, true);
        shortcut.setGravity(Gravity.CENTER);
        shortcut.setMinHeight(dp(20));
        shortcut.setContentDescription("CLEAR SHORTCUT");
        shortcut.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (overlay) prefs.setPerfControllerRaw("");
                else prefs.setDrawerControllerRaw("");
                refreshState();
            }
        });
        row.addView(shortcut, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView combo = text("CLEAR COMBO", 9f, 0xCCFFFFFF, true);
        combo.setGravity(Gravity.CENTER);
        combo.setMinHeight(dp(20));
        combo.setContentDescription("CLEAR COMBO");
        combo.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (overlay) prefs.setPerfCombo("");
                else prefs.setDrawerCombo("");
                refreshState();
            }
        });
        row.addView(combo);
        parent.addView(row);
    }

    /** Translate a controller label, keeping the catalogue's " (default)" suffix. */
    private String controllerShortcut(String label) {
        if (label == null) return "";
        String suffix = "";
        String defaultSuffix = " (default)";
        if (label.endsWith(defaultSuffix)) {
            label = label.substring(0, label.length() - defaultSuffix.length());
            suffix = Loc.s(this, defaultSuffix);
        }
        return Loc.s(this, label) + suffix;
    }

    private String comboLabel(String combo) {
        if (combo == null || combo.isEmpty()) {
            return Loc.s(this, "Combo: not set  ·  tap to set");
        }
        String pretty = combo.replace("+", " + ")
                .replace("BTN_", "")
                .replace("KEY_", "");
        return String.format(Loc.s(this, "Combo: %s  ·  tap to change"), pretty);
    }

    // --------------------------------------------------------------- widgets

    private interface Toggle {
        void onChanged(boolean value);
    }

    private interface IntValue {
        void onValue(int value);
    }

    private TextView toggle(LinearLayout parent, String label, boolean on,
                            final Toggle callback) {
        final TextView chip = text(label, compact ? 9.5f : 10.5f, TEXT, true);
        chip.setGravity(Gravity.CENTER);
        chip.setMinHeight(dp(28));
        chip.setPadding(dp(compact ? 6 : 8), dp(2), dp(compact ? 6 : 8), dp(2));
        chip.setContentDescription(label);
        attachFocus(chip);
        setChipSelected(chip, on);
        chip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                boolean next = !(chip.getTag() == Boolean.TRUE);
                setChipSelected(chip, next);
                callback.onChanged(next);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(3);
        parent.addView(chip, lp);
        return chip;
    }

    private void setChipSelected(TextView chip, boolean selected) {
        if (chip == null) return;
        chip.setTag(selected);
        chip.setSelected(selected);
        chip.setTextColor(selected ? 0xFF071018 : TEXT);
        chip.setBackground(Ui.rounded(selected ? accent : 0x1AFFFFFF, dp(10),
                selected ? accent : 0x33FFFFFF, dp(1)));
        try {
            chip.setStateDescription(Loc.s(this, selected ? "On" : "Off"));
        } catch (Throwable ignored) {
        }
    }

    private TextView modeChip(String label) {
        TextView chip = text(label, compact ? 9f : 10f, TEXT, true);
        chip.setGravity(Gravity.CENTER);
        chip.setMinHeight(dp(28));
        chip.setPadding(dp(compact ? 3 : 5), dp(2), dp(compact ? 3 : 5), dp(2));
        chip.setContentDescription(label);
        attachFocus(chip);
        chip.setBackground(Ui.rounded(0x1AFFFFFF, dp(10), 0x33FFFFFF, dp(1)));
        return chip;
    }

    private void action(LinearLayout parent, String label, final Runnable run) {
        TextView row = text(label, 10f, TEXT, true);
        row.setGravity(Gravity.CENTER);
        row.setMinHeight(dp(30));
        row.setPadding(dp(8), dp(2), dp(8), dp(2));
        row.setContentDescription(label);
        attachFocus(row);
        row.setBackground(actionBackground());
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                flash(v);
                run.run();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(2);
        parent.addView(row, lp);
    }

    private void slider(LinearLayout parent, String label, final int min, int max,
                        int value, final String suffix, final IntValue callback) {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(1);
        parent.addView(header, hlp);

        TextView name = text(label, 9.5f, MUTED, false);
        header.addView(name, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final String shownSuffix = Loc.s(this, suffix);
        final TextView valueView = text(value + shownSuffix, 10f, accent, true);
        header.addView(valueView);

        SeekBar bar = new SeekBar(this);
        bar.setMax(max - min);
        bar.setProgress(value - min);
        bar.setProgressTintList(ColorStateList.valueOf(accent));
        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setColor(accent);
        thumb.setSize(dp(15), dp(15));
        bar.setThumb(thumb);
        bar.setThumbOffset(0);
        bar.setSplitTrack(false);
        bar.setContentDescription(Loc.s(this, label));
        attachFocus(bar);
        bar.setPadding(dp(8), dp(1), dp(8), dp(1));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int v = min + progress;
                valueView.setText(v + shownSuffix);
                seekBar.setContentDescription(Loc.s(OverlayActivity.this, label)
                        + ", " + v + shownSuffix);
                if (!suppress) {
                    callback.onValue(v);
                    if (fromUser) haptic(seekBar);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        parent.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(18)));
    }

    /** Controller focus ring drawn as a foreground so states stay intact. */
    private void attachFocus(View v) {
        v.setFocusable(true);
        v.setDefaultFocusHighlightEnabled(false);
        v.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View view, boolean focused) {
                view.setForeground(focused
                        ? Ui.focusRing(OverlayActivity.this, dp(10)) : null);
            }
        });
    }

    /** Accent flash on press, used by the action rows. */
    private Drawable actionBackground() {
        StateListDrawable states = new StateListDrawable();
        int pressed = (0x66 << 24) | (accent & 0x00FFFFFF);
        states.addState(new int[]{android.R.attr.state_pressed},
                Ui.rounded(pressed, dp(10), accent, dp(1)));
        states.addState(new int[]{},
                Ui.rounded(0x1AFFFFFF, dp(10), 0x33FFFFFF, dp(1)));
        return states;
    }

    private void flash(final View v) {
        int pressed = (0x66 << 24) | (accent & 0x00FFFFFF);
        v.setBackground(Ui.rounded(pressed, dp(10), accent, dp(1)));
        v.postDelayed(new Runnable() {
            @Override
            public void run() {
                v.setBackground(actionBackground());
            }
        }, 350L);
    }

    private void haptic(View v) {
        long now = SystemClock.uptimeMillis();
        if (now - lastHaptic < 45L) return;
        lastHaptic = now;
        Haptics.tick(v);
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
