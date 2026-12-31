package com.ben.pavo;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Persists the global tuner configuration and full per-app overrides. */
final class TuneStore {

    private static final String FILE = "aurora_tune";
    private static final String GLOBAL = "global";
    private static final String CUSTOM = "custom";
    private static final String APP_PREFIX = "app:";
    private static final String PRESET_PREFIX = "preset:";

    private final Context app;
    private final SharedPreferences sp;

    TuneStore(Context c) {
        app = c.getApplicationContext();
        sp = app.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    private TuneConfig read(String key) {
        if (key == null) return null;
        try {
            return TuneConfig.decode(sp.getString(key, null));
        } catch (Throwable ignored) {
            // Wrong type or corrupt value: quarantine it instead of crashing
            // every caller that opens the tuner/overlay/service.
            sp.edit().remove(key).apply();
            return null;
        }
    }

    TuneConfig global() {
        return read(GLOBAL);
    }

    /**
     * Returns the global config, creating it from the live hardware on first
     * use. Never snapshots Auto's transient caps and refuses incomplete state.
     * Existing HOLD targets win over a vendor-restored hardware snapshot.
     */
    TuneConfig globalOrInit(PerfTuner.State state, Prefs prefs) {
        TuneConfig existing = global();
        if (existing != null) return existing;
        if (prefs != null && prefs.autoPerfEnabled()) return null;
        if (state == null) return null;
        TuneConfig c = TuneConfig.fromState(state);
        if (!c.isUsable() && !c.normalizeForState(state)) return null;
        if (prefs != null && prefs.perfHoldEnabled()
                && prefs.tuneP0Max() > 0 && prefs.tuneP6Max() > 0
                && prefs.tuneGpuMax() > 0) {
            c.p0Max = prefs.tuneP0Max();
            c.p0Min = prefs.tuneP0Min();
            c.p0Gov = prefs.tuneP0Gov();
            c.p6Max = prefs.tuneP6Max();
            c.p6Min = prefs.tuneP6Min();
            c.p6Gov = prefs.tuneP6Gov();
            c.gpuMax = prefs.tuneGpuMax();
            c.gpuMin = prefs.tuneGpuMin();
            if (!c.normalizeForState(state)) {
                c = TuneConfig.fromState(state);
                if (!c.normalizeForState(state)) return null;
            }
        }
        setGlobal(c);
        return c;
    }

    boolean setGlobal(TuneConfig config) {
        if (config == null || !config.isUsable()) return false;
        SharedPreferences.Editor e = sp.edit().putString(GLOBAL, config.encode());
        // Keep the last hand-tuned setup so the overlay can cycle back to it.
        if (PerfProfiles.CUSTOM.equals(config.profile)) {
            e.putString(CUSTOM, config.encode());
        }
        return e.commit();
    }

    TuneConfig custom() {
        return read(CUSTOM);
    }

    boolean setCustom(TuneConfig config) {
        if (config == null || !config.isUsable()) return false;
        return sp.edit().putString(CUSTOM, config.encode()).commit();
    }

    TuneConfig app(String pkg) {
        if (pkg == null || pkg.isEmpty()) return null;
        return read(APP_PREFIX + pkg);
    }

    TuneConfig preset(String name) {
        if (name == null || name.isEmpty()) return null;
        return read(PRESET_PREFIX + name);
    }

    boolean setPreset(String name, TuneConfig config) {
        if (name == null || name.isEmpty() || config == null || !config.isUsable()) {
            return false;
        }
        return sp.edit().putString(PRESET_PREFIX + name, config.encode()).commit();
    }

    void removePreset(String name) {
        if (name == null || name.isEmpty()) return;
        sp.edit().remove(PRESET_PREFIX + name).apply();
    }

    boolean hasPreset(String name) {
        return name != null && !name.isEmpty() && sp.contains(PRESET_PREFIX + name)
                && preset(name) != null;
    }

    boolean setApp(String pkg, TuneConfig config) {
        if (pkg == null || pkg.isEmpty() || config == null || !config.isUsable()) {
            return false;
        }
        return sp.edit().putString(APP_PREFIX + pkg, config.encode()).commit();
    }

    /**
     * Saves a context's config and its associated preset/custom copy in one
     * atomic preference transaction.
     */
    boolean saveContextConfig(String pkg, String profileName, TuneConfig config) {
        if (config == null || !config.isUsable()) return false;
        SharedPreferences.Editor e = sp.edit();
        if (pkg == null || pkg.isEmpty()) {
            e.putString(GLOBAL, config.encode());
        } else {
            e.putString(APP_PREFIX + pkg, config.encode());
        }
        if (profileName != null) {
            if (PerfProfiles.CUSTOM.equals(profileName)) {
                e.putString(CUSTOM, config.encode());
            } else if (PerfProfiles.isProfile(profileName)
                    && !PerfProfiles.STOCK.equals(profileName)) {
                e.putString(PRESET_PREFIX + profileName, config.encode());
            }
        }
        return e.commit();
    }

    void removeApp(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        sp.edit().remove(APP_PREFIX + pkg).apply();
    }

    /** Only valid decodable overrides count; corrupt entries are pruned. */
    boolean hasOverrides() {
        return !validOverrideKeys().isEmpty();
    }

    int overrideCount() {
        return validOverrideKeys().size();
    }

    private List<String> validOverrideKeys() {
        List<String> valid = new ArrayList<>();
        List<String> invalid = new ArrayList<>();
        for (Map.Entry<String, ?> e : sp.getAll().entrySet()) {
            String key = e.getKey();
            if (key == null || !key.startsWith(APP_PREFIX)) continue;
            TuneConfig cfg = null;
            if (e.getValue() instanceof String) {
                cfg = TuneConfig.decode((String) e.getValue());
            }
            if (cfg != null && cfg.isUsable()) valid.add(key);
            else invalid.add(key);
        }
        if (!invalid.isEmpty()) {
            SharedPreferences.Editor edit = sp.edit();
            for (String key : invalid) edit.remove(key);
            edit.apply();
        }
        return valid;
    }

    void clearOverrides() {
        SharedPreferences.Editor edit = sp.edit();
        for (String key : sp.getAll().keySet()) {
            if (key != null && key.startsWith(APP_PREFIX)) edit.remove(key);
        }
        edit.apply();
    }
}
