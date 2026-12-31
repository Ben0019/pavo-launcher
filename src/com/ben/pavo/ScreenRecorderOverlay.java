package com.ben.pavo;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceControl;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.view.WindowMetrics;

import java.util.Locale;

/** Floating recording controls shown above every app while a capture is active. */
final class ScreenRecorderOverlay {
    interface Listener {
        void onPauseResume();
        void onStop();
        void onToggleDevice();
        void onToggleMic();
        void onScreenshot();
        void onControlsVisibilityUnsupported();
    }

    private static final String TAG = "PavoRecorderOverlay";
    private static final int COL_GRIP = 0;
    private static final int COL_TIMER = 1;
    private static final int COL_PAUSE = 2;
    private static final int COL_SHOT = 3;
    private static final int COL_SYS = 4;
    private static final int COL_MIC = 5;
    private static final int COL_STOP = 6;
    private static final int COLUMN_COUNT = 7;

    private static final float PADDING_DP = 7f;
    private static final float[] COLUMN_WIDTH_DP = {28f, 62f, 46f, 42f, 40f, 40f, 50f};
    private static final float[] COLUMN_GAP_DP = {0f, 2f, 4f, 4f, 4f, 4f, 5f};
    private static final float TOTAL_WIDTH_DP = 345f;
    private static final int OVERLAY_HEIGHT_DP = 48;

    private final Context context;
    private WindowManager windowManager;
    private BarSurface root;
    private WindowManager.LayoutParams params;
    private Listener listener;
    private boolean paused;
    private boolean deviceOn;
    private boolean micOn;
    private boolean hideFromCapture;
    private int seconds;
    private boolean surfaceReady;
    private boolean drawing;
    private boolean pendingRedraw;
    private boolean skipUnavailable;
    private boolean skipUnavailableReported;

    private final Paint shapePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float[] columnLeft = new float[COLUMN_COUNT];
    private final float[] columnRight = new float[COLUMN_COUNT];
    private float layoutTop;
    private float layoutBottom;
    private int activeButton = -1;

    ScreenRecorderOverlay(Context context) {
        this.context = context.getApplicationContext();
    }

