package com.ben.pavo;

import android.content.Context;
import android.content.SharedPreferences;

final class Prefs {
    static final String FILE = "pavo";

    static final int MODE_DEVICE = 0;
    static final int MODE_AURORA = 1;
    static final int MODE_CUSTOM = 2;
    static final int MODE_VIDEO = 3;

    static final String[] BUILTIN_WALLPAPERS = {
            "aurora_prism.webp",
            "obsidian_glass.webp",
            "ember_horizon.webp",
            "liquid_emerald.webp"
    };
    static final String[] BUILTIN_WALLPAPER_LABELS = {
            "Aurora Prism",
            "Obsidian Glass",
            "Ember Horizon",
            "Liquid Emerald"
    };

    static String randomBuiltinWallpaper() {
        int idx = new java.util.Random().nextInt(BUILTIN_WALLPAPERS.length);
        return BUILTIN_WALLPAPERS[idx];
    }

    static final int DRAWER_FULL = 0;
    static final int DRAWER_POPUP = 1;

    static final int DOCK_CENTER = 0;
    static final int DOCK_LEFT = 1;
    static final int DOCK_RIGHT = 2;
    static final int DOCK_HIDDEN = 3;

    static final String DEFAULT_CONTROLLER_RAW = "BTN_Z";
    /** Feature shortcut used when the floating (sideview) drawer is turned on. */
    static final String DRAWER_SHORTCUT = "BTN_C";
    /** Fresh installs leave the floating drawer unbound until setup enables it. */
    static final String DEFAULT_DRAWER_RAW = "";

    private final SharedPreferences sp;

    /** Raw store, for screens that need to observe changes made elsewhere. */
    SharedPreferences shared() {
        return sp;
    }

    Prefs(Context c) {
        SharedPreferences prefs;
        try {
            prefs = c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
        } catch (IllegalStateException locked) {
            // Accessibility/launcher services can start before the user
            // unlocks; credential-encrypted preferences are unavailable until
            // then. Keep the process alive with defaults and avoid a crash.
            prefs = c.createDeviceProtectedStorageContext()
                    .getSharedPreferences(FILE, Context.MODE_PRIVATE);
        }
        sp = prefs;
        // The old build defaulted to accessibility filtering.  Move existing
        // installs to the PServer controller path once; the switch remains
        // available afterwards for genuinely rootless devices.
        if (!sp.contains("pserver_input_migrated")) {
            sp.edit().putBoolean("remap_rootless", false)
                    .putBoolean("pserver_input_migrated", true).apply();
        }
        // The five panel modes are now one adaptive module card. Keep the
        // old size roughly intact by folding the chosen mode into the scale.
        if (!sp.contains("perf_panel_modular")) {
            int oldMode = clamp(getInt("perf_overlay_mode", 1), 0, 4);
            float factor = oldMode == 0 ? 0.80f : oldMode == 1 ? 0.92f : 1f;
            float s = getFloat("perf_overlay_scale", 0.69f);
            sp.edit().putFloat("perf_overlay_scale",
                            Math.max(0.55f, Math.min(1.8f, s * factor)))
                    .putBoolean("perf_panel_modular", true)
                    .remove("perf_overlay_mode").apply();
        }
        ColorTuning.set(colorSaturation(), glowStrength());
    }

    // --- glass / dock style ---
    int blur() { return getInt("blur", 12); }
    int glassPercent() { return getInt("glass", 21); }
    int dockSheen() { return clamp(getInt("dock_sheen", 33), 0, 100); }
    int cornerDp() { return getInt("corner", 28); }
    boolean lightGlass() { return getBoolean("light_glass", false); }
    int wallpaperMode() { return getInt("wallpaper_mode", MODE_DEVICE); }
    String builtinWallpaper() { return getString("wallpaper_builtin", ""); }
    void setBuiltinWallpaper(String asset) {
        sp.edit().putString("wallpaper_builtin", asset == null ? "" : asset).apply();
    }
    boolean defaultWallpapersMigrated() { return getBoolean("default_wallpapers_migrated_v1", false); }
    void setDefaultWallpapersMigrated(boolean v) {
        sp.edit().putBoolean("default_wallpapers_migrated_v1", v).apply();
    }
    String videoWallpaper() { return getString("wallpaper_video", ""); }
    void setVideoWallpaper(String path) {
        sp.edit().putString("wallpaper_video", path == null ? "" : path).apply();
    }
    /** Archive file backing the current still wallpaper, for the "in use" mark. */
    String wallpaperHistoryPath() {
        return getString("wallpaper_history_path", "");
    }
    void setWallpaperHistoryPath(String path) {
        sp.edit().putString("wallpaper_history_path", path == null ? "" : path).apply();
    }
    boolean layoutSeeded() { return getBoolean("layout_seeded", false); }
    void setLayoutSeeded(boolean v) { sp.edit().putBoolean("layout_seeded", v).apply(); }

    int themeAccent() { return getInt("theme_accent", 0xFFA9BEFF); }
    void setThemeAccent(int colour) {
        sp.edit().putInt("theme_accent", colour).apply();
    }

    // --- clock ---
    boolean clock24() { return getBoolean("clock24", true); }
    boolean clockVisible() { return getBoolean("clock_visible", true); }
    float clockScale() {
        float v = getFloat("clock_scale", 1f);
        return Math.max(0.7f, Math.min(1.6f, v));
    }
    float clockDx() { return getFloat("clock_dx", 0f); }
    float clockDy() { return getFloat("clock_dy", 0f); }
    int clockPage() { return Math.max(0, getInt("clock_page", 0)); }
    int clockRow() { return Math.max(0, getInt("clock_row", 0)); }
    int clockCol() { return Math.max(0, getInt("clock_col", 0)); }

    // --- weather ---
    boolean weatherVisible() { return getBoolean("weather_visible", true); }
    boolean weatherUseLocation() { return getBoolean("weather_location", true); }
    float weatherTemp() { return getFloat("weather_temp", Float.NaN); }
    int weatherCode() { return getInt("weather_code", -1); }
    long weatherAt() { return getLong("weather_at", 0L); }

    // --- clock / date colours ---
    int clockColor() { return getInt("clock_color", 0xFFFF4D5E); }
    int dateColor() { return getInt("date_color", 0xFFFFB3B8); }
    int colorSaturation() { return clamp(getInt("color_saturation", 100), 0, 200); }
    int glowStrength() { return clamp(getInt("glow_strength", 100), 0, 200); }
    void setColorSaturation(int value) {
        sp.edit().putInt("color_saturation", clamp(value, 0, 200)).apply();
    }
    void setGlowStrength(int value) {
        sp.edit().putInt("glow_strength", clamp(value, 0, 200)).apply();
    }

    // --- global panel calibration ---
    int panelSaturation() { return clamp(getInt("panel_saturation", 100), 0, 100); }
    int panelTemperature() { return clamp(getInt("panel_temperature", 6500), 2500, 6500); }
    int panelRed() { return clamp(getInt("panel_red", 100), 50, 150); }
    int panelGreen() { return clamp(getInt("panel_green", 100), 50, 150); }
    int panelBlue() { return clamp(getInt("panel_blue", 100), 50, 150); }
    boolean panelHdrEnabled() { return getBoolean("panel_hdr_enabled", true); }

    void setPanelSaturation(int value) {
        sp.edit().putInt("panel_saturation", clamp(value, 0, 100)).apply();
    }
    void setPanelTemperature(int value) {
        sp.edit().putInt("panel_temperature", clamp(value, 2500, 6500)).apply();
    }
    void setPanelRed(int value) {
        sp.edit().putInt("panel_red", clamp(value, 50, 150)).apply();
    }
    void setPanelGreen(int value) {
        sp.edit().putInt("panel_green", clamp(value, 50, 150)).apply();
    }
    void setPanelBlue(int value) {
        sp.edit().putInt("panel_blue", clamp(value, 50, 150)).apply();
    }
    void setPanelHdrEnabled(boolean value) {
        sp.edit().putBoolean("panel_hdr_enabled", value).apply();
    }

