package com.ben.pavo;

import android.content.Context;
import android.graphics.Typeface;

import java.util.HashMap;

/**
 * Typography for the launcher. Two independent families are bundled: a display
 * face for the clock, dates and screen titles, and a text face for labels,
 * buttons and body copy. Both default to system fonts so a missing asset never
 * breaks a screen.
 */
final class Fonts {
    static final int DISPLAY_SYSTEM = 0;
    static final int DISPLAY_POPPINS = 1;
    static final int DISPLAY_SERIF = 2;
    static final int DISPLAY_BEBAS = 3;
    static final int DISPLAY_CHAKRA = 4;
    static final int DISPLAY_SILKSCREEN = 5;
    static final int DISPLAY_VT323 = 6;
    static final int DISPLAY_COUNT = 7;
    static final String[] DISPLAY_NAMES = {
            "System", "Poppins", "Instrument Serif", "Bebas Neue",
            "Chakra Petch", "Silkscreen", "VT323"
    };

    static final int TEXT_SYSTEM = 0;
    static final int TEXT_BARLOW = 1;
    static final int TEXT_POPPINS = 2;
    static final int TEXT_KANIT = 3;
    static final int TEXT_CHAKRA = 4;
    static final int TEXT_BARLOW_CONDENSED = 5;
    static final int TEXT_DM_MONO = 6;
    static final int TEXT_COUNT = 7;
    static final String[] TEXT_NAMES = {
            "System", "Barlow", "Poppins", "Kanit",
            "Chakra Petch", "Barlow Condensed", "DM Mono"
    };

    /** A paired non-generic default: geometric Poppins display with Barlow text. */
    static final int DEFAULT_DISPLAY = DISPLAY_POPPINS;
    static final int DEFAULT_TEXT = TEXT_BARLOW;

    private static Context app;
    private static int displayId = -1;
    private static int textId = -1;
    private static final HashMap<String, Typeface> CACHE = new HashMap<>();

    private Fonts() {
    }

    static void attach(Context context) {
        if (context == null) return;
        app = context.getApplicationContext();
        invalidate();
    }

    /** Called after either font preference changes so the next lookup reloads. */
    static void invalidate() {
        displayId = -1;
        textId = -1;
    }

    private static void ensure() {
        if (displayId >= 0 && textId >= 0) return;
        Context c = app;
        if (c == null) {
            displayId = 0;
            textId = 0;
            return;
        }
        try {
            Prefs prefs = new Prefs(c);
            displayId = Math.max(0, Math.min(DISPLAY_COUNT - 1, prefs.displayFont()));
            textId = Math.max(0, Math.min(TEXT_COUNT - 1, prefs.textFont()));
        } catch (Throwable ignored) {
            displayId = DEFAULT_DISPLAY;
            textId = DEFAULT_TEXT;
        }
    }

    static String displayName(int id) {
        return DISPLAY_NAMES[Math.max(0, Math.min(DISPLAY_COUNT - 1, id))];
    }

    static String textName(int id) {
        return TEXT_NAMES[Math.max(0, Math.min(TEXT_COUNT - 1, id))];
    }

    // ---------------------------------------------------------------- current

    static Typeface display() {
        ensure();
        return display(displayId);
    }

    static Typeface displayMedium() {
        ensure();
        return displayMedium(displayId);
    }

    static Typeface ui() {
        ensure();
        return ui(textId);
    }

    static Typeface uiMedium() {
        ensure();
        return uiMedium(textId);
    }

    static Typeface uiBold() {
        ensure();
        return uiBold(textId);
    }

    /** Picks the medium cut for selected controls and the regular cut otherwise. */
    static Typeface ui(boolean medium) {
        return medium ? uiMedium() : ui();
    }

    // ------------------------------------------------------------- by id (previews)

    static Typeface display(int id) {
        switch (id) {
            case DISPLAY_POPPINS:
                return load("fonts/Poppins-Light.ttf", "sans-serif-light", Typeface.NORMAL);
            case DISPLAY_SERIF:
                return load("fonts/InstrumentSerif-Regular.ttf", "serif", Typeface.NORMAL);
            case DISPLAY_BEBAS:
                return load("fonts/BebasNeue-Regular.ttf", "sans-serif-condensed", Typeface.NORMAL);
            case DISPLAY_CHAKRA:
                return load("fonts/ChakraPetch-Light.ttf", "sans-serif-light", Typeface.NORMAL);
            case DISPLAY_SILKSCREEN:
                return load("fonts/Silkscreen-Regular.ttf", "monospace", Typeface.NORMAL);
            case DISPLAY_VT323:
                return load("fonts/VT323-Regular.ttf", "monospace", Typeface.NORMAL);
            default:
                return Typeface.create("sans-serif-light", Typeface.NORMAL);
        }
    }

