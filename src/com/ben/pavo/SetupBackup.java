package com.ben.pavo;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Portable snapshot of the launcher and the Pavo settings that shape it.
 *
 * The archive deliberately uses ordinary ZIP + JSON rather than an opaque
 * database so a backup remains inspectable. Live AppWidget host bindings are
 * owned by Android and are not serialisable; their placement and provider
 * information are preserved in the layout so they can be restored when the
 * same bindings still exist.
 */
final class SetupBackup {
    static final String MIME = "application/zip";
    static final int FORMAT = 1;

    private static final String APP_ID = "com.ben.pavo";
    private static final String MANIFEST = "manifest.json";
    private static final String PREFS = "prefs.json";
    private static final String FILES = "files/";
    private static final long MAX_ENTRY_BYTES = 24L * 1024L * 1024L;
    private static final long MAX_TOTAL_BYTES = 64L * 1024L * 1024L;
    private static final String[] PRESERVE_IF_ABSENT = {
            "pserver_input_migrated",
            "perf_panel_modular",
            "feature_defaults_v2",
            "default_wallpapers_migrated_v1",
            "layout_seeded"
    };
    private static final Pattern SAFE_FILE = Pattern.compile("[A-Za-z0-9._-]+");

    private static final String[] PREF_FILES = {
            Prefs.FILE,
            "aurora_tune",
            "aurora_fan_profiles",
            "aurora_touchmap",
            "aurora_game_refresh"
            // device_health is deliberately excluded: charge separation/limit
            // rules are hardware safety state and must be re-opted-in locally.
    };

    private static final String[] FIXED_FILES = {
            "wallpaper.png",
            "dock_icon.png",
            "controller_map.conf"
    };

    private SetupBackup() {
    }

    static final class Snapshot {
        String archiveName;
        long exportedAt;
        int pageCount;
        int itemCount;
        int widgetCount;
        int customIconCount;
        int prefFileCount;
        JSONObject prefs;
        final Map<String, byte[]> files = new LinkedHashMap<>();
    }

    /**
     * Writes a complete setup archive into the public Downloads collection and
     * returns its display name.
     */
    static String export(Context context) throws Exception {
        Context app = context.getApplicationContext();
        long now = System.currentTimeMillis();
        String stamp = new SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.US)
                .format(new Date(now));
        String fileName = "aurora-setup-" + stamp + ".zip";

        JSONObject prefsRoot = new JSONObject();
        JSONArray prefNames = new JSONArray();
        int prefCount = 0;
        for (String name : PREF_FILES) {
            SharedPreferences sp = app.getSharedPreferences(name, Context.MODE_PRIVATE);
            prefsRoot.put(name, encodePreferences(sp));
            prefNames.put(name);
            prefCount++;
        }

        List<String> fileNames = collectFiles(app);
        int[] counts = launcherCounts(
                app.getSharedPreferences(Prefs.FILE, Context.MODE_PRIVATE));
        int iconCount = 0;
        for (String name : fileNames) {
            if (name.startsWith("icon_")) iconCount++;
        }

        JSONObject manifest = new JSONObject();
        manifest.put("app", app.getPackageName());
        manifest.put("format", FORMAT);
        manifest.put("exportedAt", now);
        manifest.put("versionName", versionName(app));
        manifest.put("prefs", prefNames);
        JSONArray files = new JSONArray();
        for (String name : fileNames) files.put(name);
        manifest.put("files", files);
        manifest.put("pages", counts[0]);
        manifest.put("items", counts[1]);
        manifest.put("widgets", counts[2]);
        manifest.put("customIcons", iconCount);

        ContentResolver resolver = app.getContentResolver();
        Uri uri = null;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
            values.put(MediaStore.MediaColumns.MIME_TYPE, MIME);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new IOException("Downloads collection unavailable");

