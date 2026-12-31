package com.ben.pavo;

import android.animation.ValueAnimator;
import android.app.ActivityOptions;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Space;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

/**
 * Floating left-edge app drawer. It slides in from the left, can show one or two
 * app columns, reserves four favourite slots, adapts its icon/search sizes to its
 * horizontal size, and exposes style controls from a long-press on the header.
 */
final class AppDrawerOverlayView extends FrameLayout {
    interface Listener {
        void onDismiss();
        void onSearchFocusRequested(boolean focus);
        void onQuickPanelRequested();
    }

    private static int accent() {
        return ThemeColors.accent();
    }
    private static final int FAVORITE_SLOTS = 4;
    private static final String QUICK_PKG = "com.ben.pavo.quick";
    private static final String PERF_TUNER_PKG = "com.ben.pavo.perftuner";
    private static final String PERF_LOG_PKG = "com.ben.pavo.perflogs";
    private static final String DISPLAY_PKG = "com.ben.pavo.display";
    private static final String HAPTICS_PKG = "com.ben.pavo.haptics";
    private static final String SOUND_PKG = "com.ben.pavo.sound";
    private static final String RGB_PKG = "com.ben.pavo.rgb";
    private static final String FAN_PKG = "com.ben.pavo.fan";
    private static final String UPDATES_PKG = "com.ben.pavo.updates";
    private static final String OVERLAY_PKG = "com.ben.pavo.overlay";
    private static final String TOUCH_MAP_PKG = "com.ben.pavo.touchmapper";
    private static final String DEVICE_HEALTH_PKG = "com.ben.pavo.devicehealth";
    private static final String BENCHMARK_PKG = "com.ben.pavo.benchmark";
    private static final String FILE_MANAGER_PKG = "com.ben.pavo.files";
    private static final String GALLERY_PKG = "com.ben.pavo.gallery";
    private static final String SCREEN_RECORDER_PKG = "com.ben.pavo.screenrecorder";
    private static final String FTP_PKG = "com.ben.pavo.ftp";

    /** Cached built-in entries keyed by icon size, accent, locale and profile. */
    private static final Object BUILTIN_CACHE_LOCK = new Object();
    private static String builtinCacheKey;
    private static List<Apps.Entry> builtinCache;