    static Typeface displayMedium(int id) {
        switch (id) {
            case DISPLAY_POPPINS:
                return load("fonts/Poppins-Medium.ttf", "sans-serif-medium", Typeface.NORMAL);
            case DISPLAY_SERIF:
                return load("fonts/InstrumentSerif-Regular.ttf", "serif", Typeface.NORMAL);
            case DISPLAY_BEBAS:
                return load("fonts/BebasNeue-Regular.ttf", "sans-serif-condensed", Typeface.NORMAL);
            case DISPLAY_CHAKRA:
                return load("fonts/ChakraPetch-Medium.ttf", "sans-serif-medium", Typeface.NORMAL);
            case DISPLAY_SILKSCREEN:
                return load("fonts/Silkscreen-Bold.ttf", "monospace", Typeface.BOLD);
            case DISPLAY_VT323:
                return load("fonts/VT323-Regular.ttf", "monospace", Typeface.NORMAL);
            default:
                return Typeface.create("sans-serif-medium", Typeface.NORMAL);
        }
    }

    static Typeface ui(int id) {
        switch (id) {
            case TEXT_BARLOW:
                return load("fonts/Barlow-Regular.ttf", "sans-serif", Typeface.NORMAL);
            case TEXT_POPPINS:
                return load("fonts/Poppins-Regular.ttf", "sans-serif", Typeface.NORMAL);
            case TEXT_KANIT:
                return load("fonts/Kanit-Regular.ttf", "sans-serif", Typeface.NORMAL);
            case TEXT_CHAKRA:
                return load("fonts/ChakraPetch-Regular.ttf", "sans-serif", Typeface.NORMAL);
            case TEXT_BARLOW_CONDENSED:
                return load("fonts/BarlowCondensed-Regular.ttf", "sans-serif-condensed", Typeface.NORMAL);
            case TEXT_DM_MONO:
                return load("fonts/DMMono-Regular.ttf", "monospace", Typeface.NORMAL);
            default:
                return Typeface.create("sans-serif", Typeface.NORMAL);
        }
    }

    static Typeface uiMedium(int id) {
        switch (id) {
            case TEXT_BARLOW:
                return load("fonts/Barlow-Medium.ttf", "sans-serif-medium", Typeface.NORMAL);
            case TEXT_POPPINS:
                return load("fonts/Poppins-Medium.ttf", "sans-serif-medium", Typeface.NORMAL);
            case TEXT_KANIT:
                return load("fonts/Kanit-Medium.ttf", "sans-serif-medium", Typeface.NORMAL);
            case TEXT_CHAKRA:
                return load("fonts/ChakraPetch-Medium.ttf", "sans-serif-medium", Typeface.NORMAL);
            case TEXT_BARLOW_CONDENSED:
                return load("fonts/BarlowCondensed-Medium.ttf", "sans-serif-condensed", Typeface.NORMAL);
            case TEXT_DM_MONO:
                return load("fonts/DMMono-Medium.ttf", "monospace", Typeface.NORMAL);
            default:
                return Typeface.create("sans-serif-medium", Typeface.NORMAL);
        }
    }

    static Typeface uiBold(int id) {
        switch (id) {
            case TEXT_BARLOW:
                return load("fonts/Barlow-SemiBold.ttf", "sans-serif", Typeface.BOLD);
            case TEXT_POPPINS:
                return load("fonts/Poppins-SemiBold.ttf", "sans-serif", Typeface.BOLD);
            case TEXT_KANIT:
                return load("fonts/Kanit-SemiBold.ttf", "sans-serif", Typeface.BOLD);
            case TEXT_CHAKRA:
                return load("fonts/ChakraPetch-SemiBold.ttf", "sans-serif", Typeface.BOLD);
            case TEXT_BARLOW_CONDENSED:
                return load("fonts/BarlowCondensed-SemiBold.ttf", "sans-serif-condensed", Typeface.BOLD);
            case TEXT_DM_MONO:
                return load("fonts/DMMono-Medium.ttf", "monospace", Typeface.BOLD);
            default:
                return Typeface.create("sans-serif", Typeface.BOLD);
        }
    }

    private static Typeface load(String path, String fallbackFamily, int fallbackStyle) {
        synchronized (CACHE) {
            Typeface cached = CACHE.get(path);
            if (cached != null) return cached;
        }
        Typeface typeface = null;
        Context c = app;
        if (c != null) {
            try {
                typeface = new Typeface.Builder(c.getAssets(), path).build();
            } catch (Throwable ignored) {
            }
        }
        if (typeface == null) typeface = Typeface.create(fallbackFamily, fallbackStyle);
        synchronized (CACHE) {
            CACHE.put(path, typeface);
        }
        return typeface;
    }
}