            OutputStream raw = resolver.openOutputStream(uri);
            if (raw == null) throw new IOException("Could not open download");
            try (ZipOutputStream zip = new ZipOutputStream(
                    new BufferedOutputStream(raw))) {
                writeJson(zip, MANIFEST, manifest);
                writeJson(zip, PREFS, prefsRoot);
                long totalBytes = 0L;
                for (String name : fileNames) {
                    File f = new File(app.getFilesDir(), name);
                    if (!f.isFile()) continue;
                    if (f.length() > MAX_ENTRY_BYTES) {
                        throw new IOException("A setup file is too large to back up");
                    }
                    totalBytes += f.length();
                    if (totalBytes > MAX_TOTAL_BYTES) {
                        throw new IOException("The setup files are too large to back up");
                    }
                    zip.putNextEntry(new ZipEntry(FILES + name));
                    try (InputStream in = new BufferedInputStream(
                            new FileInputStream(f))) {
                        copy(in, zip);
                    }
                    zip.closeEntry();
                }
            }

            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
            return fileName;
        } catch (Throwable t) {
            if (uri != null) {
                try {
                    resolver.delete(uri, null, null);
                } catch (Throwable ignored) {
                }
            }
            if (t instanceof Exception) throw (Exception) t;
            throw new IOException(t);
        }
    }

    /** Parses and validates a setup archive without modifying anything. */
    static Snapshot read(Context context, Uri uri) throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        long total = 0L;
        ContentResolver resolver = context.getContentResolver();
        try (InputStream raw = resolver.openInputStream(uri)) {
            if (raw == null) throw new IOException("Could not open backup");
            try (ZipInputStream zip = new ZipInputStream(
                    new BufferedInputStream(raw))) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    if (entry.isDirectory()) continue;
                    String entryName = entry.getName();
                    if (entryName == null || entryName.isEmpty()) {
                        throw new IOException("Invalid backup entry");
                    }
                    if (entries.containsKey(entryName)) {
                        throw new IOException("Duplicate backup entry");
                    }
                    byte[] data = readLimited(zip, MAX_ENTRY_BYTES);
                    total += data.length;
                    if (total > MAX_TOTAL_BYTES) {
                        throw new IOException("Backup is too large");
                    }
                    entries.put(entryName, data);
                }
            }
        }
        if (entries.isEmpty()) throw new IOException("Backup is empty");

        byte[] manifestBytes = entries.get(MANIFEST);
        byte[] prefsBytes = entries.get(PREFS);
        if (manifestBytes == null || prefsBytes == null) {
            throw new IOException("Not an Pavo setup backup");
        }

        JSONObject manifest = new JSONObject(
                new String(manifestBytes, StandardCharsets.UTF_8));
        if (!APP_ID.equals(manifest.optString("app"))
                || manifest.optInt("format", 0) != FORMAT) {
            throw new IOException("Unsupported Pavo setup backup");
        }

        Snapshot snapshot = new Snapshot();
        snapshot.exportedAt = manifest.optLong("exportedAt", 0L);
        snapshot.pageCount = Math.max(0, manifest.optInt("pages", 0));
        snapshot.itemCount = Math.max(0, manifest.optInt("items", 0));
        snapshot.widgetCount = Math.max(0, manifest.optInt("widgets", 0));
        snapshot.customIconCount = Math.max(0, manifest.optInt("customIcons", 0));
        snapshot.prefs = new JSONObject(
                new String(prefsBytes, StandardCharsets.UTF_8));
        validatePrefs(null, snapshot.prefs, false);
        snapshot.prefFileCount = snapshot.prefs.length();

        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            String name = e.getKey();
            if (!name.startsWith(FILES)) continue;
            String fileName = name.substring(FILES.length());
            if (!isAllowedRestoreFile(fileName)) continue;
            snapshot.files.put(fileName, e.getValue());
        }
        snapshot.archiveName = snapshot.exportedAt > 0
                ? new SimpleDateFormat("MMM d, yyyy, HH:mm", Locale.US)
                        .format(new Date(snapshot.exportedAt))
                : "Pavo setup";
        return snapshot;
    }

    /**
     * Applies a previously parsed snapshot. Files are written before preferences
     * so a failure never leaves the launcher pointing at a half-imported icon.
     */
    static void apply(Context context, Snapshot snapshot) throws Exception {
        if (snapshot == null || snapshot.prefs == null) {
            throw new IOException("Nothing to restore");
        }
        Context app = context.getApplicationContext();
        // Validate every preference before touching files or preferences.
        validatePrefs(app, snapshot.prefs, true);
        File filesDir = app.getFilesDir();
        if (!filesDir.exists() && !filesDir.mkdirs()) {
            throw new IOException("App storage unavailable");
        }

        for (Map.Entry<String, byte[]> e : snapshot.files.entrySet()) {
            String name = e.getKey();
            if (!isAllowedRestoreFile(name)) continue;
            File target = new File(filesDir, name);
            File parent = target.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new IOException("App storage unavailable");
            }
            try (FileOutputStream out = new FileOutputStream(target)) {
                out.write(e.getValue());
                out.flush();
            }
        }

        for (String name : PREF_FILES) {
            JSONObject values = snapshot.prefs.optJSONObject(name);
            SharedPreferences sp = app.getSharedPreferences(name, Context.MODE_PRIVATE);
            Map<String, ?> current = sp.getAll();
            SharedPreferences.Editor edit = sp.edit();
            Set<String> restoreKeys = new HashSet<>();
            if (values != null) {
                JSONArray keys = values.names();
                if (keys != null) {
                    for (int i = 0; i < keys.length(); i++) {
                        String key = keys.getString(i);
                        if (isSecretKey(key)) continue;
                        JSONObject encoded = values.optJSONObject(key);
                        if (encoded == null) {
                            throw new IOException("Invalid preference in " + name);
                        }
                        String t = encoded.optString("t", "s");
                        if (!restoreTypeAllowed(name, key, t, current.get(key))
                                || !restoreValueAllowed(name, key, encoded)) {
                            throw new IOException("Invalid preference in " + name);
                        }
                        restoreKeys.add(key);
                        putPreference(edit, key, encoded);
                    }
                }
            }
            // Missing preference files are cleared explicitly: a backup that
            // omits a file must not leave stale local tuning/fan data behind.
            for (String existing : new ArrayList<>(current.keySet())) {
                if (isSecretKey(existing)) continue;
                if (restoreKeys.contains(existing)) continue;
                boolean preserve = false;
                for (String keep : PRESERVE_IF_ABSENT) {
                    if (keep.equals(existing)) { preserve = true; break; }
                }
                if (!preserve) edit.remove(existing);
            }
            if (!edit.commit()) {
                throw new IOException("Could not save " + name);
            }
        }
    }

    /**
     * Validates the preference section before restore. Structural and schema
     * checks always run; when checkExisting is true the type of an existing
     * local value is checked as well so SharedPreferences never receives a
     * mismatched value.
     */
    private static void validatePrefs(Context context, JSONObject prefsRoot,
                                      boolean checkExisting) throws IOException {
        if (prefsRoot == null) throw new IOException("Missing preferences");
        if (!(prefsRoot.opt(Prefs.FILE) instanceof JSONObject)) {
            throw new IOException("Backup is missing app settings");
        }
        for (String name : PREF_FILES) {
            Object rawFile = prefsRoot.opt(name);
            if (rawFile == null || rawFile == JSONObject.NULL) continue;
            if (!(rawFile instanceof JSONObject)) {
                throw new IOException("Invalid preference file " + name);
            }
            JSONObject values = (JSONObject) rawFile;
            Map<String, ?> existingMap = null;
            if (checkExisting && context != null) {
                existingMap = context.getSharedPreferences(name, Context.MODE_PRIVATE).getAll();
            }
            JSONArray keys = values.names();
            if (keys == null) continue;
            for (int i = 0; i < keys.length(); i++) {
                String key = keys.optString(i, null);
                if (key == null || key.isEmpty() || key.length() > 256) {
                    throw new IOException("Invalid preference name");
                }
                if (isSecretKey(key)) continue;
                Object rawItem = values.opt(key);
                if (!(rawItem instanceof JSONObject)) {
                    throw new IOException("Invalid preference value for " + key);
                }
                JSONObject encoded = (JSONObject) rawItem;
                String type = encoded.optString("t", "s");
                if (!validPreferenceShape(type, encoded.opt("v"))) {
                    throw new IOException("Invalid preference type for " + key);
                }
                Object existing = existingMap == null ? null : existingMap.get(key);
                if (!restoreTypeAllowed(name, key, type, existing)
                        || !restoreValueAllowed(name, key, encoded)) {
                    throw new IOException("Invalid preference value for " + key);
                }
            }
            if (Prefs.FILE.equals(name)) validateTuneTargets(values);
        }
    }

    private static boolean validPreferenceShape(String type, Object raw) {
        if (type == null) return false;
        switch (type) {
            case "b":
                return raw instanceof Boolean;
            case "i":
                return isIntegral(raw, Integer.MIN_VALUE, Integer.MAX_VALUE);
            case "l":
                return isIntegral(raw, Long.MIN_VALUE, Long.MAX_VALUE);
            case "f":
                return raw instanceof Number
                        && Double.isFinite(((Number) raw).doubleValue());
            case "s":
                return raw instanceof String
                        && ((String) raw).length() <= 4 * 1024 * 1024;
            case "ss": {
                if (!(raw instanceof JSONArray)) return false;
                JSONArray list = (JSONArray) raw;
                for (int i = 0; i < list.length(); i++) {
                    if (!(list.opt(i) instanceof String)) return false;
                }
                return true;
            }
            default:
                return false;
        }
    }

    private static boolean isIntegral(Object raw, long min, long max) {
        if (!(raw instanceof Number)) return false;
        double value = ((Number) raw).doubleValue();
        if (!Double.isFinite(value) || value != Math.rint(value)) return false;
        return value >= min && value <= max;
    }

    private static boolean isAllowedTuneKey(String key) {
        if (key == null) return false;
        if ("global".equals(key) || "custom".equals(key)) return true;
        if (key.startsWith("preset:")) {
            String name = key.substring("preset:".length());
            for (String preset : PerfProfiles.PRESETS) {
                if (preset.equals(name)) return true;
            }
            return false;
        }
        if (key.startsWith("app:")) {
            String pkg = key.substring("app:".length());
            return !pkg.isEmpty() && !pkg.trim().isEmpty();
        }
        return false;
    }

    private static void validateTuneTargets(JSONObject values) throws IOException {
        int[] maxs = new int[3];
        int[] mins = new int[3];
        boolean[] hasMax = new boolean[3];
        boolean[] hasMin = new boolean[3];
        String[] maxKeys = {"tune_p0_max", "tune_p6_max", "tune_gpu_max"};
        String[] minKeys = {"tune_p0_min", "tune_p6_min", "tune_gpu_min"};
        for (int i = 0; i < 3; i++) {
            JSONObject maxItem = values.optJSONObject(maxKeys[i]);
            if (maxItem != null) {
                hasMax[i] = true;
                maxs[i] = maxItem.optInt("v", -1);
            }
            JSONObject minItem = values.optJSONObject(minKeys[i]);
            if (minItem != null) {
                hasMin[i] = true;
                mins[i] = minItem.optInt("v", -1);
            }
            if (hasMax[i] && hasMin[i]) {
                if (maxs[i] < 0 || mins[i] < 0) {
                    throw new IOException("Invalid tuner targets");
                }
                if (maxs[i] == 0) {
                    if (mins[i] != 0) throw new IOException("Invalid tuner targets");
                } else if (mins[i] > maxs[i]) {
                    throw new IOException("Invalid tuner targets");
                }
            }
        }
    }

    private static JSONObject encodePreferences(SharedPreferences sp) throws Exception {
        JSONObject out = new JSONObject();
        for (Map.Entry<String, ?> e : sp.getAll().entrySet()) {
            String key = e.getKey();
            if (isSecretKey(key)) continue;
            Object value = e.getValue();
            if (value instanceof String && ((String) value).length() > 512 * 1024) continue;
            JSONObject item = new JSONObject();
            if (value instanceof Boolean) {
                item.put("t", "b");
                item.put("v", value);
            } else if (value instanceof Integer) {
                item.put("t", "i");
                item.put("v", value);
            } else if (value instanceof Long) {
                item.put("t", "l");
                item.put("v", value);
            } else if (value instanceof Float) {
                item.put("t", "f");
                float f = (Float) value;
                item.put("v", (Float.isNaN(f) || Float.isInfinite(f))
                        ? Float.toString(f) : f);
            } else if (value instanceof String) {
                item.put("t", "s");
                item.put("v", value);
            } else if (value instanceof Set) {
                item.put("t", "ss");
                JSONArray values = new JSONArray();
                for (Object v : (Set<?>) value) {
                    values.put(String.valueOf(v));
                }
                item.put("v", values);
            } else {
                item.put("t", "s");
                item.put("v", String.valueOf(value));
            }
            out.put(e.getKey(), item);
        }
        return out;
    }

    /** Reject restored values whose type does not match what the app stores. */
    private static boolean restoreTypeAllowed(String file, String key, String type,
                                              Object existing) {
        if (existing != null) {
            String have = existing instanceof Boolean ? "b"
                    : existing instanceof Integer ? "i"
                    : existing instanceof Long ? "l"
                    : existing instanceof Float ? "f"
                    : existing instanceof String ? "s"
                    : existing instanceof Set ? "ss" : "?";
            if (!have.equals(type)) return false;
        }
        if ("aurora_tune".equals(file)) {
            return isAllowedTuneKey(key) && "s".equals(type);
        }
        if ("aurora_fan_profiles".equals(file)) {
            return key.startsWith("app:") && key.length() > 4 && "s".equals(type);
        }
        if ("aurora_touchmap".equals(file)) {
            return touchMapTypeAllowed(key, type);
        }
        if ("pavo".equals(file)) {
            if (key.equals("layout") || key.equals("layout_backup")
                    || key.equals("custom") || key.equals("custom_backup")
                    || key.equals("auto_perf_fan_bias") || key.equals("perf_pacing_orig")
                    || key.equals("tune_p0_gov") || key.equals("tune_p6_gov")) {
                return "s".equals(type);
            }
            if (key.equals("defaults_seeded") || key.equals("setup_done")
                    || key.equals("layout_seeded")
                    || key.equals("defaults_applied") || key.equals("feature_defaults_v2")
                    || key.equals("fan_control_enabled") || key.equals("tuner_services_enabled")
                    || key.equals("rgb_enabled") || key.equals("perf_overlay")
                    || key.equals("auto_perf_enabled") || key.equals("big_core_kick")
                    || key.equals("perf_hold_enabled") || key.equals("perf_hold_migrated")
                    || key.equals("pserver_input_migrated") || key.equals("perf_panel_modular")
                    || key.equals("remap_rootless") || key.equals("fan_pavo_touched")) {
                return "b".equals(type);
            }
            if (key.equals("fan_app_mode") || key.equals("fan_manual_percent")
                    || key.equals("fan_hold_target_c") || key.equals("fan_hold_duty")
                    || key.equals("fan_response") || key.equals("fan_temp_source")
                    || key.equals("fan_hwmon_orig_enable") || key.equals("fan_hwmon_orig_pwm")
                    || key.equals("perf_hold_limit_c")
                    || key.equals("tune_p0_max") || key.equals("tune_p0_min")
                    || key.equals("tune_p6_max") || key.equals("tune_p6_min")
                    || key.equals("tune_gpu_max") || key.equals("tune_gpu_min")) {
                return "i".equals(type);
            }
            if (key.equals("fan_curve") || key.equals("fan_stock_curve")
                    || key.equals("fan_hold_curve") || key.equals("fan_preset_small")
                    || key.equals("fan_preset_medium") || key.equals("fan_preset_large")) {
                return "s".equals(type);
            }
        }
        return true;
    }

    private static boolean touchMapTypeAllowed(String key, String type) {
        if (key == null || type == null) return false;
        if (key.equals("enabled")) return "b".equals(type);
        if (key.equals("enabled_apps")) return "ss".equals(type);
        if (key.equals("target")) return "s".equals(type);
        if (key.equals("schema_version")) return "i".equals(type);
        if (key.equals("fab_x") || key.equals("fab_y")) return "i".equals(type);
        if (key.startsWith("layout:") || key.startsWith("stick:")
                || key.startsWith("right_zone:") || key.startsWith("combos:")) {
            return "s".equals(type);
        }
        if (key.startsWith("stick_enabled:")
                || key.startsWith("right_hold:")
                || key.startsWith("buttons_hidden:")
                || key.startsWith("joy_hidden_left:")
                || key.startsWith("joy_hidden_right:")) {
            return "b".equals(type);
        }
        if (key.startsWith("right_mode:")) return "i".equals(type);
        if (key.startsWith("card_x:") || key.startsWith("card_y:")
                || key.startsWith("combo_x:") || key.startsWith("combo_y:")
                || key.startsWith("joy_alpha_left:") || key.startsWith("joy_alpha_right:")) {
            return "f".equals(type);
        }
        return key.indexOf(':') < 0 && "s".equals(type);
    }

    /** Type + range/content validation for fan settings and per-app profiles. */
    private static boolean restoreValueAllowed(String file, String key, JSONObject item) {
        Object raw = item.opt("v");
        if ("aurora_tune".equals(file)) {
            if (!isAllowedTuneKey(key) || !(raw instanceof String)) return false;
            String value = (String) raw;
            if (value.length() > 4096) return false;
            TuneConfig cfg = TuneConfig.decode(value);
            return cfg != null && cfg.isUsable();
        }
        if ("aurora_fan_profiles".equals(file)) {
            if (!(raw instanceof String)) return false;
            String value = (String) raw;
            return key.startsWith("app:") && key.length() > 4 && value.length() <= 4096
                    && FanProfile.decode(value) != null;
        }
        if (!"pavo".equals(file)) return true;
        if (key.equals("auto_perf_fan_bias")) {
            if (!(raw instanceof String)) return false;
            String bias = (String) raw;
            return AutoPerfTuner.FAN_BIAS_SILENT.equals(bias)
                    || AutoPerfTuner.FAN_BIAS_AUTO.equals(bias)
                    || AutoPerfTuner.FAN_BIAS_COOL.equals(bias);
        }
        if (key.equals("perf_pacing_orig")) {
            if (!(raw instanceof String)) return false;
            String value = (String) raw;
            if (value.isEmpty()) return true;
            if (value.length() > 512) return false;
            String[] parts = value.split("\\|", -1);
            if (parts.length != 8) return false;
            for (String part : parts) {
                if (!part.equals("-") && !part.matches("[0-9]{1,10}")) return false;
            }
            return true;
        }
        if (key.equals("auto_perf_enabled") || key.equals("big_core_kick")
                || key.equals("perf_hold_enabled")) {
            return raw instanceof Boolean;
        }
        if (key.equals("perf_hold_limit_c")) {
            return raw instanceof Number && ((Number) raw).intValue() >= 60
                    && ((Number) raw).intValue() <= 100;
        }
        if (key.equals("tune_p0_max") || key.equals("tune_p6_max")) {
            return raw instanceof Number && ((Number) raw).intValue() >= 0
                    && ((Number) raw).intValue() <= 10_000_000;
        }
        if (key.equals("tune_p0_min") || key.equals("tune_p6_min")) {
            return raw instanceof Number && ((Number) raw).intValue() >= 0
                    && ((Number) raw).intValue() <= 10_000_000;
        }
        if (key.equals("tune_gpu_max") || key.equals("tune_gpu_min")) {
            return raw instanceof Number && ((Number) raw).intValue() >= 0
                    && ((Number) raw).intValue() <= 2_000_000_000;
        }
        if (key.equals("tune_p0_gov") || key.equals("tune_p6_gov")) {
            if (!(raw instanceof String)) return false;
            String gov = (String) raw;
            return gov.length() <= 64
                    && (gov.isEmpty() || gov.matches("[A-Za-z0-9_\\-]+"));
        }
        if (key.equals("fan_app_mode")) {
            if (!(raw instanceof Number)) return false;
            int mode = ((Number) raw).intValue();
            return mode == 7 || FanProfile.normalizeMode(mode) == mode
                    && (mode == PerfTuner.FAN_OFF || mode == PerfTuner.FAN_LOW
                    || mode == PerfTuner.FAN_SMART || mode == PerfTuner.FAN_HIGH
                    || mode == PerfTuner.FAN_MANUAL || mode == FanProfile.MODE_SMALL
                    || mode == FanProfile.MODE_MEDIUM || mode == FanProfile.MODE_LARGE
                    || mode == FanProfile.MODE_HOLD || mode == FanProfile.MODE_CUSTOM);
        }
        if (key.equals("fan_manual_percent")) {
            return raw instanceof Number && ((Number) raw).intValue() >= 10
                    && ((Number) raw).intValue() <= 100;
        }
        if (key.equals("fan_hold_target_c")) {
            return raw instanceof Number && ((Number) raw).intValue() >= 30
                    && ((Number) raw).intValue() <= 95;
        }
        if (key.equals("fan_hold_duty")) {
            return raw instanceof Number && ((Number) raw).intValue() >= 0
                    && ((Number) raw).intValue() <= 100;
        }
        if (key.equals("fan_response")) {
            return raw instanceof Number && ((Number) raw).intValue() >= 0
                    && ((Number) raw).intValue() <= 3;
        }
        if (key.equals("fan_temp_source")) {
            return raw instanceof Number && ((Number) raw).intValue() >= 0
                    && ((Number) raw).intValue() <= 2;
        }
        if (key.equals("fan_hwmon_orig_enable")) {
            return raw instanceof Number && ((Number) raw).intValue() >= 0
                    && ((Number) raw).intValue() <= 2;
        }
        if (key.equals("fan_hwmon_orig_pwm")) {
            return raw instanceof Number && ((Number) raw).intValue() >= -1
                    && ((Number) raw).intValue() <= 255;
        }
        if (key.equals("fan_curve") || key.equals("fan_stock_curve")
                || key.equals("fan_hold_curve") || key.equals("fan_preset_small")
                || key.equals("fan_preset_medium") || key.equals("fan_preset_large")) {
            return raw instanceof String && ((String) raw).length() <= 4096
                    && FanCurve.isValidCurve((String) raw);
        }
        return true;
    }

    private static boolean isSecretKey(String key) {
        if (key == null) return false;
        // Per-app fan profile keys embed package names; never filter those by
        // substring even if a package name happens to contain "token" etc.
        if (key.startsWith("app:")) return false;
        return key.contains("password") || key.contains("secret") || key.contains("token");
    }

    private static void putPreference(SharedPreferences.Editor edit, String key,
                                      JSONObject item) {
        if (key == null || key.length() > 256) return;
        String type = item.optString("t");
        if ("s".equals(type) || type.isEmpty()) {
            String value = item.optString("v");
            if (value.length() > 4 * 1024 * 1024) return;
        }
        switch (type) {
            case "b":
                edit.putBoolean(key, item.optBoolean("v"));
                break;
            case "i":
                edit.putInt(key, item.optInt("v"));
                break;
            case "l":
                edit.putLong(key, item.optLong("v"));
                break;
            case "f":
                edit.putFloat(key, (float) item.optDouble("v"));
                break;
            case "ss": {
                JSONArray values = item.optJSONArray("v");
                Set<String> set = new HashSet<>();
                if (values != null) {
                    for (int i = 0; i < values.length(); i++) {
                        set.add(values.optString(i));
                    }
                }
                edit.putStringSet(key, set);
                break;
            }
            case "s":
            default:
                edit.putString(key, item.optString("v"));
                break;
        }
    }

    private static List<String> collectFiles(Context context) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String name : FIXED_FILES) {
            File f = new File(context.getFilesDir(), name);
            if (f.isFile() && seen.add(name)) out.add(name);
        }
        try {
            SharedPreferences sp = context.getSharedPreferences(
                    Prefs.FILE, Context.MODE_PRIVATE);
            String raw = sp.getString("custom", null);
            if (raw != null && !raw.isEmpty()) {
                JSONObject customs = new JSONObject(raw);
                JSONArray keys = customs.names();
                if (keys != null) {
                    for (int i = 0; i < keys.length(); i++) {
                        JSONObject item = customs.optJSONObject(keys.getString(i));
                        if (item == null) continue;
                        String icon = item.optString("i", "");
                        if (!icon.isEmpty() && isSafeFile(icon)
                                && new File(context.getFilesDir(), icon).isFile()
                                && seen.add(icon)) {
                            out.add(icon);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        File[] files = context.getFilesDir().listFiles();
        if (files != null) {
            for (File f : files) {
                String name = f.getName();
                if (f.isFile() && name.startsWith("icon_") && name.endsWith(".png")
                        && isSafeFile(name) && seen.add(name)) {
                    out.add(name);
                }
            }
        }
        File history = new File(context.getFilesDir(), "wallpapers");
        if (history.isDirectory()) {
            File[] saved = history.listFiles();
            if (saved != null) {
                for (File f : saved) {
                    if (f == null || !f.isFile()) continue;
                    String name = f.getName();
                    String lower = name.toLowerCase(Locale.US);
                    if (!isSafeFile(name) || !(lower.endsWith(".jpg")
                            || lower.endsWith(".jpeg") || lower.endsWith(".png")
                            || lower.endsWith(".webp"))) continue;
                    String rel = "wallpapers/" + name;
                    if (seen.add(rel)) out.add(rel);
                }
            }
        }
        return out;
    }

    private static int[] launcherCounts(SharedPreferences sp) {
        int pages = 0;
        int items = 0;
        int widgets = 0;
        try {
            String raw = sp.getString("layout", null);
            if (raw != null && !raw.isEmpty()) {
                JSONObject root = new JSONObject(raw);
                JSONArray ps = root.optJSONArray("pages");
                if (ps != null) {
                    pages = ps.length();
                    for (int i = 0; i < ps.length(); i++) {
                        JSONArray page = ps.optJSONArray(i);
                        if (page == null) continue;
                        for (int j = 0; j < page.length(); j++) {
                            if (!page.isNull(j)) items++;
                        }
                    }
                }
                JSONArray ws = root.optJSONArray("widgets");
                if (ws != null) widgets = ws.length();
            }
        } catch (Throwable ignored) {
        }
        return new int[] {pages, items, widgets};
    }

    private static String versionName(Context context) {
        try {
            PackageManager pm = context.getPackageManager();
            return pm.getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void writeJson(ZipOutputStream zip, String name, JSONObject value)
            throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        byte[] data = value.toString().getBytes(StandardCharsets.UTF_8);
        zip.write(data);
        zip.closeEntry();
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
    }

    private static byte[] readLimited(InputStream in, long limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0L;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > limit) throw new IOException("Backup entry is too large");
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static boolean isAllowedRestoreFile(String name) {
        if (name == null) return false;
        if (name.startsWith("wallpapers/")) {
            String leaf = name.substring("wallpapers/".length());
            if (!isSafeFile(leaf)) return false;
            String lower = leaf.toLowerCase(Locale.US);
            return lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                    || lower.endsWith(".png") || lower.endsWith(".webp");
        }
        if (!isSafeFile(name)) return false;
        if (name.equals("wallpaper.png")
                || name.equals("dock_icon.png")
                || name.equals("controller_map.conf")) {
            return true;
        }
        return name.startsWith("icon_") && name.endsWith(".png");
    }

    private static boolean isSafeFile(String name) {
        return name != null && SAFE_FILE.matcher(name).matches()
                && !name.equals(".") && !name.equals("..");
    }
}