    private final Context context;
    private final Prefs prefs;
    private final Store store;
    private IconPack.Resolver iconPack;
    private final List<Apps.Entry> allApps = new ArrayList<>();
    private final List<Apps.Entry> shownApps = new ArrayList<>();
    private final List<Apps.Entry> favorites = new ArrayList<>();
    private final Map<String, String> labelCache = new HashMap<>();
    private final Map<String, String> searchCache = new HashMap<>();
    private String searchLocaleTag;
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "aurora-drawer-load");
            t.setDaemon(true);
            return t;
        }
    });
    private boolean packageReceiverRegistered;
    private int loadGeneration;
    private boolean loading = true;
    private boolean destroyed;
    private final Runnable packageReloadRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed || closing) return;
            Apps.invalidateCache();
            IconPack.invalidate();
            loadAppsAsync();
        }
    };
    private final BroadcastReceiver packageReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (destroyed || closing) return;
            ui.removeCallbacks(packageReloadRunnable);
            ui.postDelayed(packageReloadRunnable, 350L);
        }
    };

    private FrameLayout cardFrame;
    private GlassPanel glass;
    private ListView list;
    private EditText search;
    private TextView emptyView;
    private ImageView searchButton;
    private TextView closeButton;
    private TextView styleHint;
    private LinearLayout favoritesBox;
    private LinearLayout appMenuPanel;
    private FrameLayout appMenuOverlay;
    private LinearLayout stylePanel;
    private FrameLayout styleOverlay;
    private TextView alphaValue;
    private TextView iconValue;
    private TextView alphaMinus;
    private TextView alphaPlus;
    private TextView iconMinus;
    private TextView iconPlus;
    private TextView styleDone;
    private TextView styleTitle;
    private FrameLayout.LayoutParams stylePanelLp;
    private final List<View> styleNavItems = new ArrayList<>();
    private int styleNavIndex = -1;
    private FocusRingDrawable styleNavRing;
    private final List<View> appMenuNavItems = new ArrayList<>();
    private int appMenuNavIndex = -1;
    private FocusRingDrawable appMenuNavRing;
    private float styleDragDownX;
    private float styleDragDownY;
    private int styleDragStartLeft;
    private int styleDragStartTop;
    private final DrawerAdapter adapter = new DrawerAdapter();

    private int columns;
    private int oneColW;
    private int twoColW;
    private int screenW;
    private int screenH;
    private int edgePad;
    private int insetLeft;
    private int insetTop;
    private int insetRight;
    private int insetBottom;
    private int availWidth;
    private int iconPx;
    private String query = "";
    private boolean closing;
    private boolean dismissNotified;
    private boolean controllerALongFired;
    private final Runnable controllerALongPress = new Runnable() {
        @Override public void run() {
            if (closing || destroyed) return;
            controllerALongFired = true;
            Haptics.longPress(AppDrawerOverlayView.this);
            if (isStyleVisible() || appMenuVisible()) return;
            ensureControllerSelection();
            int pos = indexOfControllerKey(selectedKey);
            if (pos >= 0) showAppMenu(controllerEntryAt(pos));
        }
    };
    private boolean searchOpen;
    private ValueAnimator widthAnim;
    private boolean controllerSelection;
    private boolean controllerSelectionPending;
    private boolean mapperMode;
    private boolean rawDispatchManaged = true;
    private String selectedKey;
    private long lastControllerHapticAt;
    private float navStickX, navStickY, navFastY;
    private int navStickAxis, navStickDir = -1, navStickHeld = -1;
    private int navFastDir = -1;
    private long navHoldStartedAt;
    private int navHoldDir = -1;
    private boolean drawerShortcutDown;
    private boolean drawerShortcutLongFired;
    private long ignoreShortcutUntil;
    private final Runnable drawerShortcutLongPress = new Runnable() {
        @Override
        public void run() {
            if (!drawerShortcutDown || closing) return;
            drawerShortcutLongFired = true;
            Haptics.longPress(AppDrawerOverlayView.this);
            showStyleOverlay();
        }
    };
    private final Runnable showKeyboardRunnable = new Runnable() {
        @Override
        public void run() {
            if (closing || destroyed || search == null || !search.hasFocus()) return;
            InputMethodManager imm = (InputMethodManager) context.getSystemService(
                    Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(search, InputMethodManager.SHOW_IMPLICIT);
        }
    };
    private final Runnable searchFocusFallback = new Runnable() {
        @Override
        public void run() {
            if (closing || destroyed || !searchOpen || search == null) return;
            if (!search.hasFocus() && search.getVisibility() == View.VISIBLE) {
                search.requestFocus();
                showKeyboard();
            }
        }
    };
    private final Runnable dismissFallback = new Runnable() {
        @Override
        public void run() {
            if (closing) notifyDismiss();
        }
    };
    private final Runnable iconSizeReloadRunnable = new Runnable() {
        @Override
        public void run() {
            if (!destroyed && !closing) loadAppsAsync();
        }
    };

    private final Runnable navStickRepeat = new Runnable() {
        @Override
        public void run() {
            if (!mapperMode || navStickHeld < 0 || closing || rawControllerReady()) return;
            boolean submenu = isSubmenuVisible();
            int steps = submenu ? 1 : navRepeatSteps();
            long delay = submenu ? 70L : navRepeatDelay();
            int dx = navStickHeld == 0 ? -1 : navStickHeld == 1 ? 1 : 0;
            int dy = navStickHeld == 2 ? -1 : navStickHeld == 3 ? 1 : 0;
            onControllerDirection(dx, dy, steps);
            ui.postDelayed(this, delay);
        }
    };

    private final Runnable navFastRepeat = new Runnable() {
        @Override
        public void run() {
            if (!mapperMode || navFastDir < 0 || closing || rawControllerReady()) return;
            int dy = navFastDir == 2 ? -1 : 1;
            int steps = Math.abs(navFastY) > 0.60f ? 2 : 1;
            onControllerScroll(dy, steps);
            ui.postDelayed(this, 28L);
        }
    };
    private Apps.Entry draggingEntry;
    private View draggingCell;
    private ImageView dragGhost;
    private boolean dragOverFavorites;

    AppDrawerOverlayView(Context c, Listener listener) {
        super(c);
        this.context = c;
        this.listener = listener;
        this.prefs = new Prefs(c);
        ThemeColors.initialize(c);
        Loc.applyLocale(c);
        this.store = new Store(c, prefs);
        store.load();

        setLayoutDirection(View.LAYOUT_DIRECTION_LOCALE);
        edgePad = Ui.dp(c, 10);
        columns = Math.max(1, Math.min(2, prefs.drawerOverlayColumns()));
        iconPx = Ui.dp(c, prefs.drawerOverlayIconDp());
        updateScreenBounds();
        recomputeWidths();

        setFocusableInTouchMode(true);
        setClickable(true);
        setOnApplyWindowInsetsListener(new OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                readInsets(insets);
                applyCardBounds();
                return insets;
            }
        });

        View outside = new View(c);
        // The drawer card is the only glass surface; the rest of the screen
        // stays sharp. This view still catches outside taps to dismiss.
        outside.setBackgroundColor(0x00000000);
        outside.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                dismissAnimated();
            }
        });
        addView(outside, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        cardFrame = new RoundedClipFrameLayout(c);
        ((RoundedClipFrameLayout) cardFrame).setRadiusDp(26);
        cardFrame.setClickable(true);
        cardFrame.setClipChildren(true);

        LinearLayout panel = new LinearLayout(c);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(Ui.dp(c, 6), Ui.dp(c, 8), Ui.dp(c, 6), 0);

        LinearLayout header = new LinearLayout(c);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setMinimumHeight(Ui.dp(c, 48));
        header.setLongClickable(true);
        final View.OnLongClickListener styleLongPress = new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                Haptics.longPress(v);
                showStyleOverlay();
                return true;
            }
        };
        header.setOnLongClickListener(styleLongPress);

        searchButton = new ImageView(c);
        searchButton.setImageResource(R.drawable.ic_search);
        searchButton.setColorFilter(0xCCFFFFFF);
        searchButton.setPadding(Ui.dp(c, 5), Ui.dp(c, 5),
                Ui.dp(c, 5), Ui.dp(c, 5));
        searchButton.setContentDescription(Loc.s(c, "Search apps"));
        searchButton.setFocusable(true);
        searchButton.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                openSearchField();
            }
        });
        searchButton.setOnLongClickListener(styleLongPress);
        header.addView(searchButton, new LinearLayout.LayoutParams(
                Ui.dp(c, 32), Ui.dp(c, 32)));

        View headerSpace = new Space(c);
        header.addView(headerSpace, new LinearLayout.LayoutParams(0, 1, 1f));

        closeButton = new LTextView(c);
        closeButton.setText("\u00d7");
        closeButton.setTextColor(0xE6FFFFFF);
        closeButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
        closeButton.setGravity(Gravity.CENTER);
        closeButton.setIncludeFontPadding(false);
        closeButton.setContentDescription("Close app drawer");
        closeButton.setFocusable(true);
        closeButton.setBackground(Ui.ripple(c, Ui.dpf(c, 12)));
        closeButton.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                dismissAnimated();
            }
        });
        header.addView(closeButton, new LinearLayout.LayoutParams(
                Ui.dp(c, 32), Ui.dp(c, 32)));
        panel.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        search = new EditText(c);
        search.setSingleLine(true);
        search.setTypeface(Fonts.ui());
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        search.setTextColor(0xFFFFFFFF);
        search.setHintTextColor(0xB3FFFFFF);
        search.setHint(Loc.s(context, "Search apps"));
        search.setContentDescription(Loc.s(context, "Search apps"));
        search.setBackground(c.getDrawable(R.drawable.bg_search));
        search.setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0);
        search.setCompoundDrawablePadding(Ui.dp(c, 8));
        search.setPadding(Ui.dp(c, 10), 0, Ui.dp(c, 8), 0);
        search.setInputType(InputType.TYPE_CLASS_TEXT);
        search.setImeOptions(EditorInfo.IME_ACTION_DONE
                | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        search.setFocusable(true);
        search.setFocusableInTouchMode(true);
        search.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                dismissKeyboard();
                return true;
            }
        });
        search.setOnTouchListener(new OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (!search.hasFocus() && event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    listener.onSearchFocusRequested(true);
                }
                // Let the EditText process the first tap itself (focus, cursor,
                // selection) instead of swallowing it.
                return false;
            }
        });
        search.setOnFocusChangeListener(new OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                if (hasFocus) {
                    showKeyboard();
                } else if (!closing) {
                    listener.onSearchFocusRequested(false);
                    if (search.getText().length() == 0) {
                        search.setVisibility(View.GONE);
                        if (searchOpen) {
                            searchOpen = false;
                            applyCardWidth(true);
                        }
                    }
                }
            }
        });
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                query = s == null ? "" : s.toString();
                filter(query);
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 48));
        searchLp.topMargin = Ui.dp(c, 6);
        search.setVisibility(View.GONE);
        panel.addView(search, searchLp);

        favoritesBox = new LinearLayout(c);
        favoritesBox.setOrientation(LinearLayout.VERTICAL);
        panel.addView(favoritesBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        list = new ListView(c);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setSelector(new ColorDrawable(Color.TRANSPARENT));
        list.setVerticalScrollBarEnabled(false);
        list.setClipToPadding(false);
        list.setClipChildren(true);
        list.setPadding(0, Ui.dp(c, 2), 0, Ui.dp(c, 26));
        list.setAdapter(adapter);
        panel.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Same captured-backdrop material as the app cards and the app picker.
        // Same clear Liquid Glass body as the home app drawer: the capture is
        // the card, the glass only tints and lenses it.
        glass = new GlassPanel(c, null, accent(), 0x4D0B0E14, 26, true);
        glass.setBackdropScreenAnchored(true);
        glass.setClearGlass(true);
        glass.setClearBodyAlpha(0x14);
        glass.setLiquidClear(true);
        glass.setRimWidthDp(1.3f);
        glass.setSheenStrength(0.9f);
        glass.setSurfaceAlpha(prefs.drawerOverlayAlpha() / 100f);
        glass.setBackdropSaturation(prefs.popupDrawerSaturation() / 100f);
        glass.setBackdropDarkness(prefs.popupDrawerBackdropDarkness() / 100f);
        glass.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        cardFrame.addView(glass, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        emptyView = new LTextView(c);
        emptyView.setText("No apps found");
        emptyView.setTextColor(0xB3FFFFFF);
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        emptyView.setVisibility(View.GONE);
        cardFrame.addView(emptyView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));

        setClipChildren(false);
        setClipToPadding(false);
        addView(cardFrame, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        applyCardBounds();

        buildStyleOverlay();
        buildAppMenuOverlay();

        updateMetrics();
        int start = (isRtl() ? 1 : -1) * (cardWidth() + Ui.dp(c, 30));
        cardFrame.setTranslationX(start);
        cardFrame.animate()
                .translationX(0f)
                .setDuration(160)
                .setInterpolator(new DecelerateInterpolator(2.0f))
                .start();

        loadAppsAsync();
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (!closing && !destroyed) requestFocus();
            }
        });
    }

    /**
     * Supply a card-only blurred sample of the screen. The service captures this
     * before adding the overlay, so the card does not blur the whole window.
     */
    void setScreenBackdrop(Backdrop backdrop) {
        if (glass == null) return;
        glass.setBackdrop(backdrop);
        if (backdrop != null && backdrop.bitmap != null) {
            glass.setFrosted(false);
            glass.setLiquidEffect(true);
        } else {
            glass.setFrosted(true);
        }
        if (stylePanel instanceof GlassPanel) {
            ((GlassPanel) stylePanel).setBackdrop(backdrop);
        }
        if (appMenuPanel instanceof GlassPanel) {
            ((GlassPanel) appMenuPanel).setBackdrop(backdrop);
        }
        glass.invalidate();
    }

    // ------------------------------------------------------------------
    // Data loading
    // ------------------------------------------------------------------

    private int iconDecodePx() {
        int desired = Ui.dp(context, prefs.drawerOverlayIconDp());
        return Math.min(Ui.dp(context, 96),
                Math.max(Ui.dp(context, 48), desired));
    }

    private static List<Apps.Entry> cachedBuiltinEntries(Context c, int px, int accentColor) {
        DeviceProfile profile = DeviceProfile.get(c);
        String localeCode = Loc.languageCode(c);
        String key = localeCode + "|" + px + "|" + accentColor + "|"
                + profile.rgb + "|" + profile.fanControl;
        synchronized (BUILTIN_CACHE_LOCK) {
            if (key.equals(builtinCacheKey) && builtinCache != null) {
                return builtinCache;
            }
        }
        List<Apps.Entry> built = buildBuiltinEntries(c, px, accentColor, profile);
        synchronized (BUILTIN_CACHE_LOCK) {
            builtinCacheKey = key;
            builtinCache = built;
        }
        return built;
    }

    private static List<Apps.Entry> buildBuiltinEntries(Context context, int px,
                                                        int accentColor,
                                                        DeviceProfile profile) {
        List<Apps.Entry> out = new ArrayList<>();
        Apps.Entry quick = new Apps.Entry(Loc.s(context, "Quick Controls"), QUICK_PKG, "");
        quick.icon = Apps.quickControlsIcon(px, accentColor);
        out.add(quick);
        Apps.Entry tuner = new Apps.Entry(Loc.s(context, "Performance Tuner"), PERF_TUNER_PKG, "");
        tuner.icon = Apps.performanceTunerIcon(px, accentColor);
        out.add(tuner);
        Apps.Entry logs = new Apps.Entry(Loc.s(context, "Perf Logs"), PERF_LOG_PKG, "");
        logs.icon = Apps.performanceLogsIcon(px, accentColor);
        out.add(logs);
        Apps.Entry overlay = new Apps.Entry(Loc.s(context, "Overlay & Drawer"),
                OVERLAY_PKG, "");
        overlay.icon = Apps.overlayIcon(px, accentColor);
        out.add(overlay);
        Apps.Entry display = new Apps.Entry(Loc.s(context, "Display"), DISPLAY_PKG, "");
        display.icon = Apps.displayIcon(px, accentColor);
        out.add(display);
        Apps.Entry haptics = new Apps.Entry(Loc.s(context, "Haptics"), HAPTICS_PKG, "");
        haptics.icon = Apps.hapticsIcon(px, accentColor);
        out.add(haptics);
        Apps.Entry sound = new Apps.Entry(Loc.s(context, "Sound Tuner"), SOUND_PKG, "");
        sound.icon = Apps.soundIcon(px, accentColor);
        out.add(sound);
        if (profile.rgb) {
            Apps.Entry rgb = new Apps.Entry(Loc.s(context, "RGB Lighting"), RGB_PKG, "");
            rgb.icon = Apps.rgbIcon(px, accentColor);
            out.add(rgb);
        }
        if (profile.fanControl) {
            Apps.Entry fan = new Apps.Entry(Loc.s(context, "Fan Control"), FAN_PKG, "");
            fan.icon = Apps.fanIcon(px, accentColor);
            out.add(fan);
        }
        Apps.Entry touchMap = new Apps.Entry(Loc.s(context, "Touch Mapper"), TOUCH_MAP_PKG, "");
        touchMap.icon = Apps.touchMapperIcon(px, accentColor);
        out.add(touchMap);
        Apps.Entry health = new Apps.Entry(Loc.s(context, "Device Health"), DEVICE_HEALTH_PKG, "");
        health.icon = Apps.deviceHealthIcon(px, accentColor);
        out.add(health);
        Apps.Entry benchmark = new Apps.Entry(Loc.s(context, "Stress Test"), BENCHMARK_PKG, "");
        benchmark.icon = Apps.benchmarkIcon(px, accentColor);
        out.add(benchmark);
        Apps.Entry files = new Apps.Entry(Loc.s(context, "File Manager"), FILE_MANAGER_PKG, "");
        files.icon = Apps.fileManagerIcon(px, accentColor);
        out.add(files);
        Apps.Entry gallery = new Apps.Entry("Pavo " + Loc.s(context, "Gallery"),
                GALLERY_PKG, "");
        gallery.icon = Apps.galleryIcon(px, accentColor);
        out.add(gallery);
        Apps.Entry recorder = new Apps.Entry(Loc.s(context, "Screen Recorder"),
                SCREEN_RECORDER_PKG, "");
        recorder.icon = Apps.screenRecorderIcon(px, accentColor);
        out.add(recorder);
        Apps.Entry updates = new Apps.Entry(Loc.s(context, "Pavo Updates"),
                UPDATES_PKG, "");
        updates.icon = Apps.updateIcon(px, accentColor);
        out.add(updates);
        Apps.Entry ftp = new Apps.Entry(Loc.s(context, "FTP"), FTP_PKG, "");
        ftp.icon = Apps.ftpIcon(px, accentColor);
        out.add(ftp);
        return out;
    }

    private void loadAppsAsync() {
        if (destroyed || io.isShutdown()) return;
        final int gen = ++loadGeneration;
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        final int px = iconDecodePx();
        final int accentColor = accent();
        final String iconPackPkg = prefs.iconPack();
        loading = true;
        io.execute(new Runnable() {
            @Override
            public void run() {
                List<Apps.Entry> merged = new ArrayList<>();
                IconPack.Resolver resolver = null;
                try {
                    List<Apps.Entry> built = cachedBuiltinEntries(app, px, accentColor);
                    if (built != null) merged.addAll(built);
                    List<Apps.Entry> queried = Apps.query(app);
                    Apps.loadIcons(app, queried, px);
                    merged.addAll(queried);
                    if (iconPackPkg != null && !iconPackPkg.isEmpty()) {
                        resolver = IconPack.resolver(app, iconPackPkg, Ui.dp(app, 96));
                    }
                } catch (Throwable ignored) {
                }
                final List<Apps.Entry> result = merged;
                final IconPack.Resolver resolvedPack = resolver;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || gen != loadGeneration || closing) return;
                        iconPack = resolvedPack;
                        allApps.clear();
                        allApps.addAll(result);
                        loading = false;
                        labelCache.clear();
                        searchCache.clear();
                        loadFavorites();
                        refreshContent();
                        if (controllerSelectionPending && !controllerSelection) {
                            ensureControllerSelection();
                        } else if (controllerSelection) {
                            int count = controllerCount();
                            if (count == 0) {
                                selectedKey = null;
                            } else if (indexOfControllerKey(selectedKey) < 0) {
                                selectedKey = keyOf(controllerEntryAt(0));
                            }
                            updateVisibleSelection();
                            ensureSelectedVisible();
                        }
                    }
                });
            }
        });
    }

    private static String keyOf(Apps.Entry e) {
        return e.pkg + "/" + (e.activity == null ? "" : e.activity);
    }

    private static boolean isBuiltinPkg(String pkg) {
        return QUICK_PKG.equals(pkg)
                || PERF_TUNER_PKG.equals(pkg) || PERF_LOG_PKG.equals(pkg)
                || DISPLAY_PKG.equals(pkg) || HAPTICS_PKG.equals(pkg)
                || SOUND_PKG.equals(pkg)
                || RGB_PKG.equals(pkg) || FAN_PKG.equals(pkg)
                || OVERLAY_PKG.equals(pkg)
                || TOUCH_MAP_PKG.equals(pkg) || DEVICE_HEALTH_PKG.equals(pkg)
                || BENCHMARK_PKG.equals(pkg) || FILE_MANAGER_PKG.equals(pkg)
                || GALLERY_PKG.equals(pkg)
                || SCREEN_RECORDER_PKG.equals(pkg) || FTP_PKG.equals(pkg)
                || UPDATES_PKG.equals(pkg);
    }

    /** The drawer was opened over an app that is not one of Pavo's own screens. */
    private boolean overAnotherApp() {
        String fg = PavoA11yService.foregroundPackage();
        return fg != null && !fg.equals(context.getPackageName());
    }

    // ------------------------------------------------------------------
    // Geometry, insets and configuration
    // ------------------------------------------------------------------

    private boolean isRtl() {
        if (getLayoutDirection() == View.LAYOUT_DIRECTION_RTL) return true;
        try {
            return getResources().getConfiguration().getLayoutDirection()
                    == View.LAYOUT_DIRECTION_RTL;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void readInsets(WindowInsets wi) {
        if (wi == null) return;
        try {
            android.graphics.Insets in = wi.getInsets(
                    WindowInsets.Type.systemBars()
                            | WindowInsets.Type.displayCutout()
                            | WindowInsets.Type.ime());
            insetLeft = Math.max(0, in.left);
            insetTop = Math.max(0, in.top);
            insetRight = Math.max(0, in.right);
            insetBottom = Math.max(0, in.bottom);
        } catch (Throwable ignored) {
            return;
        }
        clampInsets();
    }

    private void clampInsets() {
        if (insetLeft + insetRight >= screenW) {
            insetLeft = 0;
            insetRight = 0;
        }
        if (insetTop + insetBottom >= screenH) {
            insetTop = 0;
            insetBottom = 0;
        }
    }

    private void updateScreenBounds() {
        int w = 0;
        int h = 0;
        try {
            WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                WindowMetrics metrics = wm.getCurrentWindowMetrics();
                if (metrics != null) {
                    Rect bounds = metrics.getBounds();
                    if (bounds != null) {
                        w = bounds.width();
                        h = bounds.height();
                    }
                    WindowInsets wi = metrics.getWindowInsets();
                    if (wi != null) readInsets(wi);
                }
            }
        } catch (Throwable ignored) {
        }
        if (w <= 0 || h <= 0) {
            DisplayMetrics dm = context.getResources().getDisplayMetrics();
            w = Math.max(1, dm.widthPixels);
            h = Math.max(1, dm.heightPixels);
        }
        screenW = w;
        screenH = h;
        clampInsets();
        availWidth = Math.max(Ui.dp(context, 72),
                screenW - insetLeft - insetRight - edgePad * 2);
    }

    private int availableWidth() {
        int max = screenW - insetLeft - insetRight - edgePad * 2;
        return Math.max(Ui.dp(context, 72), max);
    }

    private void recomputeWidths() {
        int strip = Math.max(Ui.dp(context, 76),
                Ui.dp(context, prefs.drawerOverlayIconDp()) + Ui.dp(context, 28));
        int max = availableWidth();
        availWidth = max;
        oneColW = Math.min(max, strip);
        // Two columns must actually be twice as wide, otherwise both cells are
        // squeezed into a single strip and the second one is clipped.
        twoColW = Math.min(max, oneColW * 2);
    }

    private int cardWidth() {
        int strip = Math.max(Ui.dp(context, 76),
                Ui.dp(context, prefs.drawerOverlayIconDp()) + Ui.dp(context, 28));
        int max = availableWidth();
        if (searchOpen) {
            return Math.min(max, Math.max(strip, Ui.dp(context, 230)));
        }
        recomputeWidths();
        return columns == 2 ? twoColW : oneColW;
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (destroyed || closing) return;
        applyCardBounds();
    }

    private void applyCardBounds() {
        if (cardFrame == null) return;
        recomputeWidths();
        int maxW = availableWidth();
        int contentH = screenH - insetTop - insetBottom;
        if (getHeight() > 0) {
            contentH = Math.min(contentH, getHeight() - insetTop);
        }
        int maxH = Math.max(Ui.dp(context, 72), contentH - edgePad * 2);
        int to = Math.min(cardWidth(), maxW);
        FrameLayout.LayoutParams lp = cardFrame.getLayoutParams()
                instanceof FrameLayout.LayoutParams
                ? (FrameLayout.LayoutParams) cardFrame.getLayoutParams() : null;
        if (lp == null) return;
        boolean rtl = isRtl();
        lp.gravity = Gravity.TOP | (rtl ? Gravity.RIGHT : Gravity.LEFT);
        lp.leftMargin = rtl ? 0 : edgePad + insetLeft;
        lp.rightMargin = rtl ? edgePad + insetRight : 0;
        lp.topMargin = edgePad + insetTop;
        lp.height = maxH;
        if (widthAnim == null || !widthAnim.isRunning()) {
            lp.width = to;
        }
        cardFrame.setLayoutParams(lp);
        clampStyleOverlayToScreen();
    }

    private void clampStyleOverlayToScreen() {
        if (stylePanelLp == null || stylePanel == null) return;
        int margin = Ui.dp(context, 8);
        int panelW = Math.min(Ui.dp(context, 280),
                Math.max(Ui.dp(context, 160),
                        screenW - insetLeft - insetRight - margin * 2));
        stylePanelLp.width = panelW;
        int maxLeft = Math.max(insetLeft + margin,
                screenW - insetRight - margin - panelW);
        stylePanelLp.leftMargin = Math.max(insetLeft + margin,
                Math.min(stylePanelLp.leftMargin, maxLeft));
        int panelH = stylePanel.getHeight() > 0 ? stylePanel.getHeight()
                : stylePanel.getMeasuredHeight();
        int maxTop = Math.max(insetTop + margin,
                screenH - insetBottom - margin - Math.max(0, panelH));
        stylePanelLp.topMargin = Math.max(insetTop + margin,
                Math.min(stylePanelLp.topMargin, maxTop));
        stylePanel.setLayoutParams(stylePanelLp);
    }

    private void clampStyleDragPosition(int left, int top) {
        if (stylePanel == null || stylePanelLp == null) return;
        int margin = Ui.dp(context, 4);
        int panelW = stylePanel.getWidth() > 0 ? stylePanel.getWidth() : stylePanelLp.width;
        int panelH = stylePanel.getHeight() > 0 ? stylePanel.getHeight()
                : stylePanel.getMeasuredHeight();
        int minLeft = insetLeft + margin;
        int maxLeft = Math.max(minLeft,
                screenW - insetRight - margin - panelW);
        int minTop = insetTop + margin;
        int maxTop = Math.max(minTop,
                screenH - insetBottom - margin - panelH);
        stylePanelLp.leftMargin = Math.max(minLeft, Math.min(left, maxLeft));
        stylePanelLp.topMargin = Math.max(minTop, Math.min(top, maxTop));
        stylePanel.setLayoutParams(stylePanelLp);
    }

    @Override
    protected void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (destroyed || closing) return;
        Loc.applyLocale(context);
        updateScreenBounds();
        recomputeWidths();
        applyCardBounds();
        updateLocalizedText();
        if (appMenuOverlay != null) appMenuOverlay.setVisibility(View.GONE);
        if (isStyleVisible()) {
            updateStyleLabels();
            clampStyleOverlayToScreen();
        }
        updateMetrics();
        Apps.invalidateCache();
        loadAppsAsync();
    }

    private void updateLocalizedText() {
        if (searchButton != null) {
            searchButton.setContentDescription(Loc.s(context, "Search apps"));
        }
        if (closeButton != null) {
            closeButton.setContentDescription(Loc.s(context, "Close app drawer"));
        }
        if (search != null) {
            search.setHint(Loc.s(context, "Search apps"));
            search.setContentDescription(Loc.s(context, "Search apps"));
        }
        if (styleHint != null) {
            styleHint.setText("Long-press the search icon for this menu.");
        }
        if (styleTitle != null) {
            styleTitle.setText(Loc.s(context, "DRAWER STYLE") + "  \u283F");
        }
        if (emptyView != null) emptyView.setText("No apps found");
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (!packageReceiverRegistered && !destroyed) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_PACKAGE_ADDED);
            filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
            filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
            filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
            filter.addDataScheme("package");
            try {
                context.registerReceiver(packageReceiver, filter);
                packageReceiverRegistered = true;
            } catch (Throwable ignored) {
            }
        }
        if (!closing) {
            updateScreenBounds();
            applyCardBounds();
            requestApplyInsets();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        cleanupPending();
        if (packageReceiverRegistered) {
            try {
                context.unregisterReceiver(packageReceiver);
            } catch (Throwable ignored) {
            }
            packageReceiverRegistered = false;
        }
        if (closing) notifyDismiss();
        super.onDetachedFromWindow();
    }

    private void cleanupPending() {
        destroyed = true;
        loadGeneration++;
        try { io.shutdownNow(); } catch (Throwable ignored) {}
        ui.removeCallbacksAndMessages(null);
        cancelAppDrag();
        if (widthAnim != null) {
            widthAnim.cancel();
            widthAnim.removeAllUpdateListeners();
            widthAnim = null;
        }
        if (cardFrame != null) cardFrame.animate().cancel();
    }

    private void cancelInteractionCallbacks() {
        ui.removeCallbacks(controllerALongPress);
        ui.removeCallbacks(navStickRepeat);
        ui.removeCallbacks(navFastRepeat);
        ui.removeCallbacks(drawerShortcutLongPress);
        ui.removeCallbacks(showKeyboardRunnable);
        ui.removeCallbacks(searchFocusFallback);
        ui.removeCallbacks(iconSizeReloadRunnable);
        if (widthAnim != null) {
            widthAnim.cancel();
            widthAnim = null;
        }
    }

    private void notifyDismiss() {
        if (dismissNotified) return;
        dismissNotified = true;
        if (listener != null) listener.onDismiss();
    }

    // ------------------------------------------------------------------
    // Preferences / metrics
    // ------------------------------------------------------------------

    private void applyCardWidth(boolean animate) {
        FrameLayout.LayoutParams lp = cardFrame.getLayoutParams()
                instanceof FrameLayout.LayoutParams
                ? (FrameLayout.LayoutParams) cardFrame.getLayoutParams() : null;
        if (lp == null) return;
        int to = Math.min(cardWidth(), availableWidth());
        if (!animate) {
            if (widthAnim != null) {
                widthAnim.cancel();
                widthAnim = null;
            }
            lp.width = to;
            cardFrame.setLayoutParams(lp);
            return;
        }
        int from = cardFrame.getWidth() > 0 ? cardFrame.getWidth() : lp.width;
        if (widthAnim != null) widthAnim.cancel();
        final FrameLayout.LayoutParams params = lp;
        widthAnim = ValueAnimator.ofInt(from, to);
        widthAnim.setDuration(180);
        widthAnim.setInterpolator(new DecelerateInterpolator(1.6f));
        widthAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                params.width = (Integer) animation.getAnimatedValue();
                cardFrame.setLayoutParams(params);
            }
        });
        widthAnim.start();
    }

    /** Recompute icon and search sizes from the current card width, then reflow rows. */
    private void updateMetrics() {
        if (search == null) return;
        int w = cardWidth();
        iconPx = Ui.dp(context, prefs.drawerOverlayIconDp());
        int sh = Math.max(Ui.dp(context, 48),
                Math.min(Ui.dp(context, 56), Math.round(w * 0.09f)));
        ViewGroup.LayoutParams slp = search.getLayoutParams();
        if (slp instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams l = (LinearLayout.LayoutParams) slp;
            l.height = sh;
            search.setLayoutParams(l);
        }
        float density = getResources().getDisplayMetrics().density;
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP,
                Math.max(12f, Math.min(16f, sh / density * 0.32f)));
        rebuildFavorites();
        filter(query);
    }

    private void refreshContent() {
        rebuildFavorites();
        filter(query);
    }

    // ------------------------------------------------------------------
    // Favourites
    // ------------------------------------------------------------------

    private void loadFavorites() {
        favorites.clear();
        String raw = prefs.drawerFavorites();
        if (raw == null) raw = "";
        for (String line : raw.split("\\n")) {
            if (line.isEmpty() || favorites.size() >= FAVORITE_SLOTS) continue;
            Apps.Entry match = findEntryByKey(line);
            if (match == null) continue;
            boolean exists = false;
            for (Apps.Entry e : favorites) {
                if (keyOf(e).equals(keyOf(match))) {
                    exists = true;
                    break;
                }
            }
            if (!exists) favorites.add(match);
        }
        // Persist the cleaned list: this drops stale/uninstalled entries,
        // duplicates and anything beyond the four-slot limit.
        String cleaned = serializeFavorites();
        if (!cleaned.equals(raw)) prefs.setDrawerFavorites(cleaned);
    }

    private String serializeFavorites() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < favorites.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(keyOf(favorites.get(i)));
        }
        return sb.toString();
    }

    private Apps.Entry findEntryByKey(String key) {
        if (key == null) return null;
        for (Apps.Entry e : allApps) {
            if (keyOf(e).equals(key)) return e;
        }
        return null;
    }

    private boolean isFavorite(Apps.Entry e) {
        String key = keyOf(e);
        for (Apps.Entry f : favorites) {
            if (keyOf(f).equals(key)) return true;
        }
        return false;
    }

    private void saveFavorites() {
        prefs.setDrawerFavorites(serializeFavorites());
    }

    private void toggleFavorite(Apps.Entry e) {
        String key = keyOf(e);
        for (int i = 0; i < favorites.size(); i++) {
            if (keyOf(favorites.get(i)).equals(key)) {
                favorites.remove(i);
                saveFavorites();
                refreshContent();
                return;
            }
        }
        if (favorites.size() >= FAVORITE_SLOTS) {
            LToast.makeText(context, "Favorites are limited to four apps",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        favorites.add(e);
        saveFavorites();
        refreshContent();
    }

    private void rebuildFavorites() {
        if (favoritesBox == null) return;
        favoritesBox.removeAllViews();
        if (favorites.isEmpty()) {
            TextView hint = new LTextView(context);
            hint.setText("\u2606");
            hint.setTextColor(0x88FFFFFF);
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            hint.setGravity(Gravity.CENTER);
            hint.setContentDescription("Drop an app here to add a favorite");
            hint.setPadding(0, Ui.dp(context, 2), 0, Ui.dp(context, 4));
            favoritesBox.addView(hint, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(context, 32)));
            return;
        }
        int cols = Math.max(1, columns);
        for (int start = 0; start < favorites.size(); start += cols) {
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBaselineAligned(false);
            for (int c = 0; c < cols; c++) {
                int index = start + c;
                if (index < favorites.size()) {
                    View cell = createAppCell();
                    bindAppCell(cell, favorites.get(index));
                    row.addView(cell, new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                } else {
                    row.addView(new Space(context), new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                }
            }
            favoritesBox.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    private String labelFor(Apps.Entry e) {
        String key = keyOf(e);
        String label = labelCache.get(key);
        if (label == null) {
            label = store.labelFor(Item.app(e.pkg, e.activity), e.label);
            labelCache.put(key, label);
        }
        return label;
    }

    private String normalizedSearch(Apps.Entry e) {
        String key = keyOf(e);
        String cached = searchCache.get(key);
        if (cached != null) return cached;
        Locale locale = Loc.displayLocale(context);
        String label = labelFor(e);
        String hay = label.toLowerCase(locale) + "\u0000" + e.pkg.toLowerCase(locale);
        searchCache.put(key, hay);
        return hay;
    }

    private void filter(String q) {
        if (favoritesBox == null) return;
        Locale locale = Loc.displayLocale(context);
        String tag = locale.toLanguageTag();
        if (!tag.equals(searchLocaleTag)) {
            searchLocaleTag = tag;
            searchCache.clear();
        }
        String needle = q == null ? "" : q.trim().toLowerCase(locale);
        boolean searching = !needle.isEmpty();
        shownApps.clear();
        for (Apps.Entry e : allApps) {
            boolean match = needle.isEmpty()
                    || normalizedSearch(e).contains(needle);
            if (!match) continue;
            if (!searching && isFavorite(e)) continue;
            shownApps.add(e);
        }
        favoritesBox.setVisibility(searching ? View.GONE : View.VISIBLE);
        boolean noResults = !loading && shownApps.isEmpty()
                && (searching || favorites.isEmpty());
        emptyView.setVisibility(noResults ? View.VISIBLE : View.GONE);
        if (controllerSelection) {
            if (controllerCount() == 0) {
                selectedKey = null;
            } else if (indexOfControllerKey(selectedKey) < 0) {
                selectedKey = keyOf(controllerEntryAt(0));
            }
        }
        adapter.notifyDataSetChanged();
        updateVisibleSelection();
    }

    // ------------------------------------------------------------------
    // Long-press style controls
    // ------------------------------------------------------------------

    private void buildStyleOverlay() {
        styleOverlay = new FrameLayout(context);
        styleOverlay.setVisibility(View.GONE);
        View scrim = new View(context);
        scrim.setBackgroundColor(0x66000000);
        scrim.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                hideStyleOverlay();
            }
        });
        styleOverlay.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        GlassPanel styleGlass = new GlassPanel(context, null, accent(),
                0x330B0E14, 18, true);
        styleGlass.setFrosted(false);
        styleGlass.setClearGlass(true);
        styleGlass.setClearBodyAlpha(0x14);
        styleGlass.setLiquidClear(true);
        styleGlass.setRimWidthDp(1.3f);
        styleGlass.setSheenStrength(0.9f);
        styleGlass.setBackdropScreenAnchored(true);
        styleGlass.setSurfaceAlpha(prefs.drawerOverlayAlpha() / 100f);
        styleGlass.setBackdropSaturation(prefs.drawerSaturation() / 100f);
        styleGlass.setBackdropDarkness(prefs.drawerBackdropDarkness() / 100f);
        styleGlass.setDeepBackdrop(true);
        stylePanel = styleGlass;
        stylePanel.setOrientation(LinearLayout.VERTICAL);
        stylePanel.setPadding(Ui.dp(context, 16), Ui.dp(context, 14),
                Ui.dp(context, 16), Ui.dp(context, 14));
        stylePanel.setClickable(true);

        TextView title = new LTextView(context);
        styleTitle = title;
        title.setText(Loc.s(context, "DRAWER STYLE") + "  \u283F");
        title.setTextColor(accent());
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        title.setLetterSpacing(0.12f);
        title.setTypeface(Fonts.uiMedium());
        title.setPadding(0, Ui.dp(context, 2), 0, Ui.dp(context, 5));
        title.setOnTouchListener(new OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (stylePanelLp == null) return false;
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        styleDragDownX = event.getRawX();
                        styleDragDownY = event.getRawY();
                        styleDragStartLeft = stylePanelLp.leftMargin;
                        styleDragStartTop = stylePanelLp.topMargin;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        int left = Math.round(styleDragStartLeft
                                + event.getRawX() - styleDragDownX);
                        int top = Math.round(styleDragStartTop
                                + event.getRawY() - styleDragDownY);
                        clampStyleDragPosition(left, top);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        Haptics.tick(stylePanel);
                        return true;
                    default:
                        return true;
                }
            }
        });
        stylePanel.addView(title);

        TextView hint = new LTextView(context);
        styleHint = hint;
        hint.setText("Long-press the search icon for this menu.");
        hint.setTextColor(0xB3FFFFFF);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        hint.setPadding(0, Ui.dp(context, 3), 0, Ui.dp(context, 8));
        stylePanel.addView(hint);

        stylePanel.addView(styleRow("Transparency", 0),
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        stylePanel.addView(styleRow("Icon size", 1),
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView done = new LTextView(context);
        styleDone = done;
        done.setText("Done");
        done.setTextColor(0xFF061015);
        done.setTypeface(Fonts.uiMedium());
        done.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        done.setGravity(Gravity.CENTER);
        done.setMinHeight(Ui.dp(context, 48));
        done.setPadding(0, Ui.dp(context, 9), 0, Ui.dp(context, 9));
        done.setBackground(Ui.rounded(accent(), Ui.dpf(context, 14)));
        done.setContentDescription("Done");
        done.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                hideStyleOverlay();
            }
        });
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = Ui.dp(context, 12);
        stylePanel.addView(done, dlp);

        int panelW = Math.min(Ui.dp(context, 280),
                Math.max(Ui.dp(context, 160),
                        screenW - insetLeft - insetRight - Ui.dp(context, 24)));
        stylePanelLp = new FrameLayout.LayoutParams(
                panelW, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        stylePanelLp.leftMargin = insetLeft + Ui.dp(context, 12);
        stylePanelLp.topMargin = insetTop + Ui.dp(context, 64);
        styleOverlay.addView(stylePanel, stylePanelLp);
        styleNavItems.clear();
        if (alphaMinus != null) styleNavItems.add(alphaMinus);
        if (alphaPlus != null) styleNavItems.add(alphaPlus);
        if (iconMinus != null) styleNavItems.add(iconMinus);
        if (iconPlus != null) styleNavItems.add(iconPlus);
        if (styleDone != null) styleNavItems.add(styleDone);
        styleNavRing = new FocusRingDrawable(context, ColorTuning.colour(accent()));
        stylePanel.getOverlay().add(styleNavRing);
        // The style controls belong outside the sidebar card.
        addView(styleOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private LinearLayout styleRow(String label, int kind) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(context, 5), 0, Ui.dp(context, 5));

        TextView name = new LTextView(context);
        name.setText(label);
        name.setTextColor(0xF2FFFFFF);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        row.addView(name, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView minus = stepButton("\u2212");
        TextView value = new LTextView(context);
        value.setTextColor(accent());
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        value.setGravity(Gravity.CENTER);
        value.setMinWidth(Ui.dp(context, 46));
        TextView plus = stepButton("+");
        if (kind == 0) {
            alphaValue = value;
            alphaMinus = minus;
            alphaPlus = plus;
        } else {
            iconValue = value;
            iconMinus = minus;
            iconPlus = plus;
        }

        minus.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.tick(v);
                if (kind == 0) adjustAlpha(-5);
                else adjustIconSize(-2);
            }
        });
        plus.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.tick(v);
                if (kind == 0) adjustAlpha(5);
                else adjustIconSize(2);
            }
        });
        row.addView(minus);
        row.addView(value);
        row.addView(plus);
        return row;
    }

    private TextView stepButton(String textValue) {
        TextView t = new LTextView(context);
        t.setText(textValue);
        t.setTextColor(0xF2FFFFFF);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t.setGravity(Gravity.CENTER);
        t.setMinWidth(Ui.dp(context, 48));
        t.setMinHeight(Ui.dp(context, 48));
        t.setPadding(Ui.dp(context, 6), 0, Ui.dp(context, 6), 0);
        t.setBackground(Ui.rounded(0x22FFFFFF, Ui.dpf(context, 9),
                0x33FFFFFF, Ui.dpf(context, 1)));
        return t;
    }

    void showStyleOverlay() {
        if (closing || destroyed) return;
        if (appMenuOverlay != null) appMenuOverlay.setVisibility(View.GONE);
        styleNavIndex = -1;
        if (styleNavRing != null) {
            styleNavRing.setBounds(0, 0, 0, 0);
            styleNavRing.invalidateSelf();
        }
        updateStyleLabels();
        if (stylePanelLp != null && (cardFrame != null || screenW > 0)) {
            int margin = Ui.dp(context, 12);
            int panelW = Math.min(Ui.dp(context, 280),
                    Math.max(Ui.dp(context, 160),
                            screenW - insetLeft - insetRight - margin * 2));
            stylePanelLp.width = panelW;
            int x = cardFrame.getRight() + margin;
            int maxLeft = Math.max(insetLeft + margin,
                    screenW - insetRight - margin - panelW);
            if (x > maxLeft) {
                int leftCandidate = cardFrame.getLeft() - panelW - margin;
                if (leftCandidate >= insetLeft + margin) x = leftCandidate;
                else x = maxLeft;
            } else {
                x = Math.min(x, maxLeft);
            }
            x = Math.max(insetLeft + margin, x);
            stylePanelLp.leftMargin = x;
            int panelH = stylePanel.getHeight() > 0 ? stylePanel.getHeight()
                    : stylePanel.getMeasuredHeight();
            int top = cardFrame.getTop() + Ui.dp(context, 12);
            int maxTop = Math.max(insetTop + margin,
                    screenH - insetBottom - margin - Math.max(0, panelH));
            stylePanelLp.topMargin = Math.max(insetTop + margin, Math.min(top, maxTop));
            stylePanel.setLayoutParams(stylePanelLp);
        }
        styleOverlay.setVisibility(View.VISIBLE);
        styleOverlay.bringToFront();
    }

    boolean isStyleVisible() {
        return styleOverlay != null && styleOverlay.getVisibility() == View.VISIBLE;
    }

    void hideStyleOverlay() {
        styleNavIndex = -1;
        if (styleNavRing != null) {
            styleNavRing.setBounds(0, 0, 0, 0);
            styleNavRing.invalidateSelf();
        }
        if (styleOverlay != null) styleOverlay.setVisibility(View.GONE);
    }

    private void updateStyleLabels() {
        if (alphaValue != null) alphaValue.setText(prefs.drawerOverlayAlpha() + "%");
        if (iconValue != null) {
            iconValue.setText(prefs.drawerOverlayIconDp() + Loc.s(context, " dp"));
        }
    }

    private void adjustAlpha(int delta) {
        int value = Math.max(20, Math.min(100, prefs.drawerOverlayAlpha() + delta));
        prefs.setDrawerOverlayAlpha(value);
        glass.setSurfaceAlpha(value / 100f);
        if (stylePanel instanceof GlassPanel) {
            ((GlassPanel) stylePanel).setSurfaceAlpha(value / 100f);
        }
        if (alphaValue != null) alphaValue.setText(value + "%");
    }

    private void adjustIconSize(int delta) {
        int value = Math.max(34, Math.min(76, prefs.drawerOverlayIconDp() + delta));
        prefs.setDrawerOverlayIconDp(value);
        recomputeWidths();
        applyCardWidth(true);
        updateMetrics();
        if (iconValue != null) {
            iconValue.setText(value + Loc.s(context, " dp"));
        }
        ui.removeCallbacks(iconSizeReloadRunnable);
        ui.postDelayed(iconSizeReloadRunnable, 300L);
    }

    // ------------------------------------------------------------------
    // App long-press menu
    // ------------------------------------------------------------------

    private void buildAppMenuOverlay() {
        appMenuOverlay = new FrameLayout(context);
        appMenuOverlay.setVisibility(View.GONE);
        View scrim = new View(context);
        scrim.setBackgroundColor(0x66000000);
        scrim.setContentDescription(Loc.s(context, "Cancel"));
        scrim.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                if (appMenuOverlay != null) appMenuOverlay.setVisibility(View.GONE);
            }
        });
        appMenuOverlay.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        GlassPanel appMenuGlass = new GlassPanel(context, null,
                ColorTuning.colour(accent()), 0x330B0E14, 18, true);
        appMenuGlass.setClearGlass(true);
        appMenuGlass.setClearBodyAlpha(0x14);
        appMenuGlass.setLiquidClear(true);
        appMenuGlass.setRimWidthDp(1.3f);
        appMenuGlass.setSheenStrength(0.9f);
        appMenuGlass.setBackdropSaturation(prefs.drawerSaturation() / 100f);
        appMenuGlass.setBackdropDarkness(prefs.drawerBackdropDarkness() / 100f);
        appMenuGlass.setDeepBackdrop(true);
        appMenuGlass.setPadding(Ui.dp(context, 10), Ui.dp(context, 10),
                Ui.dp(context, 10), Ui.dp(context, 10));
        appMenuGlass.setClickable(true);
        appMenuPanel = appMenuGlass;
        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(
                Math.min(Ui.dp(context, 320),
                        Math.max(Ui.dp(context, 160),
                                screenW - insetLeft - insetRight - edgePad * 2)),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        appMenuOverlay.addView(appMenuPanel, panelLp);
        appMenuNavRing = new FocusRingDrawable(context, ColorTuning.colour(accent()));
        appMenuPanel.getOverlay().add(appMenuNavRing);
        // Parent the menu to the full-screen root, not the clipped drawer card.
        addView(appMenuOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void showAppMenu(final Apps.Entry e) {
        if (e == null || appMenuOverlay == null) return;
        hideStyleOverlay();
        appMenuPanel.removeAllViews();
        appMenuNavItems.clear();
        appMenuNavIndex = -1;
        if (appMenuNavRing != null) {
            appMenuNavRing.setBounds(0, 0, 0, 0);
            appMenuNavRing.invalidateSelf();
        }
        TextView title = new TextView(context);
        title.setText(labelFor(e));
        title.setTextColor(0xD9FFFFFF);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        title.setTypeface(Fonts.uiMedium());
        title.setLetterSpacing(0.08f);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(Ui.dp(context, 8), Ui.dp(context, 4),
                Ui.dp(context, 8), Ui.dp(context, 7));
        appMenuPanel.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final boolean favorite = isFavorite(e);
        addAppMenuOption(favorite ? "Remove from favorites" : "Add to favorites",
                new Runnable() {
                    @Override
                    public void run() {
                        if (appMenuOverlay != null) appMenuOverlay.setVisibility(View.GONE);
                        toggleFavorite(e);
                    }
                }, false);
        if (!isBuiltinPkg(e.pkg)) {
            addAppMenuOption("Uninstall", new Runnable() {
                @Override
                public void run() {
                    if (appMenuOverlay != null) appMenuOverlay.setVisibility(View.GONE);
                    uninstall(e);
                }
            }, true);
        }
        addAppMenuOption("App info", new Runnable() {
            @Override
            public void run() {
                if (appMenuOverlay != null) appMenuOverlay.setVisibility(View.GONE);
                Apps.appInfo(context, e);
                dismissAnimated();
            }
        }, false);
        addAppMenuOption("Cancel", new Runnable() {
            @Override
            public void run() {
                if (appMenuOverlay != null) appMenuOverlay.setVisibility(View.GONE);
            }
        }, false);

        FrameLayout.LayoutParams lp = appMenuPanel.getLayoutParams()
                instanceof FrameLayout.LayoutParams
                ? (FrameLayout.LayoutParams) appMenuPanel.getLayoutParams() : null;
        if (lp != null) {
            int maxW = Math.max(Ui.dp(context, 160),
                    screenW - insetLeft - insetRight - edgePad * 2);
            lp.width = Math.min(Ui.dp(context, 320), maxW);
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            lp.gravity = Gravity.CENTER;
            appMenuPanel.setLayoutParams(lp);
        }
        appMenuOverlay.setVisibility(View.VISIBLE);
        appMenuOverlay.bringToFront();
    }

    private void addAppMenuOption(String label, final Runnable action, boolean danger) {
        TextView row = new LTextView(context);
        row.setText(label);
        row.setTextColor(danger ? 0xFFFF8A80 : 0xFFEEF1F6);
        row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinHeight(Ui.dp(context, 48));
        row.setPadding(Ui.dp(context, 12), Ui.dp(context, 10),
                Ui.dp(context, 12), Ui.dp(context, 10));
        row.setBackground(Ui.ripple(context, Ui.dpf(context, 11)));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(row);
                action.run();
            }
        });
        appMenuPanel.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        appMenuNavItems.add(row);
    }

    private void uninstall(final Apps.Entry e) {
        if (e == null || isBuiltinPkg(e.pkg) || !Apps.isInstalled(context, e.pkg)) {
            LToast.makeText(context, "Can't uninstall", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Intent i = new Intent(Intent.ACTION_UNINSTALL_PACKAGE,
                    Uri.fromParts("package", e.pkg, null));
            i.putExtra(Intent.EXTRA_RETURN_RESULT, true);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
            dismissAnimated();
        } catch (Throwable t) {
            LToast.makeText(context, "Can't uninstall", Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------------
    // Launching
    // ------------------------------------------------------------------

    private Rect freeformBounds() {
        int left = 0;
        int top = 0;
        int w = 0;
        int h = 0;
        try {
            WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                WindowMetrics metrics = wm.getCurrentWindowMetrics();
                if (metrics != null) {
                    Rect full = metrics.getBounds();
                    if (full != null) {
                        left = full.left;
                        top = full.top;
                        w = full.width();
                        h = full.height();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (w <= 0 || h <= 0) {
            DisplayMetrics dm = context.getResources().getDisplayMetrics();
            w = Math.max(1, dm.widthPixels);
            h = Math.max(1, dm.heightPixels);
            left = 0;
            top = 0;
        }
        int width = Math.max(1, Math.round(w * 0.86f));
        int height = Math.max(1, Math.round(h * 0.88f));
        int x = left + (w - width) / 2;
        int y = top + (h - height) / 2;
        return new Rect(x, y, x + width, y + height);
    }

    /**
     * Opens a built-in screen in a freeform window so the app underneath keeps
     * its resumed state. Returns true only when the hidden windowing-mode call
     * actually succeeded and the activity launch was accepted.
     */
    private boolean startWindowed(Intent intent, Rect bounds) {
        try {
            ActivityOptions options = ActivityOptions.makeBasic();
            if (bounds != null) options.setLaunchBounds(bounds);
            boolean modeSet = false;
            try {
                HiddenApi.invoke(ActivityOptions.class, options,
                        "setLaunchWindowingMode", 5);
                modeSet = true;
            } catch (Throwable hiddenFailure) {
                try {
                    java.lang.reflect.Method m = ActivityOptions.class
                            .getMethod("setLaunchWindowingMode", int.class);
                    m.invoke(options, 5);
                    modeSet = true;
                } catch (Throwable reflectionFailure) {
                    modeSet = false;
                }
            }
            if (!modeSet) return false;
            context.startActivity(intent, options.toBundle());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void clearBuiltInBackdrop() {
        Backdrop stale = BuiltInBackdrop.take();
        if (stale != null && stale.bitmap != null && !stale.bitmap.isRecycled()) {
            try { stale.bitmap.recycle(); } catch (Throwable ignored) {}
        }
    }

    private void launchEntry(final Apps.Entry e) {
        if (e == null || closing) return;
        Haptics.launch(this);
        if (QUICK_PKG.equals(e.pkg)) {
            if (listener != null) listener.onQuickPanelRequested();
            return;
        }
        Intent intent = null;
        if (PERF_TUNER_PKG.equals(e.pkg)) {
            intent = new Intent(context, PerformanceTunerActivity.class);
        } else if (PERF_LOG_PKG.equals(e.pkg)) {
            intent = new Intent(context, PerfLogActivity.class);
        } else if (DISPLAY_PKG.equals(e.pkg)) {
            intent = new Intent(context, DisplayActivity.class);
        } else if (HAPTICS_PKG.equals(e.pkg)) {
            intent = new Intent(context, HapticsActivity.class);
        } else if (SOUND_PKG.equals(e.pkg)) {
            intent = new Intent(context, SoundTunerActivity.class);
        } else if (RGB_PKG.equals(e.pkg)) {
            intent = new Intent(context, RgbActivity.class);
        } else if (OVERLAY_PKG.equals(e.pkg)) {
            intent = new Intent(context, OverlayActivity.class);
        } else if (FAN_PKG.equals(e.pkg)) {
            intent = new Intent(context, FanActivity.class);
        } else if (UPDATES_PKG.equals(e.pkg)) {
            intent = new Intent(context, UpdatesActivity.class);
        } else if (TOUCH_MAP_PKG.equals(e.pkg)) {
            intent = new Intent(context, TouchMapperActivity.class);
        } else if (DEVICE_HEALTH_PKG.equals(e.pkg)) {
            intent = new Intent(context, DeviceHealthActivity.class);
        } else if (BENCHMARK_PKG.equals(e.pkg)) {
            intent = new Intent(context, BenchmarkActivity.class);
        } else if (FILE_MANAGER_PKG.equals(e.pkg)) {
            intent = new Intent(context, FileManagerActivity.class);
        } else if (GALLERY_PKG.equals(e.pkg)) {
            intent = new Intent(context, GalleryActivity.class);
        } else if (SCREEN_RECORDER_PKG.equals(e.pkg)) {
            intent = new Intent(context, ScreenRecorderActivity.class);
        } else if (FTP_PKG.equals(e.pkg)) {
            intent = new Intent(context, FtpActivity.class);
        }
        // Remove the floating drawer before the new activity takes focus. If we
        // rely on the closing animation while the window is being covered, its
        // end callback can be missed and leave a translucent overlay on top of
        // the launched app.
        dismissForLaunch();
        if (intent == null) {
            Apps.launch(context, e);
            return;
        }
        final Intent builtInIntent = intent;
        final boolean windowed = overAnotherApp();
        if (windowed) {
            builtInIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        } else {
            builtInIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        }
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        final String label = e.label;
        // Capture the app behind the drawer asynchronously. The capture has a
        // short deadline, fails fast when PServer is unavailable, and never
        // touches the main thread.
        new Thread(new Runnable() {
            @Override
            public void run() {
                Backdrop captured = null;
                try {
                    if (PServer.available()) {
                        captured = ScreenCaptureBackdrop.captureSharp(app, 450L, null);
                    }
                } catch (Throwable ignored) {
                }
                final Backdrop sampled = captured;
                new Handler(Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        launchBuiltIn(app, builtInIntent, windowed, label, sampled);
                    }
                });
            }
        }, "aurora-drawer-launch").start();
    }

    private void launchBuiltIn(Context app, Intent intent, boolean windowed,
                               String label, Backdrop backdrop) {
        // Never let a stale capture from an earlier failed launch leak into the
        // next built-in screen; clear first, then publish this launch's sample.
        clearBuiltInBackdrop();
        if (backdrop != null) BuiltInBackdrop.put(backdrop);
        try {
            if (windowed) {
                Rect bounds = freeformBounds();
                if (startWindowed(intent, bounds)) return;
                // Freeform was refused: fall back to a normal launch honestly.
                intent.removeFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
                intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
            }
            app.startActivity(intent);
        } catch (Throwable t) {
            clearBuiltInBackdrop();
            LToast.makeText(app, String.format(
                    Loc.s(app, "Can't open %s"), label),
                    Toast.LENGTH_SHORT).show();
        }
    }

    private void dismissForLaunch() {
        if (closing) return;
        closing = true;
        cancelInteractionCallbacks();
        dismissKeyboard();
        notifyDismiss();
    }

    // ------------------------------------------------------------------
    // Dismiss / keyboard
    // ------------------------------------------------------------------

    /** Animate the sidebar back out, then let the service remove the window. */
    void dismissAnimated() {
        if (closing) return;
        closing = true;
        cancelInteractionCallbacks();
        ui.removeCallbacks(dismissFallback);
        Haptics.key(this);
        dismissKeyboard();
        if (cardFrame == null) {
            notifyDismiss();
            return;
        }
        int target = (isRtl() ? 1 : -1) * (cardFrame.getWidth() + Ui.dp(context, 30));
        cardFrame.animate().cancel();
        cardFrame.animate()
                .translationX(target)
                .setDuration(180)
                .setInterpolator(new DecelerateInterpolator(1.4f))
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        notifyDismiss();
                    }
                })
                .start();
        ui.postDelayed(dismissFallback, 450L);
    }

    private void openSearchField() {
        if (closing || search == null) return;
        searchOpen = true;
        search.setVisibility(View.VISIBLE);
        applyCardWidth(true);
        listener.onSearchFocusRequested(true);
        ui.removeCallbacks(searchFocusFallback);
        ui.postDelayed(searchFocusFallback, 160L);
    }

    void focusSearchField() {
        if (closing || destroyed || search == null) return;
        if (!searchOpen) {
            searchOpen = true;
            search.setVisibility(View.VISIBLE);
            applyCardWidth(true);
        }
        if (!search.hasFocus()) search.requestFocus();
        showKeyboard();
    }

    void dismissKeyboard() {
        ui.removeCallbacks(showKeyboardRunnable);
        ui.removeCallbacks(searchFocusFallback);
        if (search == null) return;
        InputMethodManager imm = (InputMethodManager) context.getSystemService(
                Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            try {
                imm.hideSoftInputFromWindow(search.getWindowToken(), 0);
            } catch (Throwable ignored) {
            }
        }
        if (search.hasFocus()) search.clearFocus();
        if (search.getText().length() == 0) {
            search.setVisibility(View.GONE);
            if (searchOpen) {
                searchOpen = false;
                applyCardWidth(!closing);
            }
        }
        if (!closing) requestFocus();
    }

    private void showKeyboard() {
        ui.removeCallbacks(showKeyboardRunnable);
        ui.postDelayed(showKeyboardRunnable, 120L);
    }

    // ------------------------------------------------------------------
    // Controller navigation
    // ------------------------------------------------------------------

    private boolean rawControllerReady() {
        return rawDispatchManaged && mapperMode && PavoInputService.isReady()
                && ControllerRemapManager.isRunning(context);
    }

    boolean isTextInputFocused() {
        return search != null && search.hasFocus();
    }

    void setRawDispatchManagedByService(boolean managed) {
        rawDispatchManaged = managed;
    }

    private boolean isControllerNavKey(int key) {
        switch (key) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_BUTTON_A:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_BUTTON_B:
            case KeyEvent.KEYCODE_BACK:
                return true;
            default:
                return false;
        }
    }

    /**
     * The drawer is the focused window while it is open, so controller keys arrive
     * here directly when the raw service path is not active. When the raw PServer
     * path owns input, consume without acting so a press never moves twice.
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        int action = event.getAction();
        boolean down = action == KeyEvent.ACTION_DOWN;
        boolean up = action == KeyEvent.ACTION_UP;
        if (search != null && search.hasFocus()) {
            if (key == KeyEvent.KEYCODE_BACK || key == KeyEvent.KEYCODE_BUTTON_B) {
                if (down && event.getRepeatCount() == 0) dismissKeyboard();
                return true;
            }
            if (down && (key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN
                    || key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                dismissKeyboard();
                return true;
            }
            if (key == KeyEvent.KEYCODE_BUTTON_A
                    || key == KeyEvent.KEYCODE_DPAD_CENTER
                    || key == KeyEvent.KEYCODE_ENTER) {
                if (down && event.getRepeatCount() == 0) {
                    dismissKeyboard();
                    ui.post(new Runnable() {
                        @Override public void run() { onControllerSelect(); }
                    });
                }
                return true;
            }
            return super.dispatchKeyEvent(event);
        }
        if (key == KeyEvent.KEYCODE_HOME) {
            if (up && !closing) {
                Haptics.key(this);
                dismissAnimated();
            }
            return true;
        }
        if (mapperMode && key == KeyEvent.KEYCODE_C) {
            if (rawControllerReady()) return true;
            handleDrawerShortcutKey(event);
            return true;
        }
        if (rawControllerReady() && isControllerNavKey(key)) {
            boolean systemBack = key == KeyEvent.KEYCODE_BACK
                    && (event.getSource()
                    & (InputDevice.SOURCE_GAMEPAD | InputDevice.SOURCE_JOYSTICK)) == 0;
            if (!systemBack) {
                // The raw socket path dispatches this event; consume it here so
                // the framework's default focus navigation cannot double-move.
                return true;
            }
        }
        if (ControllerNav.isSyntheticStickDpad(event)) return true;
        int dx = 0;
        int dy = 0;
        switch (key) {
            case KeyEvent.KEYCODE_DPAD_LEFT: dx = -1; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: dx = 1; break;
            case KeyEvent.KEYCODE_DPAD_UP: dy = -1; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: dy = 1; break;
            default: break;
        }
        if (dx != 0 || dy != 0) {
            if (down) {
                ControllerNav.noteExternalDpad(event);
                int steps = event.getRepeatCount() == 0 ? 1
                        : Math.min(5, 1 + event.getRepeatCount() / 2);
                onControllerDirection(dx, dy, steps);
            }
            return true;
        }
        if (key == KeyEvent.KEYCODE_BUTTON_A
                || key == KeyEvent.KEYCODE_DPAD_CENTER
                || key == KeyEvent.KEYCODE_ENTER) {
            if (down) {
                if (event.getRepeatCount() == 0 && !isStyleVisible() && !appMenuVisible()) {
                    controllerALongFired = false;
                    ui.removeCallbacks(controllerALongPress);
                    ui.postDelayed(controllerALongPress,
                            ViewConfiguration.getLongPressTimeout());
                }
            } else if (up) {
                ui.removeCallbacks(controllerALongPress);
                boolean longFired = controllerALongFired;
                controllerALongFired = false;
                if (!longFired) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            onControllerSelect();
                        }
                    });
                }
            }
            return true;
        }
        if (key == KeyEvent.KEYCODE_BUTTON_B) {
            if (down && event.getRepeatCount() == 0) {
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        onControllerBack();
                    }
                });
            }
            return true;
        }
        if (key == KeyEvent.KEYCODE_BACK) {
            if (up && event.getRepeatCount() == 0 && !closing) {
                if (isSubmenuVisible()) onControllerBack();
                else dismissAnimated();
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (search != null && search.hasFocus()) return super.dispatchGenericMotionEvent(event);
        if (event == null || event.getActionMasked() != MotionEvent.ACTION_MOVE) {
            return super.dispatchGenericMotionEvent(event);
        }
        int source = event.getSource();
        if ((source & InputDevice.SOURCE_JOYSTICK) == 0
                && (source & InputDevice.SOURCE_GAMEPAD) == 0) {
            return super.dispatchGenericMotionEvent(event);
        }
        // In non-mapper mode the window is non-focusable and PavoInputService's
        // raw socket path owns controller input. When mapper mode makes the
        // window focusable, only handle here if the raw daemon is not active.
        if (!mapperMode) return super.dispatchGenericMotionEvent(event);
        if (rawControllerReady()) {
            resetStickNavigation();
            return true;
        }
        float sx = event.getAxisValue(MotionEvent.AXIS_X);
        float sy = event.getAxisValue(MotionEvent.AXIS_Y);
        float right = StickScroll.rightY(event);
        if (Math.abs(right) < 0.12f) right = event.getAxisValue(MotionEvent.AXIS_Z);
        if (ControllerNav.externalDpadRecent()) {
            resetStickNavigation();
        } else {
            updateNavStick(sx, sy);
            updateNavFast(right);
        }
        return true;
    }

    private void resetStickNavigation() {
        navStickAxis = 0;
        navStickDir = -1;
        navStickHeld = -1;
        navFastDir = -1;
        navFastY = 0f;
        ui.removeCallbacks(navStickRepeat);
        ui.removeCallbacks(navFastRepeat);
    }

    void setMapperMode(boolean enabled) {
        mapperMode = enabled;
    }

    void setShortcutGrace(long millis) {
        ignoreShortcutUntil = SystemClock.uptimeMillis() + millis;
    }

    private void handleDrawerShortcutKey(KeyEvent event) {
        if (SystemClock.uptimeMillis() < ignoreShortcutUntil) return;
        int action = event.getAction();
        if (action == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0) {
                drawerShortcutDown = true;
                drawerShortcutLongFired = false;
                ui.removeCallbacks(drawerShortcutLongPress);
                ui.postDelayed(drawerShortcutLongPress,
                        ViewConfiguration.getLongPressTimeout());
            }
            return;
        }
        if (action == KeyEvent.ACTION_UP) {
            ui.removeCallbacks(drawerShortcutLongPress);
            boolean shortTap = drawerShortcutDown && !drawerShortcutLongFired;
            drawerShortcutDown = false;
            drawerShortcutLongFired = false;
            if (!shortTap) return;
            if (isStyleVisible()) {
                Haptics.key(this);
                hideStyleOverlay();
            } else {
                dismissAnimated();
            }
        }
    }

    private void updateNavStick(float sx, float sy) {
        float ax = Math.abs(sx);
        float ay = Math.abs(sy);
        if (ax < 0.40f && ay < 0.40f) {
            navStickAxis = 0;
            navStickDir = -1;
            navStickHeld = -1;
            ui.removeCallbacks(navStickRepeat);
            return;
        }
        if (navStickAxis == 0) {
            if (Math.max(ax, ay) < 0.62f) return;
            navStickAxis = ax >= ay ? 1 : 2;
        } else if (navStickAxis == 1) {
            if (ay > ax + 0.30f) navStickAxis = 2;
        } else if (ax > ay + 0.30f) {
            navStickAxis = 1;
        }
        float selected = navStickAxis == 1 ? ax : ay;
        if (selected < 0.58f) {
            navStickHeld = -1;
            navStickDir = -1;
            ui.removeCallbacks(navStickRepeat);
            return;
        }
        int dir = navStickAxis == 1 ? (sx < 0 ? 0 : 1) : (sy < 0 ? 2 : 3);
        if (dir != navStickDir) {
            navStickDir = dir;
            navStickX = sx;
            navStickY = sy;
            noteNavHold(dir);
            int dx = dir == 0 ? -1 : dir == 1 ? 1 : 0;
            int dy = dir == 2 ? -1 : dir == 3 ? 1 : 0;
            onControllerDirection(dx, dy);
        }
        if (dir != navStickHeld) {
            navStickHeld = dir;
            ui.removeCallbacks(navStickRepeat);
            ui.postDelayed(navStickRepeat, 160L);
        }
    }

    private void updateNavFast(float right) {
        if (Math.abs(right) < 0.30f) {
            navFastDir = -1;
            navFastY = 0f;
            ui.removeCallbacks(navFastRepeat);
            return;
        }
        navFastY = right;
        int dir = right < 0f ? 2 : 3;
        if (dir != navFastDir) {
            navFastDir = dir;
            onControllerScroll(dir == 2 ? -1 : 1, 1);
            ui.removeCallbacks(navFastRepeat);
            ui.postDelayed(navFastRepeat, 70L);
        }
    }

    private void noteNavHold(int dir) {
        if (navHoldDir != dir) {
            navHoldDir = dir;
            navHoldStartedAt = SystemClock.uptimeMillis();
        }
    }

    private int navRepeatSteps() {
        long held = SystemClock.uptimeMillis() - navHoldStartedAt;
        if (held < 250L) return 1;
        if (held < 700L) return 2;
        if (held < 1300L) return 3;
        return 5;
    }

    private long navRepeatDelay() {
        long held = SystemClock.uptimeMillis() - navHoldStartedAt;
        if (held < 250L) return 100L;
        if (held < 700L) return 60L;
        if (held < 1300L) return 35L;
        return 22L;
    }

    /** Keep a long held direction from flooding the haptic motor. */
    private void controllerTick() {
        long now = SystemClock.uptimeMillis();
        if (now - lastControllerHapticAt < 100L) return;
        lastControllerHapticAt = now;
        Haptics.tick(this);
    }

    private int favoriteVisibleCount() {
        return favoritesBox != null && favoritesBox.getVisibility() == View.VISIBLE
                ? favorites.size() : 0;
    }

    private int controllerCount() {
        return favoriteVisibleCount() + shownApps.size();
    }

    private Apps.Entry controllerEntryAt(int index) {
        int fav = favoriteVisibleCount();
        return index < fav ? favorites.get(index) : shownApps.get(index - fav);
    }

    private List<Apps.Entry> controllerEntries() {
        List<Apps.Entry> entries = new ArrayList<>();
        int fav = favoriteVisibleCount();
        for (int i = 0; i < fav; i++) entries.add(favorites.get(i));
        entries.addAll(shownApps);
        return entries;
    }

    private int indexOfControllerKey(String key) {
        if (key == null) return -1;
        int fav = favoriteVisibleCount();
        for (int i = 0; i < fav; i++) {
            if (key.equals(keyOf(favorites.get(i)))) return i;
        }
        for (int i = 0; i < shownApps.size(); i++) {
            if (key.equals(keyOf(shownApps.get(i)))) return fav + i;
        }
        return -1;
    }

    private static int indexOfKey(List<Apps.Entry> entries, String key) {
        if (key == null) return -1;
        for (int i = 0; i < entries.size(); i++) {
            if (key.equals(keyOf(entries.get(i)))) return i;
        }
        return -1;
    }

    private boolean appMenuVisible() {
        return appMenuOverlay != null && appMenuOverlay.getVisibility() == View.VISIBLE;
    }

    /** Start each new sidebar presentation with the first item selected. */
    void resetControllerFocus() {
        controllerSelection = false;
        controllerSelectionPending = false;
        selectedKey = null;
        updateVisibleSelection();
    }

    /** Prepare the list for D-pad navigation, selecting the first visible app. */
    void ensureControllerSelection() {
        if (closing || destroyed) return;
        if (controllerCount() == 0) {
            controllerSelectionPending = true;
            return;
        }
        controllerSelectionPending = false;
        if (!controllerSelection || indexOfControllerKey(selectedKey) < 0) {
            selectedKey = keyOf(controllerEntryAt(0));
        }
        controllerSelection = true;
        updateVisibleSelection();
        ensureSelectedVisible();
        Haptics.tick(this);
    }

    boolean isSubmenuVisible() {
        return isStyleVisible() || appMenuVisible();
    }

    /** Move one cell in the floating drawer; dx/dy are -1, 0 or 1. */
    boolean onControllerDirection(int dx, int dy) {
        return onControllerDirection(dx, dy, 1);
    }

    private int rowCellCount(int row, int favCount, int allCount, int cols, int favRows) {
        if (row < favRows) return Math.min(cols, favCount - row * cols);
        int allRow = row - favRows;
        return Math.min(cols, allCount - allRow * cols);
    }

    private int controllerIndexForCell(int row, int col, int favCount, int cols,
                                       int favRows) {
        if (row < favRows) return row * cols + col;
        int allRow = row - favRows;
        return favCount + allRow * cols + col;
    }

    /**
     * Move through the drawer, optionally skipping several cells for a held
     * controller direction. The favourites grid and the all-apps list are
     * navigated as two aligned sections so rows and shorter last rows clamp
     * correctly instead of bleeding across row boundaries.
     */
    boolean onControllerDirection(int dx, int dy, int steps) {
        if (closing || destroyed) return false;
        steps = Math.max(1, steps);
        if (isStyleVisible()) {
            if (dx != 0 || dy != 0) navigateStyle(dx != 0 ? dx : dy);
            return true;
        }
        if (appMenuVisible()) {
            if (dx != 0 || dy != 0) navigateAppMenu(dx != 0 ? dx : dy);
            return true;
        }
        int count = controllerCount();
        if (count == 0) return false;
        if (!controllerSelection || indexOfControllerKey(selectedKey) < 0) {
            // The first directional press only establishes the selection, so the
            // top app is not skipped.
            selectedKey = keyOf(controllerEntryAt(0));
            controllerSelection = true;
            updateVisibleSelection();
            ensureSelectedVisible();
            return true;
        }
        int favCount = favoriteVisibleCount();
        int allCount = shownApps.size();
        int cols = Math.max(1, columns);
        int favRows = (favCount + cols - 1) / cols;
        int allRows = (allCount + cols - 1) / cols;
        int totalRows = favRows + allRows;
        if (totalRows == 0) return true;

        int idx = indexOfControllerKey(selectedKey);
        if (idx < 0) idx = 0;
        int row;
        int col;
        if (idx < favCount) {
            row = idx / cols;
            col = idx % cols;
        } else {
            int a = idx - favCount;
            row = favRows + a / cols;
            col = a % cols;
        }
        if (dx != 0) {
            for (int s = 0; s < steps; s++) {
                int cells = rowCellCount(row, favCount, allCount, cols, favRows);
                if (cells <= 0) break;
                int next = Math.max(0, Math.min(cells - 1, col + dx));
                if (next == col) break;
                col = next;
            }
        } else if (dy != 0) {
            int targetRow = Math.max(0, Math.min(totalRows - 1, row + dy * steps));
            int cells = rowCellCount(targetRow, favCount, allCount, cols, favRows);
            if (cells > 0) {
                row = targetRow;
                col = Math.max(0, Math.min(col, cells - 1));
            }
        }
        int newIndex = controllerIndexForCell(row, col, favCount, cols, favRows);
        if (newIndex < 0 || newIndex >= count) return true;
        String newKey = keyOf(controllerEntryAt(newIndex));
        if (newKey != null && !newKey.equals(selectedKey)) {
            selectedKey = newKey;
            updateVisibleSelection();
            ensureSelectedVisible();
            controllerTick();
        }
        return true;
    }

    /** Right-stick scrolling moves the list without changing the selection. */
    boolean onControllerScroll(int dy, int steps) {
        if (closing || destroyed || dy == 0 || list == null) return false;
        if (list.getCount() <= 0) return true;
        int s = Math.max(1, steps);
        int distance = Math.round(Ui.dp(context, 52) * s);
        int delta = dy > 0 ? distance : -distance;
        try {
            list.scrollListBy(delta);
        } catch (Throwable ignored) {
        }
        return true;
    }

    /** Long-press A on the selected app opens its context menu. */
    boolean onControllerLongSelect() {
        if (closing || destroyed) return false;
        if (isStyleVisible() || appMenuVisible()) return false;
        ensureControllerSelection();
        int pos = indexOfControllerKey(selectedKey);
        if (pos < 0) return false;
        Haptics.longPress(this);
        showAppMenu(controllerEntryAt(pos));
        return true;
    }

    /** Activate the selected app (A button). */
    boolean onControllerSelect() {
        if (closing || destroyed) return false;
        if (isStyleVisible()) {
            activateStyleNav();
            return true;
        }
        if (appMenuVisible()) {
            activateAppMenuNav();
            return true;
        }
        if (!controllerSelection || indexOfControllerKey(selectedKey) < 0) {
            ensureControllerSelection();
        }
        int pos = indexOfControllerKey(selectedKey);
        if (pos < 0) return false;
        launchEntry(controllerEntryAt(pos));
        return true;
    }

    /** Back/B: close a submenu first, then the whole drawer. */
    boolean onControllerBack() {
        if (isStyleVisible()) {
            Haptics.key(this);
            hideStyleOverlay();
            return true;
        }
        if (appMenuVisible()) {
            Haptics.key(this);
            if (appMenuOverlay != null) appMenuOverlay.setVisibility(View.GONE);
            return true;
        }
        dismissAnimated();
        return true;
    }

    private void navigateStyle(int step) {
        if (styleNavItems.isEmpty()) return;
        if (styleNavIndex < 0) styleNavIndex = 0;
        else styleNavIndex = (styleNavIndex + (step < 0 ? -1 : 1)
                + styleNavItems.size()) % styleNavItems.size();
        showStyleNavFocus();
        Haptics.tick(this);
    }

    private void activateStyleNav() {
        if (styleNavItems.isEmpty()) return;
        if (styleNavIndex < 0) styleNavIndex = 0;
        showStyleNavFocus();
        styleNavItems.get(styleNavIndex).performClick();
    }

    private void showStyleNavFocus() {
        if (styleNavRing == null || styleNavIndex < 0 || styleNavIndex >= styleNavItems.size()) {
            if (styleNavRing != null) styleNavRing.setBounds(0, 0, 0, 0);
            return;
        }
        final View target = styleNavItems.get(styleNavIndex);
        positionFocusRing(styleNavRing, stylePanel, target);
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (isStyleVisible()) positionFocusRing(styleNavRing, stylePanel, target);
            }
        });
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (isStyleVisible()) positionFocusRing(styleNavRing, stylePanel, target);
            }
        }, 80);
    }

    private void navigateAppMenu(int step) {
        if (appMenuNavItems.isEmpty()) return;
        if (appMenuNavIndex < 0) appMenuNavIndex = 0;
        else appMenuNavIndex = (appMenuNavIndex + (step < 0 ? -1 : 1)
                + appMenuNavItems.size()) % appMenuNavItems.size();
        showAppMenuNavFocus();
        Haptics.tick(this);
    }

    private void activateAppMenuNav() {
        if (appMenuNavItems.isEmpty()) return;
        if (appMenuNavIndex < 0) appMenuNavIndex = 0;
        showAppMenuNavFocus();
        appMenuNavItems.get(appMenuNavIndex).performClick();
    }

    private void showAppMenuNavFocus() {
        if (appMenuNavRing == null || appMenuNavIndex < 0
                || appMenuNavIndex >= appMenuNavItems.size()) {
            if (appMenuNavRing != null) appMenuNavRing.setBounds(0, 0, 0, 0);
            return;
        }
        final View target = appMenuNavItems.get(appMenuNavIndex);
        positionFocusRing(appMenuNavRing, appMenuPanel, target);
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (appMenuVisible()) positionFocusRing(appMenuNavRing, appMenuPanel, target);
            }
        });
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (appMenuVisible()) positionFocusRing(appMenuNavRing, appMenuPanel, target);
            }
        }, 80);
    }

    private void positionFocusRing(FocusRingDrawable ring, View root, View target) {
        if (ring == null || root == null || target == null || target.getWidth() <= 0
                || target.getHeight() <= 0) {
            if (ring != null) {
                ring.setBounds(0, 0, 0, 0);
                ring.invalidateSelf();
            }
            return;
        }
        int[] rootLoc = new int[2];
        int[] targetLoc = new int[2];
        root.getLocationOnScreen(rootLoc);
        target.getLocationOnScreen(targetLoc);
        int pad = Ui.dp(context, 2);
        int left = targetLoc[0] - rootLoc[0] - pad;
        int top = targetLoc[1] - rootLoc[1] - pad;
        ring.setBounds(left, top,
                left + target.getWidth() + pad * 2, top + target.getHeight() + pad * 2);
        ring.setRingRadius(FocusRingView.radiusFor(target, context));
        ring.invalidateSelf();
    }

    /** Scroll the all-apps list just enough to show the selected row, once. */
    private void ensureSelectedVisible() {
        if (list == null || selectedKey == null) return;
        int fav = favoriteVisibleCount();
        int idx = indexOfControllerKey(selectedKey);
        if (idx < 0 || idx < fav) return;
        int cols = Math.max(1, columns);
        int allRow = (idx - fav) / cols;
        int count = list.getCount();
        if (count <= 0 || allRow < 0 || allRow >= count) return;
        if (list.getHeight() <= 0) {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    if (!closing && !destroyed) ensureSelectedVisible();
                }
            });
            return;
        }
        int first = list.getFirstVisiblePosition();
        View child = list.getChildAt(allRow - first);
        int safeTop = list.getPaddingTop();
        int safeBottom = list.getHeight() - list.getPaddingBottom();
        if (child != null && child.getTop() >= safeTop && child.getBottom() <= safeBottom) {
            return;
        }
        if (allRow >= count - 1) {
            if (list.getLastVisiblePosition() == count - 1
                    && (child == null || child.getBottom() <= list.getHeight())) {
                return;
            }
            list.setSelection(count - 1);
            return;
        }
        if (child == null) {
            list.setSelectionFromTop(allRow, safeTop);
        } else if (child.getTop() < safeTop) {
            list.setSelectionFromTop(allRow, safeTop);
        } else if (child.getBottom() > safeBottom) {
            list.setSelectionFromTop(allRow, safeBottom - child.getHeight());
        }
    }

    private void updateVisibleSelection() {
        updateChildSelection(favoritesBox);
        if (list != null) {
            for (int i = 0; i < list.getChildCount(); i++) {
                updateChildSelection(list.getChildAt(i));
            }
        }
    }

    private void updateChildSelection(View v) {
        if (v == null) return;
        Object tag = v.getTag();
        if (tag instanceof AppCell) {
            AppCell h = (AppCell) tag;
            if (h.entry == null) return;
            boolean selected = controllerSelection && selectedKey != null
                    && selectedKey.equals(keyOf(h.entry));
            if (selected != h.selected) {
                h.selected = selected;
                applyCellSelected(h, selected, labelFor(h.entry));
            }
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) v;
            for (int i = 0; i < group.getChildCount(); i++) {
                updateChildSelection(group.getChildAt(i));
            }
        }
    }

    private void refreshControllerSelection() {
        updateVisibleSelection();
    }

    // ------------------------------------------------------------------
    // Rows
    // ------------------------------------------------------------------

    private static final class AppCell {
        LinearLayout cell;
        BuiltinIconView icon;
        TextView label;
        Apps.Entry entry;
        boolean selected;
    }

    private static final class RowHolder {
        int columns;
        LinearLayout row;
        View[] cells;
    }

    private Bitmap iconFor(Apps.Entry e) {
        return IconShape.apply(rawIconFor(e), prefs.iconShape());
    }

    private Bitmap rawIconFor(Apps.Entry e) {
        if (isBuiltinPkg(e.pkg) && e.icon != null) return e.icon;
        Item item = Item.app(e.pkg, e.activity);
        Bitmap themed = store.iconFor(item);
        if (themed == null && iconPack != null) {
            themed = iconPack.iconFor(e.pkg, e.activity);
        }
        if (themed != null) return themed;
        if (e.icon != null) return e.icon;
        return Apps.letterTile(labelFor(e), Math.max(Ui.dp(context, 24), iconPx));
    }

    private View createAppCell() {
        final LinearLayout cell = new LinearLayout(context);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER);
        cell.setPadding(Ui.dp(context, 5), Ui.dp(context, 5),
                Ui.dp(context, 5), Ui.dp(context, 5));
        cell.setMinimumHeight(Ui.dp(context, 48));
        cell.setClickable(true);
        cell.setFocusable(true);

        final AppCell holder = new AppCell();
        holder.cell = cell;

        BuiltinIconView icon = new BuiltinIconView(context);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        cell.addView(icon, new LinearLayout.LayoutParams(iconPx, iconPx));
        holder.icon = icon;

        TextView label = new TextView(context);
        label.setTextColor(0xFFFFFFFF);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        label.setGravity(Gravity.CENTER);
        label.setShadowLayer(Ui.dpf(context, 2.5f), 0, Ui.dpf(context, 1), 0xCC000000);
        label.setSingleLine(true);
        label.setMaxLines(1);
        label.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = Ui.dp(context, 3);
        cell.addView(label, llp);
        holder.label = label;

        cell.setTag(holder);
        cell.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (holder.entry != null) launchEntry(holder.entry);
            }
        });
        cell.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                if (holder.entry == null) return false;
                Haptics.longPress(v);
                beginAppDrag(holder.entry, v);
                return true;
            }
        });
        cell.setOnTouchListener(new OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (draggingEntry == null || draggingCell != v) return false;
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_MOVE:
                        moveAppDrag(event.getRawX(), event.getRawY());
                        return true;
                    case MotionEvent.ACTION_UP:
                        finishAppDrag(event.getRawX(), event.getRawY());
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        cancelAppDrag();
                        return true;
                    default:
                        return true;
                }
            }
        });
        return cell;
    }

    private void bindAppCell(View cellView, Apps.Entry e) {
        Object tag = cellView == null ? null : cellView.getTag();
        if (!(tag instanceof AppCell)) return;
        AppCell h = (AppCell) tag;
        h.entry = e;
        if (e == null) {
            h.cell.setVisibility(View.INVISIBLE);
            h.icon.setVisibility(View.INVISIBLE);
            h.label.setVisibility(View.INVISIBLE);
            h.cell.setClickable(false);
            h.cell.setFocusable(false);
            h.cell.setContentDescription(null);
            h.selected = false;
            h.cell.setBackground(null);
            return;
        }
        h.cell.setVisibility(View.VISIBLE);
        h.cell.setClickable(true);
        h.cell.setFocusable(true);
        boolean showLabels = prefs.drawerLabels();
        h.icon.setVisibility(View.VISIBLE);
        ViewGroup.LayoutParams ilp = h.icon.getLayoutParams();
        if (ilp != null && (ilp.width != iconPx || ilp.height != iconPx)) {
            ilp.width = iconPx;
            ilp.height = iconPx;
            h.icon.setLayoutParams(ilp);
        }
        h.icon.setImageBitmap(iconFor(e));
        h.icon.setBuiltInPackage(isBuiltinPkg(e.pkg) ? e.pkg : null);
        String labelText = labelFor(e);
        if (showLabels) {
            h.label.setVisibility(View.VISIBLE);
            if (!labelText.contentEquals(h.label.getText())) h.label.setText(labelText);
            ViewGroup.LayoutParams llp = h.label.getLayoutParams();
            if (llp instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams l = (LinearLayout.LayoutParams) llp;
                if (l.topMargin != Ui.dp(context, 3)) {
                    l.topMargin = Ui.dp(context, 3);
                    h.label.setLayoutParams(l);
                }
            }
        } else {
            h.label.setVisibility(View.GONE);
        }
        int minHeight = Math.max(Ui.dp(context, 48),
                iconPx + Ui.dp(context, showLabels ? 30 : 12));
        if (h.cell.getMinimumHeight() != minHeight) h.cell.setMinimumHeight(minHeight);
        boolean selected = controllerSelection && selectedKey != null
                && selectedKey.equals(keyOf(e));
        h.selected = selected;
        applyCellSelected(h, selected, labelText);
    }

    private void applyCellSelected(AppCell h, boolean selected, String labelText) {
        h.cell.setSelected(selected);
        h.cell.setBackground(selected
                ? Ui.focusRing(context, Ui.dpf(context, 12))
                : Ui.ripple(context, Ui.dpf(context, 12)));
        h.cell.setContentDescription(labelText);
        try {
            h.cell.setStateDescription(Loc.s(context,
                    selected ? "Selected" : "Not selected"));
        } catch (Throwable ignored) {
        }
    }

    private void beginAppDrag(Apps.Entry e, View cell) {
        if (closing || e == null) return;
        cancelAppDrag();
        draggingEntry = e;
        draggingCell = cell;
        dragOverFavorites = false;
        if (cell.getParent() != null) {
            cell.getParent().requestDisallowInterceptTouchEvent(true);
        }
        cell.setAlpha(0.3f);
        int size = Math.max(Ui.dp(context, 48), iconPx);
        dragGhost = new ImageView(context);
        dragGhost.setScaleType(ImageView.ScaleType.FIT_CENTER);
        dragGhost.setImageBitmap(iconFor(e));
        dragGhost.setAlpha(0.96f);
        dragGhost.setElevation(Ui.dpf(context, 20));
        addView(dragGhost, new FrameLayout.LayoutParams(size, size));
        dragGhost.bringToFront();
        int[] cl = new int[2];
        cell.getLocationOnScreen(cl);
        int[] rl = new int[2];
        getLocationOnScreen(rl);
        dragGhost.setX(cl[0] + cell.getWidth() / 2f - rl[0] - size / 2f);
        dragGhost.setY(cl[1] + cell.getHeight() / 2f - rl[1] - size / 2f);
        setFavoritesHighlight(false);
    }

    private void moveAppDrag(float rawX, float rawY) {
        if (dragGhost == null) return;
        int[] rl = new int[2];
        getLocationOnScreen(rl);
        dragGhost.setX(rawX - rl[0] - dragGhost.getWidth() / 2f);
        dragGhost.setY(rawY - rl[1] - dragGhost.getHeight() / 2f);
        boolean over = isOverFavorites(rawX, rawY);
        if (over != dragOverFavorites) {
            dragOverFavorites = over;
            setFavoritesHighlight(over);
            if (over) Haptics.hover(dragGhost);
        }
    }

    private void finishAppDrag(float rawX, float rawY) {
        Apps.Entry e = draggingEntry;
        boolean over = isOverFavorites(rawX, rawY);
        cancelAppDrag();
        if (!over || e == null || isFavorite(e)) return;
        if (favorites.size() >= FAVORITE_SLOTS) {
            LToast.makeText(context, "Favorites are limited to four apps",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        favorites.add(e);
        saveFavorites();
        Haptics.drop(this);
        refreshContent();
    }

    private void cancelAppDrag() {
        if (dragGhost != null) {
            if (dragGhost.getParent() instanceof ViewGroup) {
                ((ViewGroup) dragGhost.getParent()).removeView(dragGhost);
            }
            dragGhost = null;
        }
        if (draggingCell != null) draggingCell.setAlpha(1f);
        draggingCell = null;
        draggingEntry = null;
        dragOverFavorites = false;
        setFavoritesHighlight(false);
    }

    private boolean isOverFavorites(float rawX, float rawY) {
        if (favoritesBox == null || favoritesBox.getVisibility() != View.VISIBLE) {
            return false;
        }
        int[] loc = new int[2];
        favoritesBox.getLocationOnScreen(loc);
        return rawX >= loc[0] && rawX <= loc[0] + favoritesBox.getWidth()
                && rawY >= loc[1] && rawY <= loc[1] + favoritesBox.getHeight();
    }

    private void setFavoritesHighlight(boolean highlighted) {
        if (favoritesBox == null) return;
        favoritesBox.setBackground(highlighted
                ? Ui.rounded(0x332E9BD6, Ui.dpf(context, 12), accent(), Ui.dpf(context, 1))
                : null);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (draggingEntry != null) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_MOVE:
                    moveAppDrag(ev.getRawX(), ev.getRawY());
                    return true;
                case MotionEvent.ACTION_UP:
                    finishAppDrag(ev.getRawX(), ev.getRawY());
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    cancelAppDrag();
                    return true;
                default:
                    return true;
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    private final class DrawerAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            int count = shownApps.size();
            return columns == 1 ? count : (count + 1) / 2;
        }

        @Override
        public Object getItem(int position) {
            return position;
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row;
            RowHolder holder;
            if (convertView instanceof LinearLayout
                    && convertView.getTag() instanceof RowHolder
                    && ((RowHolder) convertView.getTag()).columns == columns) {
                row = (LinearLayout) convertView;
                holder = (RowHolder) row.getTag();
            } else {
                row = new LinearLayout(context);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBaselineAligned(false);
                holder = new RowHolder();
                holder.columns = columns;
                holder.row = row;
                holder.cells = new View[columns];
                for (int c = 0; c < columns; c++) {
                    View cell = createAppCell();
                    holder.cells[c] = cell;
                    row.addView(cell, new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                }
                row.setTag(holder);
            }
            int first = position * columns;
            for (int c = 0; c < columns; c++) {
                int index = first + c;
                bindAppCell(holder.cells[c],
                        index < shownApps.size() ? shownApps.get(index) : null);
            }
            return row;
        }
    }
}