    boolean show(Listener listener, boolean deviceOn, boolean micOn,
            boolean hideFromCapture) {
        if (!Settings.canDrawOverlays(context)) return false;
        windowManager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        if (windowManager == null) return false;
        if (root != null) hide();
        // Assign the new listener after hiding any previous bar: hide() clears
        // the old listener, so assigning first would lose this session's one.
        this.listener = listener;
        this.deviceOn = deviceOn;
        this.micOn = micOn;
        this.hideFromCapture = hideFromCapture;
        this.skipUnavailable = false;
        this.skipUnavailableReported = false;
        this.paused = false;
        this.seconds = 0;

        root = new BarSurface(context);
        root.getHolder().setFormat(PixelFormat.TRANSLUCENT);
        root.setZOrderOnTop(true);
        root.getHolder().addCallback(root);
        root.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent event) {
                return handleTouch(event);
            }
        });
        updateAccessibility();

        Rect bounds = displayBounds();
        int overlayWidth = Math.min(dp(356),
                Math.max(1, bounds.width() - dp(24)));
        params = new WindowManager.LayoutParams(
                overlayWidth,
                dp(OVERLAY_HEIGHT_DP),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.y = clampY(dp(56), bounds);
        params.x = clampX(0, overlayWidth, bounds);
        params.setTitle("Pavo recorder controls");
        try {
            windowManager.addView(root, params);
        } catch (Throwable t) {
            Log.w(TAG, "Could not add recording overlay", t);
            root = null;
            params = null;
            listener = null;
            return false;
        }
        update(paused, deviceOn, micOn, seconds);
        root.post(new Runnable() {
            @Override public void run() {
                updateDisplayBounds();
                redraw();
            }
        });
        return true;
    }

    void update(boolean paused, boolean deviceOn, boolean micOn, long elapsedSeconds) {
        this.paused = paused;
        this.deviceOn = deviceOn;
        this.micOn = micOn;
        this.seconds = (int) Math.max(0L, elapsedSeconds);
        updateAccessibility();
        redraw();
    }

    private void updateAccessibility() {
        if (root == null) return;
        String state = paused ? "paused" : "recording";
        String desc = "Recording controls, " + state
                + ", system audio " + (deviceOn ? "on" : "off")
                + ", microphone " + (micOn ? "on" : "off");
        if (hideFromCapture && skipUnavailable) {
            desc += ", controls may appear in the recording";
        }
        root.setContentDescription(desc);
    }

    void setVisible(boolean visible) {
        if (root != null) root.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    void hide() {
        if (root == null) return;
        try {
            root.getHolder().removeCallback(root);
            if (windowManager != null) windowManager.removeView(root);
        } catch (Throwable ignored) {}
        root = null;
        params = null;
        listener = null;
        surfaceReady = false;
        activeButton = -1;
        pendingRedraw = false;
    }

    private final class BarSurface extends SurfaceView implements SurfaceHolder.Callback {
        BarSurface(Context context) {
            super(context);
        }

        @Override public void surfaceCreated(SurfaceHolder holder) {
            surfaceReady = true;
            if (hideFromCapture) applySkipScreenshot();
            redraw();
        }

        @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            updateDisplayBounds();
            redraw();
        }

        @Override public void surfaceDestroyed(SurfaceHolder holder) {
            surfaceReady = false;
        }

        @Override public void onConfigurationChanged(Configuration newConfig) {
            super.onConfigurationChanged(newConfig);
            updateDisplayBounds();
            redraw();
        }
    }

    private Rect displayBounds() {
        try {
            if (windowManager != null) {
                WindowMetrics metrics = windowManager.getCurrentWindowMetrics();
                Rect bounds = metrics.getBounds();
                if (bounds.width() > 0 && bounds.height() > 0) return bounds;
            }
        } catch (Throwable ignored) {}
        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        return new Rect(0, 0, Math.max(1, metrics.widthPixels),
                Math.max(1, metrics.heightPixels));
    }

    private int maxOffsetX(int width, Rect bounds) {
        return Math.max(0, (bounds.width() - width) / 2 - dp(4));
    }

    private int clampX(int value, int width, Rect bounds) {
        int max = maxOffsetX(width, bounds);
        return Math.max(-max, Math.min(max, value));
    }

    private int clampY(int value, Rect bounds) {
        int height = params == null ? dp(OVERLAY_HEIGHT_DP) : params.height;
        int max = Math.max(0, bounds.height() - Math.max(1, height));
        return Math.max(0, Math.min(max, value));
    }

    private void updateDisplayBounds() {
        if (root == null || params == null || windowManager == null) return;
        Rect bounds = displayBounds();
        int desiredWidth = Math.min(dp(356),
                Math.max(1, bounds.width() - dp(24)));
        int desiredHeight = dp(OVERLAY_HEIGHT_DP);
        int newX = clampX(params.x, desiredWidth, bounds);
        int newY = clampY(params.y, bounds);
        boolean changed = params.width != desiredWidth
                || params.height != desiredHeight
                || params.x != newX || params.y != newY;
        if (!changed) return;
        params.width = desiredWidth;
        params.height = desiredHeight;
        params.x = newX;
        params.y = newY;
        try {
            windowManager.updateViewLayout(root, params);
        } catch (Throwable ignored) {}
    }

    private void applySkipScreenshot() {
        if (root == null || !hideFromCapture) return;
        try {
            SurfaceControl sc = root.getSurfaceControl();
            if (sc == null || !sc.isValid()) {
                throw new IllegalStateException("Surface is not ready");
            }
            SurfaceControl.Transaction transaction = new SurfaceControl.Transaction();
            try {
                HiddenApi.invoke(SurfaceControl.Transaction.class, transaction,
                        "setSkipScreenshot", sc, true);
                transaction.apply();
            } finally {
                transaction.close();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not exclude recording controls from capture", t);
            skipUnavailable = true;
            updateAccessibility();
            if (!skipUnavailableReported) {
                skipUnavailableReported = true;
                if (listener != null) listener.onControlsVisibilityUnsupported();
            }
        }
    }

    private void redraw() {
        if (root == null || !surfaceReady) return;
        if (drawing) {
            pendingRedraw = true;
            return;
        }
        drawing = true;
        SurfaceHolder holder = root.getHolder();
        Canvas canvas = null;
        try {
            canvas = holder.lockCanvas();
            if (canvas != null) {
                canvas.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
                drawBar(canvas);
            }
        } catch (Throwable ignored) {
        } finally {
            if (canvas != null) {
                try { holder.unlockCanvasAndPost(canvas); } catch (Throwable ignored) {}
            }
            drawing = false;
            if (pendingRedraw && root != null) {
                pendingRedraw = false;
                redraw();
            }
        }
    }

    private void drawBar(Canvas canvas) {
        float density = context.getResources().getDisplayMetrics().density;
        int width = canvas.getWidth();
        int height = canvas.getHeight();
        if (width <= 0 || height <= 0) return;
        float widthDp = width / density;
        float scale = widthDp < TOTAL_WIDTH_DP
                ? Math.max(0.4f, widthDp / TOTAL_WIDTH_DP) : 1f;
        float columnDp = density * scale;
        float x = PADDING_DP * columnDp;
        float rowHeight = Math.min(40f * density, Math.max(8f * density, height - 8f * density));
        layoutTop = (height - rowHeight) / 2f;
        layoutBottom = layoutTop + rowHeight;
        for (int i = 0; i < COLUMN_COUNT; i++) {
            x += COLUMN_GAP_DP[i] * columnDp;
            columnLeft[i] = x;
            x += COLUMN_WIDTH_DP[i] * columnDp;
            columnRight[i] = x;
        }

        float radius = 18f * density;
        float edge = Math.max(1f, density * 0.5f);
        drawRounded(canvas, edge, edge, width - edge, height - edge, radius,
                0xE61A171B, 0xCCFF5F68, Math.max(1f, density));
        if (skipUnavailable && hideFromCapture) {
            // Small amber marker: the floating bar could not be excluded from
            // capture on this build, so it will be visible in the video.
            shapePaint.setStyle(Paint.Style.FILL);
            shapePaint.setColor(0xFFFFC857);
            canvas.drawCircle(width - edge - 5f * density, edge + 5f * density,
                    2.5f * density, shapePaint);
        }

        drawCenteredText(canvas, "\u283f",
                (columnLeft[COL_GRIP] + columnRight[COL_GRIP]) / 2f,
                (layoutTop + layoutBottom) / 2f, 14f, 0xCCFFFFFF, null,
                columnRight[COL_GRIP] - columnLeft[COL_GRIP]);

        String clock = String.format(Locale.US, "%02d:%02d",
                seconds / 60, seconds % 60);
        String timerText = String.format(Locale.US,
                Loc.s(context, paused ? "PAUSED %1$s" : "REC %1$s"), clock);
        drawCenteredText(canvas, timerText,
                (columnLeft[COL_TIMER] + columnRight[COL_TIMER]) / 2f,
                (layoutTop + layoutBottom) / 2f, 8f,
                paused ? 0xFFFFC857 : 0xFFFFD3D5, Typeface.MONOSPACE,
                columnRight[COL_TIMER] - columnLeft[COL_TIMER] - 4f * density);

        float buttonRadius = 9f * density;
        drawButton(canvas, COL_PAUSE, Loc.s(context, paused ? "RESUME" : "PAUSE"),
                paused ? 0x66FFC857 : 0x33FFFFFF,
                paused ? 0xFFFFC857 : 0x55FFFFFF,
                0xE6FFFFFF, buttonRadius, density);
        drawButton(canvas, COL_SHOT, Loc.s(context, "SHOT"),
                0x338BE9FF, 0x55FFFFFF, 0xE6FFFFFF, buttonRadius, density);
        drawButton(canvas, COL_SYS, Loc.s(context, "SYS"),
                deviceOn ? 0x33FF6B6B : 0x22FFFFFF,
                deviceOn ? 0x99FF6B6B : 0x33FFFFFF,
                deviceOn ? 0xFFFFC1C4 : 0x88FFFFFF, buttonRadius, density);
        drawButton(canvas, COL_MIC, Loc.s(context, "MIC"),
                micOn ? 0x338BE9FF : 0x22FFFFFF,
                micOn ? 0x998BE9FF : 0x33FFFFFF,
                micOn ? 0xFFBDEFFF : 0x88FFFFFF, buttonRadius, density);
        drawButton(canvas, COL_STOP, Loc.s(context, "STOP"),
                0xE6FF3D3D, 0x55FFFFFF, 0xFFFFFFFF, buttonRadius, density);
    }

    private void drawButton(Canvas canvas, int column, String label,
            int fill, int stroke, int textColor, float radius, float density) {
        drawRounded(canvas, columnLeft[column], layoutTop,
                columnRight[column], layoutBottom, radius, fill, stroke,
                Math.max(1f, density));
        drawCenteredText(canvas, label,
                (columnLeft[column] + columnRight[column]) / 2f,
                (layoutTop + layoutBottom) / 2f, 7.5f, textColor, null,
                columnRight[column] - columnLeft[column] - 6f * density);
    }

    private void drawRounded(Canvas canvas, float left, float top, float right, float bottom,
            float radius, int fill, int stroke, float strokeWidth) {
        shapePaint.setStyle(Paint.Style.FILL);
        shapePaint.setColor(fill);
        canvas.drawRoundRect(left, top, right, bottom, radius, radius, shapePaint);
        shapePaint.setStyle(Paint.Style.STROKE);
        shapePaint.setStrokeWidth(strokeWidth);
        shapePaint.setColor(stroke);
        canvas.drawRoundRect(left, top, right, bottom, radius, radius, shapePaint);
    }

    private void drawCenteredText(Canvas canvas, String text, float cx, float cy,
            float sizeSp, int color, Typeface typeface, float maxWidth) {
        if (text == null || text.isEmpty()) return;
        float size = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
                sizeSp, context.getResources().getDisplayMetrics());
        textPaint.setTextSize(size);
        textPaint.setColor(color);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTypeface(typeface);
        float measured = textPaint.measureText(text);
        if (maxWidth > 0f && measured > maxWidth) {
            textPaint.setTextSize(size * maxWidth / measured);
        }
        Paint.FontMetrics fm = textPaint.getFontMetrics();
        float baseline = cy - (fm.ascent + fm.descent) / 2f;
        canvas.drawText(text, cx, baseline, textPaint);
    }

    private int hitButton(float x, float y) {
        if (root == null) return -1;
        if (y < layoutTop || y > layoutBottom) return -1;
        for (int column = COL_PAUSE; column <= COL_STOP; column++) {
            if (x >= columnLeft[column] && x <= columnRight[column]) return column;
        }
        return -1;
    }

    private float downX, downY;
    private int startX, startY;
    private boolean moved;

    private boolean handleTouch(MotionEvent event) {
        if (root == null || params == null || windowManager == null) return false;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            activeButton = hitButton(event.getX(), event.getY());
            if (activeButton >= 0) {
                return true;
            }
            downX = event.getRawX();
            downY = event.getRawY();
            startX = params.x;
            startY = params.y;
            moved = false;
            Haptics.tick(root);
            return true;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            if (activeButton >= 0) {
                return true;
            }
            float dx = event.getRawX() - downX;
            float dy = event.getRawY() - downY;
            if (Math.hypot(dx, dy) > dp(3)) moved = true;
            Rect bounds = displayBounds();
            int width = params.width > 0 ? params.width : dp(356);
            int height = params.height > 0 ? params.height : dp(OVERLAY_HEIGHT_DP);
            int maxY = Math.max(0, bounds.height() - height);
            params.x = clampX(startX + Math.round(dx), width, bounds);
            params.y = Math.max(0, Math.min(maxY, startY + Math.round(dy)));
            try { windowManager.updateViewLayout(root, params); }
            catch (Throwable ignored) {}
            return true;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (activeButton >= 0) {
                int clicked = activeButton;
                activeButton = -1;
                if (action == MotionEvent.ACTION_UP
                        && hitButton(event.getX(), event.getY()) == clicked) {
                    dispatchButton(clicked);
                }
                return true;
            }
            return moved;
        }
        return true;
    }

    private void dispatchButton(int column) {
        if (listener == null) return;
        switch (column) {
            case COL_PAUSE:
                listener.onPauseResume();
                break;
            case COL_SHOT:
                listener.onScreenshot();
                break;
            case COL_SYS:
                listener.onToggleDevice();
                break;
            case COL_MIC:
                listener.onToggleMic();
                break;
            case COL_STOP:
                listener.onStop();
                break;
            default:
                break;
        }
    }

    private int dp(float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
