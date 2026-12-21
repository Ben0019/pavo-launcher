package com.ben.pavo;

import android.app.Application;

/** Holds the application context so typography can load bundled fonts anywhere. */
public final class PavoApplication extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        Fonts.attach(this);
    }
}