    boolean panelCalibrationActive() {
        return panelSaturation() != 100
                || panelTemperature() != 6500
                || panelRed() != 100
                || panelGreen() != 100
                || panelBlue() != 100
                || !panelHdrEnabled();
    }

    void resetPanelCalibration() {
        sp.edit()
                .putInt("panel_saturation", 100)
                .putInt("panel_temperature", 6500)
                .putInt("panel_red", 100)
                .putInt("panel_green", 100)
                .putInt("panel_blue", 100)
                .putBoolean("panel_hdr_enabled", true)
                .apply();
    }

    // --- labels ---
    boolean dockLabels() { return getBoolean("dock_labels", false); }
    boolean homeLabels() { return getBoolean("home_labels", true); }
    boolean drawerLabels() { return getBoolean("drawer_labels", true); }

    // --- grids ---
    int homeCols() { return clamp(getInt("home_cols", 6), 3, 8); }
    int homeRows() { return clamp(getInt("home_rows", 3), 2, 6); }
    int drawerCols() { return clamp(getInt("drawer_cols", 7), 4, 9); }

    // --- icons ---
    int iconDp() { return clamp(getInt("icon_dp", 52), 36, 72); }

    // --- dock ---
    int dockCount() { return clamp(getInt("dock_count", 7), 3, 8); }
    float dockScale() {
        float v = getFloat("dock_scale", 0.8f);
        return Math.max(0.6f, Math.min(1.3f, v));
    }
    int dockPosition() {
        return clamp(getInt("dock_position", DOCK_CENTER), DOCK_CENTER, DOCK_HIDDEN);
    }
    int dockDrawerIndex() {
        return clamp(getInt("dock_drawer_index", 8), 0, 8);
    }
    String dockDrawerName() {
        String v = getString("dock_drawer_name", "Apps");
        return v == null || v.trim().isEmpty() ? "Apps" : v.trim();
    }

    // --- language ---
    String language() {
        String v = getString("language", Loc.AUTO);
        return v == null || v.trim().isEmpty() ? Loc.AUTO : v;
    }
    void setLanguage(String code) {
        sp.edit().putString("language", code == null ? Loc.AUTO : code).apply();
    }

    // --- misc ---
    boolean statsVisible() { return getBoolean("stats", true); }
    boolean bluetoothStatusVisible() { return getBoolean("bt_status", true); }
    boolean soundStatusVisible() { return getBoolean("sound_status", true); }
    boolean controllerRemapEnabled() { return getBoolean("remap_enabled", false); }
    boolean controllerStickAutoApp() { return getBoolean("controller_auto_app", true); }

    private static final String KEY_CONTROLLER_BYPASS = "controller_bypass_apps";

    java.util.Set<String> controllerBypassApps() {
        java.util.Set<String> stored = getStringSet(KEY_CONTROLLER_BYPASS,
                java.util.Collections.emptySet());
        return new java.util.HashSet<>(stored);
    }

    boolean hasControllerBypassApps() {
        return !getStringSet(KEY_CONTROLLER_BYPASS,
                java.util.Collections.emptySet()).isEmpty();
    }

    boolean controllerBypass(String pkg) {
        return pkg != null && !pkg.isEmpty()
                && getStringSet(KEY_CONTROLLER_BYPASS,
                        java.util.Collections.emptySet()).contains(pkg);
    }

    void setControllerBypass(String pkg, boolean on) {
        if (pkg == null || pkg.isEmpty()) return;
        java.util.Set<String> apps = controllerBypassApps();
        boolean changed = on ? apps.add(pkg) : apps.remove(pkg);
        if (changed) {
            sp.edit().putStringSet(KEY_CONTROLLER_BYPASS, apps).apply();
        }
    }
    boolean stickExpert() { return getBoolean("stick_expert", false); }
    void setStickExpert(boolean value) {
        sp.edit().putBoolean("stick_expert", value).apply();
    }
    void setControllerStickAutoApp(boolean value) {
        sp.edit().putBoolean("controller_auto_app", value).apply();
    }
    boolean burnInProtection() { return getBoolean("burn_in_protection", true); }
    boolean autoHidePageDots() { return getBoolean("dots_auto_hide", true); }
    boolean dockDrawerButton() { return getBoolean("dock_drawer_button", true); }
    boolean drawerGlass() { return getBoolean("drawer_glass", true); }
    int drawerMode() { return getInt("drawer_mode", DRAWER_FULL); }
    boolean drawerButtonPopup() { return getBoolean("drawer_button_popup", false); }
    String pageAnimation() { return getString("page_animation", "slide"); }
    boolean sleepEnabled() { return getBoolean("sleep_enabled", true); }
    String sleepMethod() { return getString("sleep_method", "accessibility"); }
    boolean hapticsEnabled() { return getBoolean("haptics_enabled", true); }
    int hapticsStrength() { return clamp(getInt("haptics_strength", 70), 0, 100); }
    void setHapticsEnabled(boolean value) { sp.edit().putBoolean("haptics_enabled", value).apply(); }
    void setHapticsStrength(int value) { sp.edit().putInt("haptics_strength", clamp(value, 0, 100)).apply(); }

    // --- performance overlay ---
    boolean perfOverlay() { return getBoolean("perf_overlay", false); }
    boolean setupDone() { return getBoolean("setup_done", false); }
    boolean defaultsApplied() { return getBoolean("defaults_applied", false); }
    void setDefaultsApplied(boolean value) {
        sp.edit().putBoolean("defaults_applied", value).apply();
    }
    void setSetupDone(boolean done) { sp.edit().putBoolean("setup_done", done).apply(); }
    boolean setupSkipped(String key) {
        return getStringSet("setup_skipped", java.util.Collections.emptySet()).contains(key);
    }
    void skipSetup(String key) {
        java.util.Set<String> set = new java.util.HashSet<>(
                getStringSet("setup_skipped", java.util.Collections.emptySet()));
        set.add(key);
        sp.edit().putStringSet("setup_skipped", set).apply();
    }
    boolean benchUseTunerClocks() { return getBoolean("bench_use_tuner_clocks", false); }
    void setBenchUseTunerClocks(boolean value) {
        sp.edit().putBoolean("bench_use_tuner_clocks", value).apply();
    }
    int perfOverlayX() { return getInt("perf_overlay_x", -1); }
    int perfOverlayY() { return getInt("perf_overlay_y", -1); }
    float perfOverlayScale() {
        float v = getFloat("perf_overlay_scale", 0.69f);
        return Math.max(0.55f, Math.min(1.8f, v));
    }
    int updateCheckHours() { return clamp(getInt("update_check_hours", 24), 2, 24); }
    void setUpdateCheckHours(int v) { sp.edit().putInt("update_check_hours", clamp(v, 2, 24)).apply(); }
    int perfOverlayAlpha() { return clamp(getInt("perf_overlay_alpha", 88), 25, 100); }

    // Quick controls edge handle
    boolean quickHandleVisible() { return getBoolean("quick_handle_visible", true); }

    void setQuickHandleVisible(boolean v) {
        sp.edit().putBoolean("quick_handle_visible", v).apply();
    }

    int quickHandleWidth() { return clamp(getInt("quick_handle_width", 4), 2, 16); }

    void setQuickHandleWidth(int v) { sp.edit().putInt("quick_handle_width", v).apply(); }

    int quickHandleHeight() { return clamp(getInt("quick_handle_height", 44), 40, 400); }

    void setQuickHandleHeight(int v) { sp.edit().putInt("quick_handle_height", v).apply(); }

    int quickHandleAlpha() { return clamp(getInt("quick_handle_alpha", 55), 10, 100); }

    void setQuickHandleAlpha(int v) { sp.edit().putInt("quick_handle_alpha", v).apply(); }

