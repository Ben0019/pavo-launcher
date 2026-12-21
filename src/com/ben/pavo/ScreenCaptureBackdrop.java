package com.ben.pavo;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.display.DisplayManager;
import android.os.SystemClock;
import android.view.Display;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

/**
 * Captures the current display for a floating card without asking the compositor to
 * blur the whole overlay window. The raw screencap format is used because it is much
 * faster than PNG (about 120 ms instead of 500 ms on the Odin), and the captured frame
 * is downsampled and blurred in-process. Only the card samples it, so the rest of the
 * screen stays sharp.
 */
final class ScreenCaptureBackdrop {

    private ScreenCaptureBackdrop() {}

    static Backdrop capture(Context c) {
        return capture(c, true);
    }

    /** Sharp screen sample for the liquid-glass shader. */
    static Backdrop captureSharp(Context c) {
        return capture(c, false);
    }

    private static Backdrop capture(Context c, boolean blur) {
        if (c == null || c.getCacheDir() == null) return null;
        File file;
        try {
            file = File.createTempFile("bd-", ".raw", c.getCacheDir());
        } catch (Throwable t) {
            return null;
        }
        String command = "screencap " + file.getAbsolutePath()
                + "; chown " + android.os.Process.myUid() + " " + file.getAbsolutePath()
                + "; chmod 600 " + file.getAbsolutePath();
        PServer.run(command);

        long deadline = SystemClock.uptimeMillis() + 1200L;
        long last = -1L;
        long stableAt = 0L;
        while (SystemClock.uptimeMillis() < deadline) {
            long size = file.length();
            if (size > 16L && size == last) {
                if (SystemClock.uptimeMillis() - stableAt >= 25L) break;
            } else {
                last = size;
                stableAt = SystemClock.uptimeMillis();
            }
            SystemClock.sleep(10L);
        }
        if (file.length() <= 16L) {
            file.delete();
            return null;
        }

        try (FileInputStream in = new FileInputStream(file)) {
            byte[] header = new byte[16];
            if (!readFully(in, header, 16)) return null;
            int w = littleInt(header, 0);
            int h = littleInt(header, 4);
            int format = littleInt(header, 8);
            if (w <= 0 || h <= 0 || format != 1) return null;

            int sw = (w + 3) / 4;
            int sh = (h + 3) / 4;
            int[] pixels = new int[sw * sh];
            byte[] row = new byte[w * 4];
            int out = 0;
            for (int y = 0; y < h; y++) {
                if (!readFully(in, row, row.length)) return null;
                if ((y & 3) != 0) continue;
                int sy = y / 4;
                out = sy * sw;
                for (int x = 0; x < w; x += 4) {
                    int o = x * 4;
                    int r = row[o] & 0xFF;
                    int g = row[o + 1] & 0xFF;
                    int b = row[o + 2] & 0xFF;
                    int a = row[o + 3] & 0xFF;
                    pixels[out++] = (a << 24) | (r << 16) | (g << 8) | b;
                }
            }

            Bitmap small = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888);
            small.setPixels(pixels, 0, sw, 0, 0, sw, sh);
            if (blur) {
                float density = c.getResources().getDisplayMetrics().density;
                int radius = Math.max(8, Math.round(28f * density / 4f));
                Bitmap blurred = Blur.blur(small, radius);
                small.recycle();
                return new Backdrop(blurred, w, h);
            }
            return new Backdrop(small, w, h);
        } catch (Throwable ignored) {
            return null;
        } finally {
            file.delete();
        }
    }

    /**
     * Full-resolution frame for the region selector. Unlike the backdrop path
     * this keeps every pixel, because the user crops an exact rectangle.
     */
    static Bitmap captureFull(Context c) {
        if (c == null || c.getCacheDir() == null) return null;
        File file;
        try {
            file = File.createTempFile("cap-", ".raw", c.getCacheDir());
        } catch (Throwable t) {
            return null;
        }
        PServer.run("screencap " + file.getAbsolutePath()
                + "; chown " + android.os.Process.myUid() + " " + file.getAbsolutePath()
                + "; chmod 600 " + file.getAbsolutePath());

        long deadline = SystemClock.uptimeMillis() + 1500L;
        long last = -1L;
        long stableAt = 0L;
        while (SystemClock.uptimeMillis() < deadline) {
            long size = file.length();
            if (size > 16L && size == last) {
                if (SystemClock.uptimeMillis() - stableAt >= 25L) break;
            } else {
                last = size;
                stableAt = SystemClock.uptimeMillis();
            }
            SystemClock.sleep(10L);
        }
        if (file.length() <= 16L) {
            file.delete();
            return null;
        }

        Bitmap bitmap = null;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] header = new byte[16];
            if (!readFully(in, header, 16)) return null;
            int w = littleInt(header, 0);
            int h = littleInt(header, 4);
            int format = littleInt(header, 8);
            if (w <= 0 || h <= 0 || format != 1) return null;

            bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            byte[] row = new byte[w * 4];
            int[] pixels = new int[w];
            for (int y = 0; y < h; y++) {
                if (!readFully(in, row, row.length)) {
                    bitmap.recycle();
                    return null;
                }
                for (int x = 0; x < w; x++) {
                    int o = x * 4;
                    int r = row[o] & 0xFF;
                    int g = row[o + 1] & 0xFF;
                    int b = row[o + 2] & 0xFF;
                    int a = row[o + 3] & 0xFF;
                    pixels[x] = (a << 24) | (r << 16) | (g << 8) | b;
                }
                bitmap.setPixels(pixels, 0, w, 0, y, w, 1);
            }
            return bitmap;
        } catch (Throwable ignored) {
            if (bitmap != null) {
                try { bitmap.recycle(); } catch (Throwable ignored2) {}
            }
            return null;
        } finally {
            file.delete();
        }
    }

    /** Build a screen-anchored backdrop from one app-window screenshot. */
    static Backdrop fromWindow(Context c, Bitmap window, Rect bounds) {
        if (c == null || window == null || bounds == null) return null;
        try {
            DisplayManager dm = (DisplayManager) c.getSystemService(Context.DISPLAY_SERVICE);
            Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            Point size = new Point();
            if (display != null) display.getRealSize(size);
            int w = Math.max(1, size.x);
            int h = Math.max(1, size.y);
            if (w <= 1 || h <= 1) {
                w = Math.max(1, c.getResources().getDisplayMetrics().widthPixels);
                h = Math.max(1, c.getResources().getDisplayMetrics().heightPixels);
            }
            // Full resolution: the tall overlay menu card samples this in screen
            // space, and a quarter-res capture ran out of rows at the card's
            // height (smearing it into a flat gradient).
            int sw = Math.max(1, w);
            int sh = Math.max(1, h);
            Bitmap full = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(full);
            canvas.drawColor(Color.BLACK);
            float left = Math.max(0, bounds.left);
            float top = Math.max(0, bounds.top);
            float right = Math.min(w, bounds.right);
            float bottom = Math.min(h, bounds.bottom);
            if (right > left && bottom > top) {
                canvas.drawBitmap(window, null, new RectF(left, top, right, bottom),
                        new Paint(Paint.FILTER_BITMAP_FLAG));
            }
            window.recycle();
            return new Backdrop(full, w, h);
        } catch (Throwable ignored) {
            window.recycle();
            return null;
        }
    }

    private static boolean readFully(FileInputStream in, byte[] buffer, int length)
            throws IOException {
        int read = 0;
        while (read < length) {
            int n = in.read(buffer, read, length - read);
            if (n <= 0) return false;
            read += n;
        }
        return true;
    }

    private static int littleInt(byte[] b, int offset) {
        return (b[offset] & 0xFF)
                | ((b[offset + 1] & 0xFF) << 8)
                | ((b[offset + 2] & 0xFF) << 16)
                | ((b[offset + 3] & 0xFF) << 24);
    }
}
