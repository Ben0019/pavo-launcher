package com.ben.pavo;

import android.content.Context;
import android.os.PowerManager;

/** One partial wake lock per active fan loop so curves keep running during suspend. */
final class FanWakeLock {
    private PowerManager.WakeLock lock;

    synchronized void acquire(Context context, String tag) {
        if (context == null) return;
        if (lock == null) {
            PowerManager pm = (PowerManager) context.getApplicationContext()
                    .getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pavo:fan-" + tag);
            lock.setReferenceCounted(false);
        }
        if (!lock.isHeld()) lock.acquire();
    }

    synchronized void release() {
        if (lock != null && lock.isHeld()) {
            try {
                lock.release();
            } catch (Throwable ignored) {
            }
        }
    }
}