    /** 0 right, 1 left, 2 top, 3 bottom. */
    int quickHandleEdge() { return clamp(getInt("quick_handle_edge", 0), 0, 3); }

    void setQuickHandleEdge(int v) { sp.edit().putInt("quick_handle_edge", v).apply(); }

    /** Position along the current edge, 0-1000. */
    int quickHandlePos() { return clamp(getInt("quick_handle_pos", 72), 0, 1000); }

    void setQuickHandlePos(int v) { sp.edit().putInt("quick_handle_pos", v).apply(); }
    boolean perfOverlayHorizontal() { return getBoolean("perf_overlay_horizontal", false); }
    void setPerfOverlayHorizontal(boolean v) {
        sp.edit().putBoolean("perf_overlay_horizontal", v).apply();
    }
    int perfRefreshMs() { return clamp(getInt("perf_refresh_ms", 1000), 250, 10000); }
    void setPerfRefreshMs(int ms) {
        sp.edit().putInt("perf_refresh_ms", clamp(ms, 250, 10000)).apply();
    }
    /**
     * Kick WALT's big cluster when the efficiency cores saturate. The Odin
     * firmware parks cores 6-7 for apps it does not recognise as games.
     */
    boolean bigCoreKick() { return getBoolean("big_core_kick", true); }

    void setBigCoreKick(boolean value) {
        sp.edit().putBoolean("big_core_kick", value).apply();
    }

    boolean perfOverlayLocked() { return getBoolean("perf_overlay_locked", false); }
    void setPerfOverlayLocked(boolean value) {
        sp.edit().putBoolean("perf_overlay_locked", value).apply();
    }
    boolean perfLogging() { return getBoolean("perf_logging", true); }
    int perfCleanupHours() { return clamp(getInt("perf_cleanup_hours", 0), 0, 24); }
    void setPerfCleanupHours(int hours) {
        sp.edit().putInt("perf_cleanup_hours", clamp(hours, 0, 24)).apply();
    }
    boolean perfCpuTemp() { return getBoolean("perf_cpu_temp", true); }
    boolean perfCpuClock() { return getBoolean("perf_cpu_clock", true); }
    boolean perfCpuUsage() { return getBoolean("perf_cpu_usage", true); }
    boolean perfGpuTemp() { return getBoolean("perf_gpu_temp", true); }
    boolean perfGpuClock() { return getBoolean("perf_gpu_clock", true); }
    boolean perfGpuUsage() { return getBoolean("perf_gpu_usage", true); }
    boolean perfFps() { return getBoolean("perf_fps", true); }
    boolean perfFpsGraph() { return getBoolean("perf_fps_graph", true); }
    boolean perfBattery() { return getBoolean("perf_battery", true); }
    boolean perfFan() { return getBoolean("perf_fan", true); }
    boolean perfRam() { return getBoolean("perf_ram", true); }

    // System-wide five-band equalizer.
    static final int EQ_BANDS = 10;
    boolean eqEnabled() { return getBoolean("eq_enabled", false); }
    int eqBand(int index) {
        return clamp(getInt("eq_band" + clamp(index, 0, EQ_BANDS - 1), 0), -1200, 1200);
    }

    private static final String KEY_EQ_PAVO_DEFAULT = "eq_pavo_default";

    boolean eqLocked() { return getBoolean("eq_locked", false); }
    void setEqLocked(boolean locked) {
        sp.edit().putBoolean("eq_locked", locked).apply();
    }

