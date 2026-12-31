package com.ben.pavo;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Display;

import java.util.Locale;
import java.util.TreeSet;

/** Privileged display controls for the built-in Display app. */
final class DisplayTuner {

    private DisplayTuner() {
    }

    private static final String KEY_MIN_REFRESH = "min_refresh_rate";
    private static final String KEY_PEAK_REFRESH = "peak_refresh_rate";
    private static final String KEY_AUTO_BRIGHTNESS_ADJ = "screen_auto_brightness_adj";
    private static final String KEY_NIGHT_ACTIVATED = "night_display_activated";
    private static final String KEY_NIGHT_TEMP = "night_display_color_temperature";
    private static final String NEUTRAL_COLOR_KEY = "100:6500:100:100:100";
    private static final float[] IDENTITY_MATRIX = {
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
    };

    static final class Snapshot {
        int width;
        int height;
        int nativeWidth;
        int nativeHeight;
        int densityDpi;
        float refresh;
        String hdr = "SDR";
        int minRefresh;
        int peakRefresh;
        boolean refreshAuto = true;
        int brightness;
        int brightnessMin = 1;
        int brightnessMax = 255;
        int brightnessPercent = 50;
        boolean autoBrightness;
        boolean nightLight;
        int nightTemperature = 4000;
        boolean autoRotate;
        int rotation;
        boolean naturalLandscape;
        int[] refreshRates = new int[]{60, 120};
        int[] hdrTypes = new int[0];
        float nativeAspect = 16f / 9f;
    }

    static boolean available() {
        return PerfTuner.Root.ensure();
    }

