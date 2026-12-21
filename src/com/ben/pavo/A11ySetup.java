package com.ben.pavo;

import android.content.Context;
import android.provider.Settings;
import android.text.TextUtils;

/**
 * Accessibility opt-in helpers. Android intentionally blocks apps from
 * enabling an accessibility service themselves; on this rooted device the
 * vendor PServer can write the secure setting directly, which also sidesteps
 * the "restricted settings" gate for sideloaded builds.
 */
final class A11ySetup {
    private A11ySetup() {}

    static boolean isEnabled(Context context) {
        if (context == null) return false;
        try {
            String enabled = Settings.Secure.getString(
                    context.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(enabled)) return false;
            String full = context.getPackageName() + "/"
                    + PavoA11yService.class.getName();
            return enabled.contains(full) || enabled.contains(
                    context.getPackageName() + "/.PavoA11yService");
        } catch (Throwable ignored) {
            return false;
        }
    }

}