    /** Saved ten-band PAVO curve, or null when the built-in curve is used. */
    int[] eqPavoDefault() {
        String raw = getString(KEY_EQ_PAVO_DEFAULT, "");
        if (raw == null || raw.isEmpty()) return null;
        String[] parts = raw.split(",");
        if (parts.length != EQ_BANDS) return null;
        int[] out = new int[EQ_BANDS];
        try {
            for (int i = 0; i < EQ_BANDS; i++) {
                out[i] = clamp(Integer.parseInt(parts[i].trim()), -1200, 1200);
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    void setEqPavoDefault(int[] levels) {
        if (levels == null) return;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < EQ_BANDS; i++) {
            if (i > 0) b.append(',');
            b.append(clamp(i < levels.length ? levels[i] : 0, -1200, 1200));
        }
        sp.edit().putString(KEY_EQ_PAVO_DEFAULT, b.toString()).apply();
    }

    /** One-time redistribution of the old five-band curve onto ten bands. */
    void migrateEqBands() {
        if (getBoolean("eq_bands10", false)) return;
        int[] old = new int[AudioEq.OLD_FREQ_HZ.length];
        for (int i = 0; i < old.length; i++) old[i] = eqBand(i);
        int[] expanded = AudioEq.expandFive(old);
        SharedPreferences.Editor editor = sp.edit();
        for (int i = 0; i < EQ_BANDS; i++) {
            editor.putInt("eq_band" + i, expanded[i]);
        }
        editor.putBoolean("eq_bands10", true).apply();
    }
    String perfControllerRaw() {
        return getString("perf_controller_raw", DEFAULT_CONTROLLER_RAW);
    }
    String perfLogControllerRaw() {
        return getString("perf_log_controller_raw", "");
    }
    void setPerfLogControllerRaw(String key) {
        sp.edit().putString("perf_log_controller_raw", key == null ? "" : key).apply();
    }

    // --- app drawer controller & floating drawer columns ---
    String drawerControllerRaw() {
        return getString("drawer_controller_raw", DEFAULT_DRAWER_RAW);
    }

    /** True when this raw Linux key is assigned to any Pavo controller shortcut. */
    boolean isControllerShortcut(String key) {
        if (key == null || key.isEmpty()) return false;
        return key.equals(perfControllerRaw())
                || key.equals(drawerControllerRaw())
                || key.equals(perfLogControllerRaw())
                || key.equals(quickControllerRaw())
                || (recentsOverlayEnabled()
                        && (key.equals(recentsLongRaw()) || key.equals(recentsShortRaw())))
                || comboContains(perfCombo(), key)
                || comboContains(drawerCombo(), key)
                || comboContains(quickCombo(), key);
    }

    private static boolean comboContains(String combo, String key) {
        if (combo == null || combo.isEmpty()) return false;
        for (String part : combo.split("\\+")) {
            if (part.trim().equals(key)) return true;
        }
        return false;
    }

    void setDrawerControllerRaw(String key) {
        sp.edit().putString("drawer_controller_raw", key == null ? "" : key).apply();
    }

    int drawerOverlayColumns() { return clamp(getInt("drawer_overlay_columns", 1), 1, 2); }

    void setDrawerOverlayColumns(int value) {
        sp.edit().putInt("drawer_overlay_columns", clamp(value, 1, 2)).apply();
    }


    int dockTransparency() { return clamp(getInt("dock_transparency", 57), 20, 100); }
    int menuTransparency() { return clamp(getInt("menu_transparency", 52), 20, 100); }
    int appDrawerTransparency() { return clamp(getInt("app_drawer_transparency", 53), 20, 100); }
    int popupDrawerTransparency() { return clamp(getInt("popup_drawer_transparency", 53), 20, 100); }
    int settingsTransparency() { return clamp(getInt("settings_transparency", 56), 20, 100); }

    /** One surface value for every built-in app (Fan Control, File Manager ...). */
    int builtinTransparency() {
        return clamp(getInt("builtin_transparency", 100), 20, 100);
    }
    int folderTransparency() { return clamp(getInt("folder_transparency", 56), 20, 100); }

    void setDockTransparency(int v) { sp.edit().putInt("dock_transparency", clamp(v, 20, 100)).apply(); }
    void setMenuTransparency(int v) { sp.edit().putInt("menu_transparency", clamp(v, 20, 100)).apply(); }
    void setAppDrawerTransparency(int v) { sp.edit().putInt("app_drawer_transparency", clamp(v, 20, 100)).apply(); }
    void setPopupDrawerTransparency(int v) { sp.edit().putInt("popup_drawer_transparency", clamp(v, 20, 100)).apply(); }
    void setSettingsTransparency(int v) { sp.edit().putInt("settings_transparency", clamp(v, 20, 100)).apply(); }
    void setBuiltinTransparency(int v) { sp.edit().putInt("builtin_transparency", clamp(v, 20, 100)).apply(); }

    /** Colour strength of the captured background inside built-in app cards. */
    int builtinSaturation() {
        return clamp(getInt("builtin_saturation", 115), 0, 200);
    }

    void setBuiltinSaturation(int v) {
        sp.edit().putInt("builtin_saturation", clamp(v, 0, 200)).apply();
    }

    /** 0 = untouched capture, 100 = black. Applies inside built-in app cards. */
    int builtinBackdropDarkness() {
        return clamp(getInt("builtin_darkness", 70), 0, 100);
    }

    void setBuiltinBackdropDarkness(int v) {
        sp.edit().putInt("builtin_darkness", clamp(v, 0, 100)).apply();
    }

    // Backdrop colour tuning for the launcher's own glass surfaces.
    int dockSaturation() { return clamp(getInt("dock_saturation", 125), 0, 200); }
    void setDockSaturation(int v) { sp.edit().putInt("dock_saturation", clamp(v, 0, 200)).apply(); }
    int dockBackdropDarkness() { return clamp(getInt("dock_darkness", 50), 0, 100); }
    void setDockBackdropDarkness(int v) { sp.edit().putInt("dock_darkness", clamp(v, 0, 100)).apply(); }

    int drawerSaturation() { return clamp(getInt("drawer_saturation", 150), 0, 200); }
    void setDrawerSaturation(int v) { sp.edit().putInt("drawer_saturation", clamp(v, 0, 200)).apply(); }
    int drawerBackdropDarkness() { return clamp(getInt("drawer_darkness", 50), 0, 100); }
    void setDrawerBackdropDarkness(int v) { sp.edit().putInt("drawer_darkness", clamp(v, 0, 100)).apply(); }

    int folderSaturation() { return clamp(getInt("folder_saturation", 150), 0, 200); }
    void setFolderSaturation(int v) { sp.edit().putInt("folder_saturation", clamp(v, 0, 200)).apply(); }
    int folderBackdropDarkness() { return clamp(getInt("folder_darkness", 50), 0, 100); }
    void setFolderBackdropDarkness(int v) { sp.edit().putInt("folder_darkness", clamp(v, 0, 100)).apply(); }

    int popupDrawerSaturation() { return clamp(getInt("popup_drawer_saturation", 150), 0, 200); }
    void setPopupDrawerSaturation(int v) { sp.edit().putInt("popup_drawer_saturation", clamp(v, 0, 200)).apply(); }
    int popupDrawerBackdropDarkness() { return clamp(getInt("popup_drawer_darkness", 50), 0, 100); }
    void setPopupDrawerBackdropDarkness(int v) { sp.edit().putInt("popup_drawer_darkness", clamp(v, 0, 100)).apply(); }

    int settingsSaturation() { return clamp(getInt("settings_saturation", 150), 0, 200); }
    void setSettingsSaturation(int v) { sp.edit().putInt("settings_saturation", clamp(v, 0, 200)).apply(); }
    int settingsBackdropDarkness() { return clamp(getInt("settings_darkness", 50), 0, 100); }
    void setSettingsBackdropDarkness(int v) { sp.edit().putInt("settings_darkness", clamp(v, 0, 100)).apply(); }

    boolean ftpAnonymous() { return getBoolean("ftp_anonymous", false); }
    void setFtpAnonymous(boolean v) { sp.edit().putBoolean("ftp_anonymous", v).apply(); }

    int ftpRoot() { return clamp(getInt("ftp_root", 2), 0, 2); }
    void setFtpRoot(int v) { sp.edit().putInt("ftp_root", clamp(v, 0, 2)).apply(); }

    int ftpPort() { return clamp(getInt("ftp_port", 2121), 1024, 65535); }
    void setFtpPort(int v) { sp.edit().putInt("ftp_port", clamp(v, 1024, 65535)).apply(); }

    String ftpUser() { return getString("ftp_user", "pavo"); }
    void setFtpUser(String v) { sp.edit().putString("ftp_user", v == null ? "pavo" : v).apply(); }

    String ftpPassword() {
        String value = getString("ftp_password", null);
        if (value == null || value.isEmpty() || "pavo".equals(value)) {
            // Never ship a known default password for network file sharing.
            value = randomPassword();
            sp.edit().putString("ftp_password", value).apply();
        }
        return value;
    }
    void setFtpPassword(String v) {
        if (v == null || v.trim().isEmpty() || "pavo".equals(v.trim())) {
            v = randomPassword();
        }
        sp.edit().putString("ftp_password", v).apply();
    }
    private static String randomPassword() {
        String chars = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        java.security.SecureRandom random = new java.security.SecureRandom();
        StringBuilder out = new StringBuilder(12);
        for (int i = 0; i < 12; i++) out.append(chars.charAt(random.nextInt(chars.length())));
        return out.toString();
    }

    /** Whether clients may write to a shared FTP folder ("internal"/"external"). */
    boolean ftpShareWritable(String key) {
        return getBoolean("ftp_share_" + key + "_write", true);
    }

    void setFtpShareWritable(String key, boolean writable) {
        sp.edit().putBoolean("ftp_share_" + key + "_write", writable).apply();
    }

    /** Read/write permission for a storage medium (local or remote). */
    boolean storageWritable(String key) {
        return getBoolean("perm_" + (key == null ? "" : key), true);
    }

    void setStorageWritable(String key, boolean writable) {
        sp.edit().putBoolean("perm_" + (key == null ? "" : key), writable).apply();
    }

    String ftpRemoteHost() { return getString("ftp_remote_host", ""); }
    int ftpRemotePort() { return clamp(getInt("ftp_remote_port", 21), 1, 65535); }
    String ftpRemoteUser() { return getString("ftp_remote_user", "anonymous"); }
    String ftpRemotePassword() { return getString("ftp_remote_password", ""); }

    void setFtpRemote(String host, int port, String user, String password) {
        sp.edit()
                .putString("ftp_remote_host", host == null ? "" : host)
                .putInt("ftp_remote_port", clamp(port, 1, 65535))
                .putString("ftp_remote_user", user == null ? "anonymous" : user)
                .putString("ftp_remote_password", password == null ? "" : password)
                .apply();
    }

    int menuSaturation() { return clamp(getInt("menu_saturation", 150), 0, 200); }
    void setMenuSaturation(int v) { sp.edit().putInt("menu_saturation", clamp(v, 0, 200)).apply(); }
    int menuBackdropDarkness() { return clamp(getInt("menu_darkness", 50), 0, 100); }
    void setMenuBackdropDarkness(int v) { sp.edit().putInt("menu_darkness", clamp(v, 0, 100)).apply(); }
    void setFolderTransparency(int v) { sp.edit().putInt("folder_transparency", clamp(v, 20, 100)).apply(); }

    // --- joystick RGB ---
    /** 0 = CPU, 1 = GPU, 2 = higher of the two. */
    int fanTempSource() { return clamp(getInt("fan_temp_source", 2), 0, 2); }
    int fanResponse() { return clamp(getInt("fan_response", 2), 0, 3); }
    void setFanResponse(int value) {
        sp.edit().putInt("fan_response", clamp(value, 0, 3)).apply();
    }
    void setFanTempSource(int value) {
        sp.edit().putInt("fan_temp_source", Math.max(0, Math.min(2, value))).apply();
    }
    int fanAppMode() {
        return FanProfile.normalizeMode(getInt("fan_app_mode", PerfTuner.FAN_SMART));
    }
    boolean hasFanAppMode() {
        return sp.contains("fan_app_mode");
    }
    int fanManualPercent() {
        return clamp(getInt("fan_manual_percent", 50), 10, 100);
    }
    String fanCurve() {
        return FanCurve.sanitizeCurve(getString("fan_curve", FanCurve.DEFAULT),
                FanCurve.DEFAULT);
    }
    String fanPresetCurve(int mode) {
        String key = fanPresetKey(mode);
        return key == null ? null : getString(key, null);
    }
    void setFanPresetCurve(int mode, String curve) {
        String key = fanPresetKey(mode);
        if (key != null && curve != null && !curve.isEmpty()) {
            sp.edit().putString(key, FanCurve.sanitizeCurve(curve,
                    FanCurve.factoryPreset(mode))).apply();
        }
    }
    void resetFanPresetCurve(int mode) {
        String key = fanPresetKey(mode);
        if (key != null) sp.edit().remove(key).apply();
    }
    boolean hasFanPresetCurve(int mode) {
        String key = fanPresetKey(mode);
        return key != null && sp.contains(key);
    }
    private static String fanPresetKey(int mode) {
        if (mode == FanProfile.MODE_SMALL) return "fan_preset_small";
        if (mode == FanProfile.MODE_MEDIUM) return "fan_preset_medium";
        if (mode == FanProfile.MODE_LARGE) return "fan_preset_large";
        return null;
    }
    void setFanAppMode(int v) {
        sp.edit().putInt("fan_app_mode", FanProfile.normalizeMode(v)).apply();
    }

    /** Saved Pavo STOCK edit; null/absent means the firmware stock curve. */
    String fanStockCurve() {
        return getString("fan_stock_curve", null);
    }
    void setFanStockCurve(String curve) {
        if (curve != null && !curve.isEmpty()) {
            sp.edit().putString("fan_stock_curve",
                    FanCurve.sanitizeCurve(curve, FanCurve.STOCK_DEFAULT)).apply();
        }
    }
    void resetFanStockCurve() {
        sp.edit().remove("fan_stock_curve").apply();
    }
    boolean hasFanStockCurve() {
        return sp.contains("fan_stock_curve");
    }
    int fanHoldTargetC() {
        return clamp(getInt("fan_hold_target_c", 65), 30, 95);
    }
    void setFanHoldTargetC(int v) {
        sp.edit().putInt("fan_hold_target_c", clamp(v, 30, 95)).apply();
    }
    String fanHoldCurve() {
        return getString("fan_hold_curve", null);
    }
    void setFanHoldCurve(String curve) {
        if (curve != null && !curve.isEmpty()) {
            sp.edit().putString("fan_hold_curve",
                    FanCurve.sanitizeCurve(curve, FanCurve.holdDisplayCurve(65, 100)))
                    .apply();
        }
    }
    void resetFanHoldCurve() {
        sp.edit().remove("fan_hold_curve").apply();
    }
    int fanHoldDuty() {
        return clamp(getInt("fan_hold_duty", 100), 0, 100);
    }
    void setFanHoldDuty(int v) {
        sp.edit().putInt("fan_hold_duty", clamp(v, 0, 100)).apply();
    }
    void setFanManualPercent(int v) {
        sp.edit().putInt("fan_manual_percent", clamp(v, 10, 100)).apply();
    }
    void setFanCurve(String v) {
        sp.edit().putString("fan_curve", FanCurve.sanitizeCurve(
                v == null ? FanCurve.DEFAULT : v, FanCurve.DEFAULT)).apply();
    }

    /** Whether Pavo has written the blower since the last firmware hand-back. */
    boolean fanPavoTouched() {
        return getBoolean("fan_pavo_touched", false);
    }
    boolean hasFanPavoTouched() {
        return sp.contains("fan_pavo_touched");
    }
    void setFanPavoTouched(boolean value) {
        sp.edit().putBoolean("fan_pavo_touched", value).apply();
    }

    /** Original hwmon pwm1_enable / pwm1 values captured before Pavo's first write. */
    int fanHwmonOrigEnable() {
        return clamp(getInt("fan_hwmon_orig_enable", 2), 0, 2);
    }
    int fanHwmonOrigPwm() {
        return clamp(getInt("fan_hwmon_orig_pwm", -1), -1, 255);
    }
    void setFanHwmonOriginal(int enable, int pwm) {
        sp.edit().putInt("fan_hwmon_orig_enable", clamp(enable, 0, 2))
                .putInt("fan_hwmon_orig_pwm", clamp(pwm, -1, 255)).apply();
    }
    boolean hasFanHwmonOriginal() {
        return sp.contains("fan_hwmon_orig_enable");
    }

    int rgbMode() { return clamp(getInt("rgb_mode", RgbControl.MODE_OFF), 0, 6); }    int rgbColor() { return getInt("rgb_color", 0xFF2BE0D8); }
    int rgbBrightness() { return clamp(getInt("rgb_brightness", 50), 1, 100); }
    int rgbSpeed() { return clamp(getInt("rgb_speed", 100), 10, 300); }
    boolean rgbLeft() { return getBoolean("rgb_left", true); }
    boolean rgbRight() { return getBoolean("rgb_right", true); }
    void setRgbMode(int v) { sp.edit().putInt("rgb_mode", clamp(v, 0, 6)).apply(); }
    void setRgbColor(int v) { sp.edit().putInt("rgb_color", v).apply(); }
    void setRgbBrightness(int v) {
        sp.edit().putInt("rgb_brightness", clamp(v, 1, 100)).apply();
    }
    void setRgbSpeed(int v) {
        sp.edit().putInt("rgb_speed", clamp(v, 10, 300)).apply();
    }
    void setRgbLeft(boolean v) { sp.edit().putBoolean("rgb_left", v).apply(); }
    void setRgbRight(boolean v) { sp.edit().putBoolean("rgb_right", v).apply(); }

    /**
     * Feature switch for the RGB app. Fresh installs leave the stick rings
     * dark until setup or the RGB app turns them on explicitly.
     */
    boolean rgbEnabled() { return getBoolean("rgb_enabled", false); }

    void setRgbEnabled(boolean v) { sp.edit().putBoolean("rgb_enabled", v).apply(); }

    /**
     * Per-stick mode and colour. Builds without the new keys migrate from the
     * old shared mode plus the two enable flags, so an upgrade keeps the same
     * look instead of resetting both rings.
     */
    int rgbLeftMode() {
        if (sp.contains("rgb_left_mode")) {
            return clamp(getInt("rgb_left_mode", RgbControl.MODE_OFF), 0, 6);
        }
        return rgbLeft() ? rgbMode() : RgbControl.MODE_OFF;
    }

    int rgbRightMode() {
        if (sp.contains("rgb_right_mode")) {
            return clamp(getInt("rgb_right_mode", RgbControl.MODE_OFF), 0, 6);
        }
        return rgbRight() ? rgbMode() : RgbControl.MODE_OFF;
    }

    int rgbLeftColor() {
        return getInt("rgb_left_color", rgbColor());
    }

    int rgbRightColor() {
        return getInt("rgb_right_color", rgbColor());
    }

    void setRgbLeftMode(int v) { sp.edit().putInt("rgb_left_mode", clamp(v, 0, 6)).apply(); }
    void setRgbRightMode(int v) { sp.edit().putInt("rgb_right_mode", clamp(v, 0, 6)).apply(); }
    void setRgbLeftColor(int v) { sp.edit().putInt("rgb_left_color", v).apply(); }
    void setRgbRightColor(int v) { sp.edit().putInt("rgb_right_color", v).apply(); }

    /**
     * True when both sticks share one colour and mode. Upgrades from the
     * single-mode build default to linked; a build that already stored
     * per-stick settings keeps them separate.
     */
    boolean rgbLinked() {
        return getBoolean("rgb_linked", !sp.contains("rgb_left_mode"));
    }

    void setRgbLinked(boolean v) { sp.edit().putBoolean("rgb_linked", v).apply(); }

    /** Last non-off mode, restored when a stick is toggled back on. */
    int rgbLeftLastMode() {
        return clamp(getInt("rgb_left_last_mode", RgbControl.MODE_STATIC), 0, 6);
    }

    int rgbRightLastMode() {
        return clamp(getInt("rgb_right_last_mode", RgbControl.MODE_STATIC), 0, 6);
    }

    void setRgbLeftLastMode(int v) {
        sp.edit().putInt("rgb_left_last_mode", clamp(v, 0, 6)).apply();
    }

    void setRgbRightLastMode(int v) {
        sp.edit().putInt("rgb_right_last_mode", clamp(v, 0, 6)).apply();
    }

    /** UI size: auto, 90, 100, 110 or 120 percent. */
    String uiScaleMode() {
        String value = getString("ui_scale_mode", "auto");
        if ("90".equals(value) || "100".equals(value) || "110".equals(value)
                || "120".equals(value)) {
            return value;
        }
        return "auto";
    }

    void setUiScaleMode(String value) {
        String mode = "auto";
        if ("90".equals(value) || "100".equals(value) || "110".equals(value)
                || "120".equals(value)) {
            mode = value;
        }
        sp.edit().putString("ui_scale_mode", mode).apply();
    }

    int drawerOverlayAlpha() { return clamp(getInt("drawer_overlay_alpha", 100), 20, 100); }
    int drawerOverlayWidthScale() {
        return clamp(getInt("drawer_overlay_width_scale", 100), 70, 170);
    }
    int drawerOverlayIconDp() {
        return clamp(getInt("drawer_overlay_icon_dp", 52), 34, 76);
    }
    void setDrawerOverlayIconDp(int value) {
        sp.edit().putInt("drawer_overlay_icon_dp", clamp(value, 34, 76)).apply();
    }
    String drawerFavorites() { return getString("drawer_favorites", ""); }

    // Pinned shortcuts the user removed from home. Android keeps the system
    // pin until the owning app releases it, so remember the dismissal and do
    // not re-add it during the pinned-shortcut sync.
    private static final String KEY_PINNED_DISMISSED = "pinned_shortcut_dismissed";

    java.util.Set<String> dismissedPinnedShortcuts() {
        return new java.util.HashSet<>(getStringSet(KEY_PINNED_DISMISSED,
                java.util.Collections.emptySet()));
    }

    boolean isPinnedShortcutDismissed(String url) {
        return url != null && !url.isEmpty()
                && getStringSet(KEY_PINNED_DISMISSED,
                        java.util.Collections.emptySet()).contains(url);
    }

    void dismissPinnedShortcut(String url) {
        if (url == null || url.isEmpty()) return;
        java.util.Set<String> set = dismissedPinnedShortcuts();
        if (set.add(url)) {
            sp.edit().putStringSet(KEY_PINNED_DISMISSED, set).apply();
        }
    }

    void restorePinnedShortcut(String url) {
        if (url == null || url.isEmpty()) return;
        java.util.Set<String> set = dismissedPinnedShortcuts();
        if (set.remove(url)) {
            sp.edit().putStringSet(KEY_PINNED_DISMISSED, set).apply();
        }
    }

    /** Master switch for Pavo's fan control: off leaves the fan to the firmware. */
    boolean fanControlEnabled() { return getBoolean("fan_control_enabled", false); }

    void setFanControlEnabled(boolean value) {
        sp.edit().putBoolean("fan_control_enabled", value).apply();
    }

    /** Global Auto performance/fan controller (Adaptive Engine v15). */
    boolean autoPerfEnabled() { return getBoolean("auto_perf_enabled", false); }

    void setAutoPerfEnabled(boolean value) {
        sp.edit().putBoolean("auto_perf_enabled", value).apply();
    }

    /** Auto fan bias selected from Fan Control / Quick Controls: silent, auto or cool. */
    String autoPerfFanBias() {
        return AutoPerfTuner.normalizeFanBias(
                getString("auto_perf_fan_bias", AutoPerfTuner.FAN_BIAS_AUTO));
    }

    void setAutoPerfFanBias(String value) {
        sp.edit().putString("auto_perf_fan_bias",
                AutoPerfTuner.normalizeFanBias(value)).apply();
    }

    /** Master switch for the clock-cap hold and per-app tuner services. */
    boolean tunerServicesEnabled() { return getBoolean("tuner_services_enabled", false); }

    void setTunerServicesEnabled(boolean value) {
        sp.edit().putBoolean("tuner_services_enabled", value).apply();
    }

    boolean perfHoldEnabled() { return getBoolean("perf_hold_enabled", true); }
    boolean hasPerfHoldEnabled() { return sp.contains("perf_hold_enabled"); }
    /** Junction temperature at which the hold lets the firmware take over. */
    int perfHoldLimitC() { return clamp(getInt("perf_hold_limit_c", 95), 60, 100); }

    void setPerfHoldEnabled(boolean value) {
        sp.edit().putBoolean("perf_hold_enabled", value).apply();
    }

    String perfPacingOriginals() { return getString("perf_pacing_orig", ""); }
    void setPerfPacingOriginals(String value) {
        sp.edit().putString("perf_pacing_orig", value == null ? "" : value).apply();
    }

    boolean perfHoldMigrated() { return getBoolean("perf_hold_migrated", false); }

    void setPerfHoldMigrated(boolean value) {
        sp.edit().putBoolean("perf_hold_migrated", value).apply();
    }

    /** Firmware performance_mode in force when Pavo last applied clocks. */
    int holdMode() { return getInt("hold_mode", -1); }

    void setHoldMode(int mode) { sp.edit().putInt("hold_mode", mode).apply(); }

    int tuneP0Max() { return getInt("tune_p0_max", 0); }
    int tuneP0Min() { return getInt("tune_p0_min", 0); }
    int tuneP6Max() { return getInt("tune_p6_max", 0); }
    int tuneP6Min() { return getInt("tune_p6_min", 0); }
    int tuneGpuMax() { return getInt("tune_gpu_max", 0); }
    int tuneGpuMin() { return getInt("tune_gpu_min", 0); }
    String tuneP0Gov() { return getString("tune_p0_gov", "walt"); }
    String tuneP6Gov() { return getString("tune_p6_gov", "walt"); }

    void setTuneTargets(int p0Max, int p0Min, String p0Gov,
                        int p6Max, int p6Min, String p6Gov,
                        int gpuMax, int gpuMin) {
        sp.edit()
                .putInt("tune_p0_max", p0Max)
                .putInt("tune_p0_min", p0Min)
                .putString("tune_p0_gov", p0Gov == null ? "walt" : p0Gov)
                .putInt("tune_p6_max", p6Max)
                .putInt("tune_p6_min", p6Min)
                .putString("tune_p6_gov", p6Gov == null ? "walt" : p6Gov)
                .putInt("tune_gpu_max", gpuMax)
                .putInt("tune_gpu_min", gpuMin)
                .apply();
    }

    void clearTuneTargets() {
        sp.edit()
                .putInt("tune_p0_max", 0)
                .putInt("tune_p0_min", 0)
                .putInt("tune_p6_max", 0)
                .putInt("tune_p6_min", 0)
                .putInt("tune_gpu_max", 0)
                .putInt("tune_gpu_min", 0)
                .apply();
    }

    void setDrawerOverlayAlpha(int value) {
        sp.edit().putInt("drawer_overlay_alpha", clamp(value, 20, 100)).apply();
    }
    void setDrawerOverlayWidthScale(int value) {
        sp.edit().putInt("drawer_overlay_width_scale", clamp(value, 70, 170)).apply();
    }
    void setDrawerFavorites(String value) {
        sp.edit().putString("drawer_favorites", value == null ? "" : value).apply();
    }

    // --- icon pack ---
    String iconPack() { return getString("icon_pack", ""); }

    // --- layout data ---
    String layoutJson() { return getString("layout", null); }
    String layoutBackup() { return getString("layout_backup", null); }
    String customJson() { return getString("custom", null); }

    // --- setters ---
    void setBlur(int v) { sp.edit().putInt("blur", v).apply(); }
    void setGlassPercent(int v) { sp.edit().putInt("glass", v).apply(); }
    void setDockSheen(int v) {
        sp.edit().putInt("dock_sheen", clamp(v, 0, 100)).apply();
    }
    void setCornerDp(int v) { sp.edit().putInt("corner", v).apply(); }
    void setLightGlass(boolean v) { sp.edit().putBoolean("light_glass", v).apply(); }
    void setWallpaperMode(int v) { sp.edit().putInt("wallpaper_mode", v).apply(); }
    void setClock24(boolean v) { sp.edit().putBoolean("clock24", v).apply(); }
    void setClockVisible(boolean v) { sp.edit().putBoolean("clock_visible", v).apply(); }
    void setClockScale(float v) {
        sp.edit().putFloat("clock_scale", Math.max(0.7f, Math.min(1.6f, v))).apply();
    }
    void setClockOffset(float dx, float dy) {
        sp.edit().putFloat("clock_dx", dx).putFloat("clock_dy", dy).apply();
    }
    void setClockCell(int page, int row, int col) {
        sp.edit().putInt("clock_page", Math.max(0, page))
                .putInt("clock_row", Math.max(0, row))
                .putInt("clock_col", Math.max(0, col)).apply();
    }
    void setWeatherVisible(boolean v) { sp.edit().putBoolean("weather_visible", v).apply(); }
    void setWeatherUseLocation(boolean v) { sp.edit().putBoolean("weather_location", v).apply(); }
    void setWeather(float temp, int code) {
        sp.edit().putFloat("weather_temp", temp).putInt("weather_code", code)
                .putLong("weather_at", System.currentTimeMillis()).apply();
    }
    void setClockColor(int v) { sp.edit().putInt("clock_color", v).apply(); }
    void setDateColor(int v) { sp.edit().putInt("date_color", v).apply(); }
    void setDockLabels(boolean v) { sp.edit().putBoolean("dock_labels", v).apply(); }
    void setHomeLabels(boolean v) { sp.edit().putBoolean("home_labels", v).apply(); }
    void setDrawerLabels(boolean v) { sp.edit().putBoolean("drawer_labels", v).apply(); }
    void setHomeCols(int v) { sp.edit().putInt("home_cols", clamp(v, 3, 8)).apply(); }
    void setHomeRows(int v) { sp.edit().putInt("home_rows", clamp(v, 2, 6)).apply(); }
    void setDrawerCols(int v) { sp.edit().putInt("drawer_cols", clamp(v, 4, 9)).apply(); }
    void setIconDp(int v) { sp.edit().putInt("icon_dp", clamp(v, 36, 72)).apply(); }
    void setDockCount(int v) { sp.edit().putInt("dock_count", clamp(v, 3, 8)).apply(); }
    void setDockScale(float v) {
        sp.edit().putFloat("dock_scale", Math.max(0.6f, Math.min(1.3f, v))).apply();
    }
    void setDockPosition(int v) {
        sp.edit().putInt("dock_position", clamp(v, DOCK_CENTER, DOCK_HIDDEN)).apply();
    }
    void setDockDrawerIndex(int v) {
        sp.edit().putInt("dock_drawer_index", clamp(v, 0, 8)).apply();
    }
    void setDockDrawerName(String v) {
        sp.edit().putString("dock_drawer_name",
                v == null || v.trim().isEmpty() ? "Apps" : v.trim()).apply();
    }
    void setStatsVisible(boolean v) { sp.edit().putBoolean("stats", v).apply(); }
    void setBluetoothStatusVisible(boolean v) { sp.edit().putBoolean("bt_status", v).apply(); }
    void setSoundStatusVisible(boolean v) { sp.edit().putBoolean("sound_status", v).apply(); }
    void setControllerRemapEnabled(boolean v) { sp.edit().putBoolean("remap_enabled", v).apply(); }
    void setBurnInProtection(boolean v) { sp.edit().putBoolean("burn_in_protection", v).apply(); }
    void setAutoHidePageDots(boolean v) { sp.edit().putBoolean("dots_auto_hide", v).apply(); }
    void setDockDrawerButton(boolean v) { sp.edit().putBoolean("dock_drawer_button", v).apply(); }
    void setDrawerGlass(boolean v) { sp.edit().putBoolean("drawer_glass", v).apply(); }
    void setDrawerMode(int v) { sp.edit().putInt("drawer_mode", v).apply(); }
    void setDrawerButtonPopup(boolean v) { sp.edit().putBoolean("drawer_button_popup", v).apply(); }
    void setPageAnimation(String v) { sp.edit().putString("page_animation", v == null ? "slide" : v).apply(); }
    void setSleepEnabled(boolean v) { sp.edit().putBoolean("sleep_enabled", v).apply(); }
    void setSleepMethod(String v) {
        sp.edit().putString("sleep_method", "root".equals(v) ? "root" : "accessibility").apply();
    }
    void setPerfOverlay(boolean v) { sp.edit().putBoolean("perf_overlay", v).apply(); }
    void setPerfOverlayPosition(int x, int y) {
        sp.edit().putInt("perf_overlay_x", x).putInt("perf_overlay_y", y).apply();
    }
    void setPerfOverlayScale(float v) {
        sp.edit().putFloat("perf_overlay_scale", Math.max(0.55f, Math.min(1.8f, v))).apply();
    }
    void setPerfOverlayAlpha(int v) {
        sp.edit().putInt("perf_overlay_alpha", clamp(v, 25, 100)).apply();
    }
    void setPerfLogging(boolean v) { sp.edit().putBoolean("perf_logging", v).apply(); }
    void setPerfCpuTemp(boolean v) { sp.edit().putBoolean("perf_cpu_temp", v).apply(); }
    void setPerfCpuClock(boolean v) { sp.edit().putBoolean("perf_cpu_clock", v).apply(); }
    void setPerfCpuUsage(boolean v) { sp.edit().putBoolean("perf_cpu_usage", v).apply(); }
    void setPerfGpuTemp(boolean v) { sp.edit().putBoolean("perf_gpu_temp", v).apply(); }
    void setPerfGpuClock(boolean v) { sp.edit().putBoolean("perf_gpu_clock", v).apply(); }
    void setPerfGpuUsage(boolean v) { sp.edit().putBoolean("perf_gpu_usage", v).apply(); }
    void setPerfFps(boolean v) { sp.edit().putBoolean("perf_fps", v).apply(); }
    void setPerfFpsGraph(boolean v) { sp.edit().putBoolean("perf_fps_graph", v).apply(); }
    void setPerfBattery(boolean v) { sp.edit().putBoolean("perf_battery", v).apply(); }
    void setPerfFan(boolean v) { sp.edit().putBoolean("perf_fan", v).apply(); }
    void setPerfRam(boolean v) { sp.edit().putBoolean("perf_ram", v).apply(); }
    void setEqEnabled(boolean v) { sp.edit().putBoolean("eq_enabled", v).apply(); }
    void setEqBand(int index, int millibels) {
        sp.edit().putInt("eq_band" + clamp(index, 0, EQ_BANDS - 1),
                clamp(millibels, -1200, 1200)).apply();
    }
    String quickControllerRaw() { return getString("quick_controller_raw", ""); }

    void setQuickControllerRaw(String value) {
        sp.edit().putString("quick_controller_raw", value == null ? "" : value).apply();
    }

    String quickCombo() { return getString("quick_combo", ""); }

    void setQuickCombo(String value) {
        sp.edit().putString("quick_combo", value == null ? "" : value).apply();
    }

    // --- controller scope ---
    /** Off: remapping applies only while Pavo is on screen. */
    boolean controllerSystemWide() { return getBoolean("controller_system_wide", false); }

    void setControllerSystemWide(boolean value) {
        sp.edit().putBoolean("controller_system_wide", value).apply();
    }

    // --- recents sheet ---
    /** Off on a fresh install; the Recents card in Overlay & Drawer enables it. */
    boolean recentsOverlayEnabled() { return getBoolean("recents_overlay", false); }

    void setRecentsOverlayEnabled(boolean value) {
        sp.edit().putBoolean("recents_overlay", value).apply();
    }

    String recentsLongRaw() {
        return getString("recents_long_raw", DEFAULT_CONTROLLER_RAW);
    }

    void setRecentsLongRaw(String key) {
        sp.edit().putString("recents_long_raw", key == null ? "" : key).apply();
    }

    static final String DEFAULT_RECENTS_SHORT_RAW = "KEY_BACK";

    String recentsShortRaw() {
        return getString("recents_short_raw", DEFAULT_RECENTS_SHORT_RAW);
    }

    void setRecentsShortRaw(String key) {
        sp.edit().putString("recents_short_raw", key == null ? "" : key).apply();
    }

    int recentsHeightPercent() { return clamp(getInt("recents_height", 100), 60, 170); }

    void setRecentsHeightPercent(int value) {
        sp.edit().putInt("recents_height", clamp(value, 60, 170)).apply();
    }

    String perfCombo() { return getString("perf_combo", ""); }
    void setPerfCombo(String value) {
        sp.edit().putString("perf_combo", value == null ? "" : value).apply();
    }
    String drawerCombo() { return getString("drawer_combo", ""); }
    void setDrawerCombo(String value) {
        sp.edit().putString("drawer_combo", value == null ? "" : value).apply();
    }
    void setPerfControllerRaw(String key) {
        sp.edit().putString("perf_controller_raw", key == null ? "" : key).apply();
    }
    int iconShape() {
        int v = Math.max(0, Math.min(IconShape.COUNT - 1, getInt("icon_shape", 0)));
        IconShape.current = v;
        return v;
    }
    void setIconShape(int v) {
        IconShape.current = v;
        sp.edit().putInt("icon_shape", v).apply();
    }
    int displayFont() {
        return clamp(getInt("display_font", Fonts.DEFAULT_DISPLAY),
                0, Fonts.DISPLAY_COUNT - 1);
    }
    void setDisplayFont(int v) {
        sp.edit().putInt("display_font", clamp(v, 0, Fonts.DISPLAY_COUNT - 1)).apply();
        Fonts.invalidate();
    }
    int textFont() {
        return clamp(getInt("text_font", Fonts.DEFAULT_TEXT),
                0, Fonts.TEXT_COUNT - 1);
    }
    void setTextFont(int v) {
        sp.edit().putInt("text_font", clamp(v, 0, Fonts.TEXT_COUNT - 1)).apply();
        Fonts.invalidate();
    }
    void setIconPack(String v) {
        sp.edit().putString("icon_pack", v == null ? "" : v).apply();
    }
    void setLayoutJson(String v) { sp.edit().putString("layout", v).commit(); }
    void setLayoutBackup(String v) { sp.edit().putString("layout_backup", v).commit(); }
    void setCustomJson(String v) { sp.edit().putString("custom", v).commit(); }

    /** Persist layout, customs and their rollback copies in one async write. */
    void saveStore(String layout, String custom, String layoutBackup, String customBackup) {
        SharedPreferences.Editor edit = sp.edit();
        if (layout != null) edit.putString("layout", layout);
        if (custom != null) edit.putString("custom", custom);
        if (layoutBackup != null && !layoutBackup.isEmpty()) {
            edit.putString("layout_backup", layoutBackup);
        }
        if (customBackup != null && !customBackup.isEmpty()) {
            edit.putString("custom_backup", customBackup);
        }
        edit.apply();
    }
    String customBackup() { return getString("custom_backup", null); }
    void setCustomBackup(String v) { sp.edit().putString("custom_backup", v).commit(); }

    /** Reset style only; keeps the user's layout and customisations. */
    void resetStyle() {
        sp.edit()
                .remove("blur").remove("glass").remove("dock_sheen")
                .remove("corner").remove("light_glass")
                .remove("wallpaper_mode").remove("clock24").remove("clock_visible")
                .remove("clock_scale").remove("weather_visible").remove("weather_location")
                .remove("clock_dx").remove("clock_dy")
                .remove("clock_page").remove("clock_row").remove("clock_col")
                .remove("clock_color").remove("date_color")
                .remove("color_saturation").remove("glow_strength")
                .remove("dock_labels").remove("home_labels").remove("drawer_labels")
                .remove("home_cols").remove("home_rows").remove("drawer_cols")
                .remove("icon_dp").remove("stats").remove("dock_drawer_button")
                .remove("drawer_mode").remove("dock_count").remove("drawer_glass")
                .remove("drawer_button_popup").remove("icon_pack")
                .remove("page_animation")
                .remove("dock_scale").remove("dock_position")
                .remove("dock_drawer_index")
                .remove("dots_auto_hide")
                .remove("wallpaper_video").remove("wallpaper_history_path")
                .remove("wallpaper_builtin")
                .remove("icon_shape").remove("display_font").remove("text_font")
                .remove("theme_accent")
                .remove("panel_saturation").remove("panel_temperature")
                .remove("panel_red").remove("panel_green").remove("panel_blue")
                .remove("panel_hdr_enabled")
                .remove("quick_handle_visible").remove("quick_handle_width")
                .remove("quick_handle_height").remove("quick_handle_alpha")
                .remove("quick_handle_edge").remove("quick_handle_pos")
                .remove("perf_overlay_scale").remove("perf_overlay_alpha")
                .remove("perf_overlay_horizontal").remove("perf_overlay_x")
                .remove("perf_overlay_y")
                .remove("dock_transparency").remove("menu_transparency")
                .remove("app_drawer_transparency").remove("popup_drawer_transparency")
                .remove("settings_transparency").remove("builtin_transparency")
                .remove("folder_transparency").remove("dock_saturation")
                .remove("dock_darkness").remove("drawer_saturation")
                .remove("drawer_darkness").remove("folder_saturation")
                .remove("folder_darkness").remove("popup_drawer_saturation")
                .remove("popup_drawer_darkness").remove("settings_saturation")
                .remove("settings_darkness").remove("menu_saturation")
                .remove("menu_darkness").remove("builtin_saturation")
                .remove("builtin_darkness")
                .remove("drawer_overlay_alpha").remove("drawer_overlay_width_scale")
                .remove("drawer_overlay_icon_dp").remove("ui_scale_mode")
                .remove("perf_refresh_ms")
                .apply();
        IconShape.current = IconShape.ROUNDED;
        Fonts.invalidate();
    }


    // --- type-safe reads (a malformed restored value must never crash the app) ---
    private int getInt(String key, int def) {
        try { return sp.getInt(key, def); }
        catch (ClassCastException e) { sp.edit().remove(key).apply(); return def; }
    }
    private boolean getBoolean(String key, boolean def) {
        try { return sp.getBoolean(key, def); }
        catch (ClassCastException e) { sp.edit().remove(key).apply(); return def; }
    }
    private float getFloat(String key, float def) {
        try { return sp.getFloat(key, def); }
        catch (ClassCastException e) { sp.edit().remove(key).apply(); return def; }
    }
    private long getLong(String key, long def) {
        try { return sp.getLong(key, def); }
        catch (ClassCastException e) { sp.edit().remove(key).apply(); return def; }
    }
    private String getString(String key, String def) {
        try { return sp.getString(key, def); }
        catch (ClassCastException e) { sp.edit().remove(key).apply(); return def; }
    }
    private java.util.Set<String> getStringSet(String key, java.util.Set<String> def) {
        try { return sp.getStringSet(key, def); }
        catch (ClassCastException e) { sp.edit().remove(key).apply(); return def; }
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