    static Snapshot read(Context context) {
        Snapshot s = new Snapshot();
        if (context == null) return s;
        int bMin = brightnessMin(context);
        int bMax = brightnessMax(context);
        s.brightnessMin = bMin;
        s.brightnessMax = bMax;
        try {
            DisplayManager dm = (DisplayManager) context.getSystemService(
                    Context.DISPLAY_SERVICE);
            Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (display != null) {
                Point size = new Point();
                display.getRealSize(size);
                s.width = size.x;
                s.height = size.y;
                DisplayMetrics metrics = new DisplayMetrics();
                display.getRealMetrics(metrics);
                s.densityDpi = metrics.densityDpi;
                s.refresh = display.getRefreshRate();
                s.hdr = hdrLabel(context, display);
                int maxW = 0;
                int maxH = 0;
                TreeSet<Integer> rates = new TreeSet<>();
                for (Display.Mode mode : display.getSupportedModes()) {
                    int mw = Math.max(mode.getPhysicalWidth(), mode.getPhysicalHeight());
                    int mh = Math.min(mode.getPhysicalWidth(), mode.getPhysicalHeight());
                    if (mw * mh > maxW * maxH) {
                        maxW = mw;
                        maxH = mh;
                    }
                    int hz = Math.round(mode.getRefreshRate());
                    if (hz >= 30) rates.add(hz);
                }
                s.nativeWidth = maxW;
                s.nativeHeight = maxH;
                if (maxW > 0 && maxH > 0) {
                    s.nativeAspect = Math.max(maxW, maxH) / (float) Math.min(maxW, maxH);
                }
                try {
                    if (display.getHdrCapabilities() != null) {
                        int[] types = display.getHdrCapabilities().getSupportedHdrTypes();
                        if (types != null) s.hdrTypes = types;
                    }
                } catch (Throwable ignored) {
                }
                // Mode width/height reflects the panel's natural orientation,
                // unlike the max/min portrait-safe helpers above.
                Display.Mode currentMode = display.getMode();
                s.naturalLandscape = currentMode != null
                        && currentMode.getPhysicalWidth() > currentMode.getPhysicalHeight();
                if (!rates.isEmpty()) {
                    s.refreshRates = new int[rates.size()];
                    int i = 0;
                    for (int hz : rates) s.refreshRates[i++] = hz;
                }
            }
        } catch (Throwable ignored) {
        }
        int fallbackPeak = s.refreshRates.length == 0
                ? 60 : s.refreshRates[s.refreshRates.length - 1];
        try {
            ContentResolver cr = context.getContentResolver();
            int minRaw = Settings.System.getInt(cr, KEY_MIN_REFRESH, -1);
            int peakRaw = Settings.System.getInt(cr, KEY_PEAK_REFRESH, -1);
            s.minRefresh = minRaw > 0 ? minRaw : 0;
            s.peakRefresh = peakRaw > 0 ? peakRaw : fallbackPeak;
            s.refreshAuto = minRaw <= 0 && peakRaw <= 0;
        } catch (Throwable ignored) {
        }
        try {
            ContentResolver cr = context.getContentResolver();
            int raw = Settings.System.getInt(cr,
                    Settings.System.SCREEN_BRIGHTNESS, 128);
            raw = Math.max(0, Math.min(255, raw));
            raw = Math.max(bMin, Math.min(bMax, raw));
            s.brightness = raw;
            s.brightnessPercent = brightnessPercentForRaw(context, raw);
            s.autoBrightness = Settings.System.getInt(cr,
                    Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
                    == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC;
        } catch (Throwable ignored) {
        }
        try {
            ContentResolver cr = context.getContentResolver();
            s.nightLight = Settings.Secure.getInt(cr, KEY_NIGHT_ACTIVATED, 0) != 0;
            s.nightTemperature = Settings.Secure.getInt(cr, KEY_NIGHT_TEMP, 4000);
        } catch (Throwable ignored) {
        }
        try {
            ContentResolver cr = context.getContentResolver();
            s.autoRotate = Settings.System.getInt(cr,
                    Settings.System.ACCELEROMETER_ROTATION, 1) != 0;
            s.rotation = Settings.System.getInt(cr,
                    Settings.System.USER_ROTATION, 0);
        } catch (Throwable ignored) {
        }
        return s;
    }

    private static String hdrLabel(Context context, Display display) {
        try {
            if (display.isHdr()) {
                int[] types = display.getHdrCapabilities() == null
                        ? null : display.getHdrCapabilities().getSupportedHdrTypes();
                return types == null || types.length == 0 ? Loc.s(context, "HDR")
                        : Loc.s(context, "HDR") + " · " + types.length
                        + " " + Loc.s(context, " types");
            }
        } catch (Throwable ignored) {
        }
        return "SDR";
    }

    // ------------------------------------------------------------------
    // Brightness
    // ------------------------------------------------------------------

    static int brightnessMin(Context context) {
        int min = 1;
        try {
            Resources res = Resources.getSystem();
            int id = res.getIdentifier(
                    "config_screenBrightnessSettingMinimum", "integer", "android");
            if (id > 0) min = res.getInteger(id);
        } catch (Throwable ignored) {
        }
        return Math.max(1, Math.min(254, min));
    }

    static int brightnessMax(Context context) {
        int min = brightnessMin(context);
        int max = 255;
        try {
            Resources res = Resources.getSystem();
            int id = res.getIdentifier(
                    "config_screenBrightnessSettingMaximum", "integer", "android");
            if (id > 0) max = res.getInteger(id);
        } catch (Throwable ignored) {
        }
        if (max <= min) max = 255;
        return Math.max(min + 1, Math.min(255, max));
    }

    static int brightnessRawForPercent(Context context, int percent) {
        int p = Math.max(0, Math.min(100, percent));
        int min = brightnessMin(context);
        int max = brightnessMax(context);
        if (p <= 0) return min;
        long raw = Math.round(min + (max - min) * (p / 100.0));
        return (int) Math.max(min, Math.min(max, raw));
    }

    static int brightnessPercentForRaw(Context context, int raw) {
        int min = brightnessMin(context);
        int max = brightnessMax(context);
        int r = Math.max(min, Math.min(max, raw));
        int p = Math.round((r - min) * 100f / Math.max(1, max - min));
        return Math.max(1, Math.min(100, p));
    }

    static boolean isAutoBrightness(Context context) {
        if (context == null) return false;
        try {
            return Settings.System.getInt(context.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
                    == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Sets manual brightness while preserving an existing automatic mode.
     * When auto brightness is on, the relative auto adjustment is updated and
     * the mode is left untouched rather than being permanently forced to 0.
     */
    static boolean setBrightness(Context context, int percent) {
        if (context == null) return false;
        int raw = brightnessRawForPercent(context, percent);
        if (!isAutoBrightness(context)) {
            return putSettingChecked("system", Settings.System.SCREEN_BRIGHTNESS,
                    String.valueOf(raw));
        }
        int p = Math.max(1, Math.min(100, percent));
        float adj = Math.max(-0.80f, Math.min(0.80f,
                ((p - 50f) / 50f) * 0.80f));
        String adjText = String.format(Locale.US, "%.4f", adj);
        String oldBrightness = readSetting("system", Settings.System.SCREEN_BRIGHTNESS);
        String oldAdj = readSetting("system", KEY_AUTO_BRIGHTNESS_ADJ);
        String markerB = "__PAVO_B__";
        String markerA = "__PAVO_A__";
        String cmd = "settings put system " + Settings.System.SCREEN_BRIGHTNESS + " " + raw
                + " && settings put system " + KEY_AUTO_BRIGHTNESS_ADJ + " " + adjText
                + " && printf '" + markerB + "%s\\n' \"$(settings get system "
                + Settings.System.SCREEN_BRIGHTNESS + ")\""
                + " && printf '" + markerA + "%s\\n' \"$(settings get system "
                + KEY_AUTO_BRIGHTNESS_ADJ + ")\"";
        String out = runMarked(cmd, 3000L);
        boolean ok = rcOk(out)
                && valueMatches(markedValue(out, markerB), String.valueOf(raw))
                && valueMatches(markedValue(out, markerA), adjText);
        if (!ok) {
            restoreSetting("system", Settings.System.SCREEN_BRIGHTNESS, oldBrightness);
            restoreSetting("system", KEY_AUTO_BRIGHTNESS_ADJ, oldAdj);
        }
        return ok;
    }

    static boolean setBrightness(int percent) {
        return setBrightness(appContext(), percent);
    }

    static boolean setAutoBrightness(Context context, boolean on) {
        if (context == null) return false;
        return putSettingChecked("system", Settings.System.SCREEN_BRIGHTNESS_MODE,
                on ? String.valueOf(Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
                        : String.valueOf(Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL));
    }

    static boolean setAutoBrightness(boolean on) {
        return setAutoBrightness(appContext(), on);
    }

    // ------------------------------------------------------------------
    // Refresh
    // ------------------------------------------------------------------

    private static TreeSet<Integer> supportedRefreshRates(Context context) {
        TreeSet<Integer> rates = new TreeSet<>();
        if (context == null) return rates;
        try {
            DisplayManager dm = (DisplayManager) context.getSystemService(
                    Context.DISPLAY_SERVICE);
            Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (display != null) {
                for (Display.Mode mode : display.getSupportedModes()) {
                    int hz = Math.round(mode.getRefreshRate());
                    if (hz >= 30) rates.add(hz);
                }
            }
        } catch (Throwable ignored) {
        }
        return rates;
    }

    /**
     * Auto deletes the min/peak overrides so the framework picks its default.
     * A fixed choice sets min to 0 and caps peak at a validated panel rate,
     * rather than pinning both to the same value.
     */
    static boolean setRefresh(Context context, int hz, boolean auto) {
        if (context == null) return false;
        if (auto) {
            boolean a = deleteSettingChecked("system", KEY_MIN_REFRESH);
            boolean b = deleteSettingChecked("system", KEY_PEAK_REFRESH);
            return a && b;
        }
        if (hz < 30 || hz > 360) return false;
        TreeSet<Integer> rates = supportedRefreshRates(context);
        int chosen = -1;
        if (!rates.isEmpty()) {
            for (int rate : rates) {
                if (Math.abs(rate - hz) <= 1) {
                    chosen = rate;
                    break;
                }
            }
            if (chosen < 0) return false;
        } else {
            chosen = hz;
        }
        String oldMin = readSetting("system", KEY_MIN_REFRESH);
        String oldPeak = readSetting("system", KEY_PEAK_REFRESH);
        boolean minOk = putSettingChecked("system", KEY_MIN_REFRESH, "0");
        boolean peakOk = minOk && putSettingChecked("system", KEY_PEAK_REFRESH,
                String.valueOf(chosen));
        if (!peakOk) {
            restoreSetting("system", KEY_MIN_REFRESH, oldMin);
            restoreSetting("system", KEY_PEAK_REFRESH, oldPeak);
        }
        return minOk && peakOk;
    }

    // ------------------------------------------------------------------
    // Resolution / density / rotation
    // ------------------------------------------------------------------

    private static boolean naturalLandscape(Context context) {
        if (context == null) return false;
        try {
            DisplayManager dm = (DisplayManager) context.getSystemService(
                    Context.DISPLAY_SERVICE);
            Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (display != null) {
                Display.Mode currentMode = display.getMode();
                if (currentMode != null) {
                    return currentMode.getPhysicalWidth()
                            > currentMode.getPhysicalHeight();
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** Returns {longSide, shortSide} of the panel in pixels. */
    private static int[] nativeBounds(Context context) {
        int maxLong = 0;
        int maxShort = 0;
        if (context != null) {
            try {
                DisplayManager dm = (DisplayManager) context.getSystemService(
                        Context.DISPLAY_SERVICE);
                Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
                if (display != null) {
                    for (Display.Mode mode : display.getSupportedModes()) {
                        int lw = Math.max(mode.getPhysicalWidth(), mode.getPhysicalHeight());
                        int lh = Math.min(mode.getPhysicalWidth(), mode.getPhysicalHeight());
                        maxLong = Math.max(maxLong, lw);
                        maxShort = Math.max(maxShort, lh);
                    }
                    if (maxLong <= 0 || maxShort <= 0) {
                        Point size = new Point();
                        display.getRealSize(size);
                        maxLong = Math.max(size.x, size.y);
                        maxShort = Math.min(size.x, size.y);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return new int[]{maxLong, maxShort};
    }

    /**
     * Set the logical resolution. Dimensions are clamped to the panel bounds
     * and ordered according to the panel's natural orientation for wm size.
     */
    static boolean setResolution(Context context, int width, int height) {
        if (context == null) return false;
        if (width <= 0 || height <= 0) return resetResolution(context);
        int longSide = Math.max(width, height);
        int shortSide = Math.min(width, height);
        int[] bounds = nativeBounds(context);
        int maxLong = bounds[0];
        int maxShort = bounds[1];
        if (maxLong > 0 && maxShort > 0) {
            float scale = 1f;
            if (longSide > maxLong) {
                scale = Math.min(scale, maxLong / (float) longSide);
            }
            if (shortSide > maxShort) {
                scale = Math.min(scale, maxShort / (float) shortSide);
            }
            if (scale < 1f) {
                longSide = Math.max(1, Math.round(longSide * scale));
                shortSide = Math.max(1, Math.round(shortSide * scale));
            }
        }
        if (longSide < 1 || shortSide < 1) return false;
        if (shortSide > longSide) {
            int tmp = shortSide;
            shortSide = longSide;
            longSide = tmp;
        }
        boolean landscape = naturalLandscape(context);
        int w = landscape ? longSide : shortSide;
        int h = landscape ? shortSide : longSide;
        String size = w + "x" + h;
        String marker = "__PAVO_WM__";
        String cmd = "wm size " + size
                + " && printf '" + marker + "%s\\n' \"$(wm size)\"";
        String out = runMarked(cmd, 3500L);
        if (!rcOk(out)) return false;
        return out.contains(marker) && out.contains("Override size: " + size);
    }

    static boolean setResolution(int width, int height) {
        return setResolution(appContext(), width, height);
    }

    static boolean resetResolution() {
        return resetResolution(appContext());
    }

    static boolean resetResolution(Context context) {
        if (context == null) return false;
        String marker = "__PAVO_WM__";
        String cmd = "wm size reset && printf '" + marker + "%s\\n' \"$(wm size)\"";
        String out = runMarked(cmd, 3000L);
        if (!rcOk(out) || !out.contains(marker)) return false;
        int before = out.indexOf(marker);
        String text = out.substring(before + marker.length());
        return !text.contains("Override size:")
                || text.contains("Override size: null")
                || text.contains("Override size: 0x0");
    }

    static boolean setDensity(Context context, int dpi) {
        if (context == null) return false;
        if (dpi <= 0) return resetDensity(context);
        int value = Math.max(120, Math.min(640, dpi));
        String marker = "__PAVO_DPI__";
        String cmd = "wm density " + value
                + " && printf '" + marker + "%s\\n' \"$(wm density)\"";
        String out = runMarked(cmd, 3000L);
        if (!rcOk(out)) return false;
        return out.contains(marker) && out.contains("Override density: " + value);
    }

    static boolean resetDensity(Context context) {
        if (context == null) return false;
        String marker = "__PAVO_DPI__";
        String cmd = "wm density reset && printf '" + marker + "%s\\n' \"$(wm density)\"";
        String out = runMarked(cmd, 3000L);
        if (!rcOk(out) || !out.contains(marker)) return false;
        int before = out.indexOf(marker);
        String text = out.substring(before + marker.length());
        return !text.contains("Override density:")
                || text.contains("Override density: null")
                || text.contains("Override density: 0");
    }

    static boolean setDensity(int dpi) {
        return setDensity(appContext(), dpi);
    }

    static boolean setRotation(String mode) {
        return setRotation(appContext(), mode);
    }

    static boolean setRotation(Context context, String mode) {
        if (context == null || mode == null) return false;
        if ("auto".equals(mode)) {
            return putSettingChecked("system",
                    Settings.System.ACCELEROMETER_ROTATION, "1");
        }
        boolean portrait;
        if ("portrait".equals(mode)) portrait = true;
        else if ("landscape".equals(mode)) portrait = false;
        else return false;
        // user_rotation is relative to the display's natural orientation.
        boolean naturalLandscape = naturalLandscape(context);
        int rotation;
        if (portrait) {
            rotation = naturalLandscape ? 1 : 0;
        } else {
            rotation = naturalLandscape ? 0 : 1;
        }
        boolean a = putSettingChecked("system",
                Settings.System.ACCELEROMETER_ROTATION, "0");
        boolean b = putSettingChecked("system",
                Settings.System.USER_ROTATION, String.valueOf(rotation));
        return a && b;
    }

    // ------------------------------------------------------------------
    // Night light
    // ------------------------------------------------------------------

    static boolean isNightLightActive(Context context) {
        if (context == null) return false;
        try {
            return Settings.Secure.getInt(context.getContentResolver(),
                    KEY_NIGHT_ACTIVATED, 0) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean setNightLight(Context context, boolean on) {
        if (context == null) return false;
        return putSettingChecked("secure", KEY_NIGHT_ACTIVATED, on ? "1" : "0");
    }

    static boolean setNightLight(boolean on) {
        return setNightLight(appContext(), on);
    }

    static boolean setNightTemperature(Context context, int kelvin) {
        if (context == null) return false;
        int value = Math.max(2500, Math.min(6500, kelvin));
        boolean a = putSettingChecked("secure", KEY_NIGHT_ACTIVATED, "1");
        boolean b = putSettingChecked("secure", KEY_NIGHT_TEMP,
                String.valueOf(value));
        return a && b;
    }

    static boolean setNightTemperature(int kelvin) {
        return setNightTemperature(appContext(), kelvin);
    }

    // ------------------------------------------------------------------
    // Panel calibration / HDR
    // ------------------------------------------------------------------

    static boolean setHdrEnabled(Context context, boolean enabled) {
        Context ctx = context != null ? context : appContext();
        if (enabled) {
            boolean ok = execChecked("cmd display set-user-disabled-hdr-types", 3000L);
            if (ok) lastAppliedHdrState = "on";
            return ok;
        }
        int[] types = supportedHdrTypes(ctx);
        if (types == null || types.length == 0) {
            // No HDR types advertised: there is nothing to disable and sending
            // an empty list would re-enable HDR instead.
            lastAppliedHdrState = "off";
            return true;
        }
        StringBuilder cmd = new StringBuilder("cmd display set-user-disabled-hdr-types");
        for (int type : types) cmd.append(' ').append(type);
        boolean ok = execChecked(cmd.toString(), 3000L);
        if (ok) lastAppliedHdrState = "off";
        return ok;
    }

    static boolean setHdrEnabled(boolean enabled) {
        return setHdrEnabled(appContext(), enabled);
    }

    private static int[] supportedHdrTypes(Context context) {
        if (context == null) return null;
        try {
            DisplayManager dm = (DisplayManager) context.getSystemService(
                    Context.DISPLAY_SERVICE);
            Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (display == null) return null;
            if (display.getHdrCapabilities() == null) return null;
            int[] types = display.getHdrCapabilities().getSupportedHdrTypes();
            return types == null || types.length == 0 ? null : types;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Context appContext() {
        try {
            Class<?> thread = Class.forName("android.app.ActivityThread");
            java.lang.reflect.Method current = thread.getMethod("currentApplication");
            return (Context) current.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Reads the framework's per-display user HDR override. Returns 1 when HDR
     * is user-disabled, 0 when it is enabled and -1 when it could not be read
     * (PServer-only devices have no su). Runs on the IO thread.
     */
    static int readHdrState() {
        String out = runCapture("cmd display get-user-disabled-hdr-types", 2000L);
        if (out == null || out.trim().isEmpty()) return -1;
        int open = out.indexOf('[');
        int close = out.indexOf(']', open + 1);
        if (open < 0 || close < 0) return -1;
        String list = out.substring(open + 1, close).trim();
        int state = list.isEmpty() ? 0 : 1;
        lastAppliedHdrState = state == 0 ? "on" : "off";
        return state;
    }

    static boolean colorCalibrationActive(Prefs prefs) {
        if (prefs == null) return false;
        return prefs.panelSaturation() != 100
                || prefs.panelTemperature() != 6500
                || prefs.panelRed() != 100
                || prefs.panelGreen() != 100
                || prefs.panelBlue() != 100;
    }

    /**
     * Applies the complete persisted calibration. Color calibration is skipped
     * when neutral (HDR-off alone no longer counts as color calibration), and
     * repeated calls with unchanged values do not rewrite SurfaceFlinger.
     */
    static boolean applyCalibration(Context context, Prefs prefs) {
        if (prefs == null) return false;
        Context ctx = context != null ? context : appContext();
        boolean ok = true;
        if (colorCalibrationActive(prefs)) {
            ok = applyPanelColor(ctx, prefs) && ok;
        } else if (lastAppliedColorKey != null
                && !NEUTRAL_COLOR_KEY.equals(lastAppliedColorKey)) {
            ok = restoreColorMatrix() && ok;
            if (ok) lastAppliedColorKey = null;
        }
        if (!prefs.panelHdrEnabled() && !"off".equals(lastAppliedHdrState)) {
            boolean hdrOk = setHdrEnabled(ctx, false);
            ok = hdrOk && ok;
        }
        return ok;
    }

    static boolean applyCalibration(Prefs prefs) {
        return applyCalibration(appContext(), prefs);
    }

    private static volatile boolean startCalibrationApplied;
    private static volatile String lastAppliedColorKey;
    private static volatile String lastAppliedHdrState;

    /**
     * Restores persisted calibration after the launcher starts at boot. Kept
     * off the UI thread and intentionally one-shot per process: the Display app
     * applies live edits itself.
     */
    static synchronized void applyCalibrationOnStart(Prefs prefs) {
        if (startCalibrationApplied || prefs == null) return;
        if (!colorCalibrationActive(prefs) && prefs.panelHdrEnabled()) {
            startCalibrationApplied = true;
            return;
        }
        if (!PerfTuner.Root.ensure()) {
            // PServer or su may not be ready yet during boot; allow the next
            // launcher resume to retry instead of caching a failed check.
            PerfTuner.Root.resetCheck();
            return;
        }
        if (applyCalibration(appContext(), prefs)) {
            startCalibrationApplied = true;
        }
    }

    /** Saturation + RGB/temperature transform, without touching HDR. */
    static boolean applyPanelColor(Context context, Prefs prefs) {
        if (prefs == null) return false;
        Context ctx = context != null ? context : appContext();
        if (!colorCalibrationActive(prefs)) {
            if (lastAppliedColorKey != null
                    && !NEUTRAL_COLOR_KEY.equals(lastAppliedColorKey)) {
                boolean ok = restoreColorMatrix();
                if (ok) lastAppliedColorKey = null;
                return ok;
            }
            lastAppliedColorKey = null;
            return true;
        }
        if (isNightLightActive(ctx)) {
            // Night Light uses the same display matrix; do not overwrite it.
            if (lastAppliedColorKey != null
                    && !NEUTRAL_COLOR_KEY.equals(lastAppliedColorKey)) {
                boolean ok = restoreColorMatrix();
                if (ok) lastAppliedColorKey = null;
                return ok;
            }
            lastAppliedColorKey = null;
            return true;
        }
        String key = colorKey(prefs);
        if (key.equals(lastAppliedColorKey)) return true;
        // DWB shares the client matrix and has to be out of the way only while
        // a non-neutral calibration is actually active.
        String cmd = "cmd display dwb-set-cct -1 && " + colorMatrixCommand(prefs);
        boolean ok = execChecked(cmd, 3500L);
        if (ok) lastAppliedColorKey = key;
        return ok;
    }

    static boolean applyPanelColor(Prefs prefs) {
        return applyPanelColor(appContext(), prefs);
    }

    static boolean resetCalibration() {
        boolean ok = restoreColorMatrix();
        boolean hdr = execChecked("cmd display set-user-disabled-hdr-types", 3000L);
        if (hdr) lastAppliedHdrState = "on";
        lastAppliedColorKey = null;
        return ok && hdr;
    }

    private static boolean restoreColorMatrix() {
        boolean dwb = execChecked("cmd display dwb-set-cct -1", 2500L);
        boolean sat = execChecked("cmd color_display set-saturation 100", 2500L);
        boolean identity = execChecked(matrixCommand(IDENTITY_MATRIX), 2500L);
        boolean clear = execChecked("service call SurfaceFlinger 1015 i32 0", 2500L);
        return dwb && sat && identity && clear;
    }

    /** Composes temperature and per-channel gain into display RGB multipliers. */
    static float[] panelGains(Prefs prefs) {
        float[] white = temperatureGains(prefs.panelTemperature());
        float r = white[0] * (prefs.panelRed() / 100f);
        float g = white[1] * (prefs.panelGreen() / 100f);
        float b = white[2] * (prefs.panelBlue() / 100f);
        return new float[]{
                Math.max(0.05f, Math.min(2f, r)),
                Math.max(0.05f, Math.min(2f, g)),
                Math.max(0.05f, Math.min(2f, b))
        };
    }

    /**
     * Approximate black-body white point normalised to 6500 K. The attenuation
     * is intentionally softened so 2500 K is warm without crushing blue.
     */
    static float[] temperatureGains(int kelvin) {
        int k = Math.max(2500, Math.min(6500, kelvin));
        float[] base = blackBody(6500);
        float[] value = blackBody(k);
        float[] out = new float[3];
        for (int i = 0; i < 3; i++) {
            float ratio = base[i] <= 0f ? 1f : value[i] / base[i];
            out[i] = 1f + (ratio - 1f) * 0.82f;
        }
        return out;
    }

    private static float[] blackBody(int kelvin) {
        double t = kelvin / 100.0;
        double r;
        double g;
        double b;
        if (t <= 66.0) {
            r = 255.0;
            g = 99.4708025861 * Math.log(t) - 161.1195681661;
            b = t <= 19.0 ? 0.0
                    : 138.5177312231 * Math.log(t - 10.0) - 305.0447927307;
        } else {
            r = 329.698727446 * Math.pow(t - 60.0, -0.1332047592);
            g = 288.1221695283 * Math.pow(t - 60.0, -0.0755148492);
            b = 255.0;
        }
        return new float[]{
                (float) Math.max(1.0, Math.min(255.0, r)) / 255f,
                (float) Math.max(1.0, Math.min(255.0, g)) / 255f,
                (float) Math.max(1.0, Math.min(255.0, b)) / 255f
        };
    }

    private static String colorKey(Prefs prefs) {
        return prefs.panelSaturation() + ":" + prefs.panelTemperature()
                + ":" + prefs.panelRed() + ":" + prefs.panelGreen()
                + ":" + prefs.panelBlue();
    }

    /**
     * Sends one SurfaceFlinger client colour matrix. Saturation is folded in
     * here instead of going through ColorDisplayService, whose asynchronous
     * transform would otherwise race with the RGB/temperature matrix.
     */
    private static String colorMatrixCommand(Prefs prefs) {
        float[] gains = panelGains(prefs);
        float sat = prefs.panelSaturation() / 100f;
        float lumR = 0.213f * (1f - sat);
        float lumG = 0.715f * (1f - sat);
        float lumB = 0.072f * (1f - sat);
        // Column-major mat4: G(gain) * saturation matrix.
        float[] m = {
                gains[0] * (lumR + sat), gains[1] * lumR, gains[2] * lumR, 0f,
                gains[0] * lumG, gains[1] * (lumG + sat), gains[2] * lumG, 0f,
                gains[0] * lumB, gains[1] * lumB, gains[2] * (lumB + sat), 0f,
                0f, 0f, 0f, 1f
        };
        return matrixCommand(m);
    }

    private static String matrixCommand(float[] m) {
        StringBuilder cmd = new StringBuilder("service call SurfaceFlinger 1015 i32 1");
        for (float value : m) {
            cmd.append(" f ");
            cmd.append(String.format(Locale.US, "%.3f", value));
        }
        return cmd.toString();
    }

    static boolean resetDisplay(Context context) {
        if (context == null) return false;
        boolean a = resetResolution(context);
        boolean b = resetDensity(context);
        boolean c = setRefresh(context, 0, true);
        boolean d = setRotation(context, "auto");
        return a && b && c && d;
    }

    static String brightnessLabel(int value) {
        return Math.round(Math.max(0, Math.min(255, value)) * 100f / 255f) + "%";
    }

    static String refreshLabel(float hz) {
        return String.format(Locale.US, "%.0f Hz", hz);
    }

    // ------------------------------------------------------------------
    // Privileged shell helpers
    // ------------------------------------------------------------------

    private static String runCapture(String command, long timeoutMs) {
        if (command == null || command.isEmpty()) return null;
        if (!PerfTuner.Root.ensure()) return null;
        try {
            return PServer.exec(command, timeoutMs);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String runMarked(String command, long timeoutMs) {
        if (command == null || command.isEmpty()) return null;
        if (!PerfTuner.Root.ensure()) return null;
        String script = command + "\n__pavo_rc=$?\necho __PAVO_RC__$__pavo_rc\n";
        try {
            String out = PServer.exec(script, timeoutMs);
            if (out == null || out.lastIndexOf("__PAVO_RC__") < 0) return null;
            return out;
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

    private static String markedValue(String out, String marker) {
        if (out == null || marker == null) return null;
        int idx = out.lastIndexOf(marker);
        if (idx < 0) return null;
        int start = idx + marker.length();
        int end = out.indexOf('\n', start);
        return (end < 0 ? out.substring(start) : out.substring(start, end)).trim();
    }

    private static boolean valueMatches(String got, String expected) {
        if (got == null || expected == null) return false;
        String g = got.trim();
        String e = expected.trim();
        if (g.equals(e)) return true;
        try {
            double gd = Double.parseDouble(g);
            double ed = Double.parseDouble(e);
            return Math.abs(gd - ed) < 0.005;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean execChecked(String command, long timeoutMs) {
        return rcOk(runMarked(command, timeoutMs));
    }

    private static String readSetting(String namespace, String key) {
        try {
            Context ctx = appContext();
            if (ctx == null) return null;
            ContentResolver cr = ctx.getContentResolver();
            if ("secure".equals(namespace)) return Settings.Secure.getString(cr, key);
            return Settings.System.getString(cr, key);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean putSettingChecked(String namespace, String key, String value) {
        String marker = "__PAVO_VAL__";
        String cmd = "settings put " + namespace + " " + key + " " + value
                + " && printf '" + marker + "%s\\n' \"$(settings get "
                + namespace + " " + key + ")\"";
        String out = runMarked(cmd, 2800L);
        if (!rcOk(out)) return false;
        return valueMatches(markedValue(out, marker), value);
    }

    private static boolean deleteSettingChecked(String namespace, String key) {
        String marker = "__PAVO_VAL__";
        String cmd = "settings delete " + namespace + " " + key
                + " && printf '" + marker + "%s\\n' \"$(settings get "
                + namespace + " " + key + ")\"";
        String out = runMarked(cmd, 2800L);
        if (!rcOk(out)) return false;
        String got = markedValue(out, marker);
        return got == null || got.isEmpty() || "null".equals(got);
    }

    private static void restoreSetting(String namespace, String key, String oldValue) {
        if (oldValue == null) {
            deleteSettingChecked(namespace, key);
        } else {
            putSettingChecked(namespace, key, oldValue);
        }
    }
}
