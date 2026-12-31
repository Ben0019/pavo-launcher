package com.ben.pavo;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.LinkedHashMap;
import java.util.Map;

/** Persists fan-only overrides for individual applications. */
final class FanProfileStore {
    private static final String FILE = "aurora_fan_profiles";
    private static final String APP_PREFIX = "app:";

    private final SharedPreferences sp;
    private final Context app;

    FanProfileStore(Context c) {
        app = c.getApplicationContext();
        sp = app.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    FanProfile app(String pkg) {
        if (pkg == null || pkg.isEmpty()) return null;
        try {
            return FanProfile.decode(sp.getString(APP_PREFIX + pkg, null));
        } catch (Throwable ignored) {
            return null;
        }
    }

    void setApp(String pkg, FanProfile profile) {
        if (pkg == null || pkg.isEmpty() || profile == null) return;
        sp.edit().putString(APP_PREFIX + pkg, profile.encode()).apply();
    }

    void removeApp(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        sp.edit().remove(APP_PREFIX + pkg).apply();
    }

    /** Valid decodable overrides; corrupt/unsupported entries are ignored and pruned. */
    Map<String, FanProfile> validOverrides() {
        Map<String, FanProfile> out = new LinkedHashMap<>();
        SharedPreferences.Editor prune = null;
        for (Map.Entry<String, ?> e : sp.getAll().entrySet()) {
            String key = e.getKey();
            if (key == null || !key.startsWith(APP_PREFIX)) continue;
            FanProfile profile = null;
            if (e.getValue() instanceof String) {
                profile = FanProfile.decode((String) e.getValue());
            }
            if (profile != null) {
                out.put(key.substring(APP_PREFIX.length()), profile);
            } else {
                if (prune == null) prune = sp.edit();
                prune.remove(key);
            }
        }
        if (prune != null) prune.apply();
        return out;
    }

    boolean hasOverrides() {
        return !validOverrides().isEmpty();
    }

    int overrideCount() {
        return validOverrides().size();
    }

    void clearOverrides() {
        SharedPreferences.Editor edit = sp.edit();
        for (String key : sp.getAll().keySet()) {
            if (key != null && key.startsWith(APP_PREFIX)) edit.remove(key);
        }
        edit.apply();
    }
}
