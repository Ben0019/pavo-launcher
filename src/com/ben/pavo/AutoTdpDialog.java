package com.ben.pavo;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * The Auto TDP window opened from the Performance Tuner's AUTO chip: on/off,
 * target frame rate and mode. Same glass card and controller handling as the
 * Perf Log options popup. Today Auto only logs what it would do (shadow mode).
 */
final class AutoTdpDialog {
    private static final int[] FPS = {30, 40, 60, 120};
    private static final String[] MODES = {"EFFICIENT", "BALANCED", "SMOOTH"};

    private final Activity activity;
    private final Prefs prefs;
    private final int accent;
    private final GlassPanel base;
    private final Runnable onChanged;

    private Dialog dialog;
    private final List<List<TextView>> rows = new ArrayList<>();
    private final List<TextView> onOff = new ArrayList<>();
    private final List<TextView> fpsChips = new ArrayList<>();
    private final List<TextView> modeChips = new ArrayList<>();
    private TextView done;

    AutoTdpDialog(Activity activity, Prefs prefs, int accent, GlassPanel base,
                  Runnable onChanged) {
        this.activity = activity;
        this.prefs = prefs;
        this.accent = accent;
        this.base = base;
        this.onChanged = onChanged;
    }

    void show() {
        if (dialog != null) return;
        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);

        FrameLayout overlay = new FrameLayout(activity);
        overlay.setBackgroundColor(0x66070A12);
        overlay.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });

        Backdrop backdrop = base != null ? base.getBackdrop() : null;
        GlassPanel card = new GlassPanel(activity, backdrop, accent, 0x4D0B0E14, 26, true);
        card.setClearGlass(true);
        card.setClearBodyAlpha(0x14);
        card.setLiquidClear(true);
        card.setRimWidthDp(1.3f);
        card.setSheenStrength(0.9f);
        card.setBackdropSaturation(prefs.builtinSaturation() / 100f);
        card.setBackdropDarkness(prefs.builtinBackdropDarkness() / 100f);
        card.setDeepBackdrop(true);
        card.setLiquidEffect(true);
        card.setSurfaceAlpha(prefs.builtinTransparency() / 100f);
        card.setClickable(true);
        card.setPadding(dp(22), dp(16), dp(22), dp(14));

        int sw = activity.getResources().getDisplayMetrics().widthPixels;
        FrameLayout cardClip = new FrameLayout(activity);
        cardClip.setBackgroundColor(Color.TRANSPARENT);
        cardClip.setClipToOutline(true);
        cardClip.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, android.graphics.Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(26));
            }
        });
        overlay.addView(cardClip, new FrameLayout.LayoutParams(
                Math.min(dp(520), sw - dp(48)), ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));
        cardClip.addView(card, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Header: title and close.
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("AUTO TDP", 10f, accent, false);
        title.setLetterSpacing(0.14f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        header.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView close = text("×", 22f, 0xCCFFFFFF, false);
        close.setGravity(Gravity.CENTER);
        close.setIncludeFontPadding(false);
        close.setPadding(dp(8), 0, dp(2), 0);
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                dialog.dismiss();
            }
        });
        header.addView(close);
        card.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // AUTO: off / on.
        section(card, "AUTO");
        String[] stateLabels = {"OFF", "ON"};
        for (int i = 0; i < 2; i++) {
            final boolean value = i == 1;
            onOff.add(chip(stateLabels[i], true));
            onOff.get(i).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Haptics.click(v);
                    prefs.setAutoTdpShadow(value);
                    if (value) AutoTdpShadow.start(activity);
                    refreshStyles();
                }
            });
        }
        card.addView(row(onOff));

        // Target frame rate.
        section(card, "FRAME RATE");
        for (int i = 0; i < FPS.length; i++) {
            final int value = FPS[i];
            TextView c = chip(value + " " + Loc.s(activity, "FPS"), false);
            c.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Haptics.click(v);
                    prefs.setAutoTdpTargetFps(value);
                    refreshStyles();
                }
            });
            fpsChips.add(c);
        }
        card.addView(row(fpsChips));

        // Mode (bias).
        section(card, "MODE");
        for (int i = 0; i < MODES.length; i++) {
            final int value = i;
            TextView c = chip(MODES[i], true);
            c.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    Haptics.click(v);
                    prefs.setAutoTdpBias(value);
                    refreshStyles();
                }
            });
            modeChips.add(c);
        }
        card.addView(row(modeChips));

        TextView hint = text("Beta: logs what Auto TDP would do. Nothing is applied yet.",
                10.5f, 0x88FFFFFF, false);
        hint.setPadding(0, dp(10), 0, 0);
        card.addView(hint);

        done = text("DONE", 10f, 0xFF061015, false);
        done.setGravity(Gravity.CENTER);
        done.setPadding(dp(16), dp(9), dp(16), dp(9));
        done.setBackground(Ui.rounded(accent, dp(12)));
        done.setFocusable(true);
        done.setDefaultFocusHighlightEnabled(false);
        done.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Haptics.click(v);
                dialog.dismiss();
            }
        });
        done.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean focused) {
                v.setBackground(focused ? Ui.focusRing(activity, dp(12))
                        : Ui.rounded(accent, dp(12)));
            }
        });
        LinearLayout.LayoutParams doneLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        doneLp.topMargin = dp(12);
        card.addView(done, doneLp);

        rows.add(onOff);
        rows.add(fpsChips);
        rows.add(modeChips);
        List<TextView> doneRow = new ArrayList<>();
        doneRow.add(done);
        rows.add(doneRow);
        refreshStyles();

        dialog.setOnKeyListener(new Dialog.OnKeyListener() {
            @Override
            public boolean onKey(android.content.DialogInterface d, int keyCode, KeyEvent event) {
                if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
                if (keyCode == KeyEvent.KEYCODE_BUTTON_B || keyCode == KeyEvent.KEYCODE_BACK) {
                    dialog.dismiss();
                    return true;
                }
                View focused = dialog.getCurrentFocus();
                if (keyCode == KeyEvent.KEYCODE_BUTTON_A
                        || keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                        || keyCode == KeyEvent.KEYCODE_ENTER) {
                    if (focused != null) focused.performClick();
                    else firstSelected().requestFocus();
                    return true;
                }
                int dx = keyCode == KeyEvent.KEYCODE_DPAD_LEFT ? -1
                        : keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : 0;
                int dy = keyCode == KeyEvent.KEYCODE_DPAD_UP ? -1
                        : keyCode == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : 0;
                if (dx != 0 || dy != 0) {
                    move(focused, dx, dy);
                    return true;
                }
                return false;
            }
        });
        dialog.setOnDismissListener(new Dialog.OnDismissListener() {
            @Override
            public void onDismiss(android.content.DialogInterface d) {
                dialog = null;
                if (onChanged != null) onChanged.run();
            }
        });

        dialog.setContentView(overlay);
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.width = WindowManager.LayoutParams.MATCH_PARENT;
            lp.height = WindowManager.LayoutParams.MATCH_PARENT;
            lp.dimAmount = 0f;
            window.setAttributes(lp);
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT);
            window.getDecorView().setBackgroundColor(Color.TRANSPARENT);
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            if (Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(false);
                WindowInsetsController controller = window.getDecorView()
                        .getWindowInsetsController();
                if (controller != null) {
                    controller.hide(WindowInsets.Type.systemBars());
                    controller.setSystemBarsBehavior(
                            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            }
        }
        firstSelected().requestFocus();
    }

    private TextView firstSelected() {
        return prefs.autoTdpShadow() ? onOff.get(1) : onOff.get(0);
    }

    /** Move focus one chip in a row, or to the same column of the next row. */
    private void move(View focused, int dx, int dy) {
        int r = -1;
        int c = 0;
        for (int i = 0; i < rows.size(); i++) {
            int idx = rows.get(i).indexOf(focused);
            if (idx >= 0) {
                r = i;
                c = idx;
            }
        }
        if (r < 0) {
            firstSelected().requestFocus();
            return;
        }
        if (dx != 0) {
            List<TextView> row = rows.get(r);
            int n = Math.max(0, Math.min(row.size() - 1, c + dx));
            row.get(n).requestFocus();
            return;
        }
        int nr = Math.max(0, Math.min(rows.size() - 1, r + dy));
        List<TextView> row = rows.get(nr);
        row.get(Math.min(c, row.size() - 1)).requestFocus();
    }

    private void refreshStyles() {
        boolean on = prefs.autoTdpShadow();
        style(onOff.get(0), !on);
        style(onOff.get(1), on);
        for (int i = 0; i < FPS.length; i++) style(fpsChips.get(i), FPS[i] == prefs.autoTdpTargetFps());
        for (int i = 0; i < modeChips.size(); i++) style(modeChips.get(i), i == prefs.autoTdpBias());
    }

    private void style(TextView chip, boolean selected) {
        chip.setTag(selected);
        chip.setTextColor(selected ? 0xFF061015 : 0xE6FFFFFF);
        chip.setBackground(selected
                ? Ui.rounded(accent, dp(10))
                : Ui.rounded(0x18FFFFFF, dp(10), 0x33FFFFFF, dp(1)));
    }

    private TextView chip(String label, boolean localize) {
        final TextView t = text(label, 10f, 0xE6FFFFFF, true);
        if (!localize && t instanceof LTextView) ((LTextView) t).setLocalize(false);
        t.setGravity(Gravity.CENTER);
        t.setFocusable(true);
        t.setDefaultFocusHighlightEnabled(false);
        t.setPadding(dp(7), dp(6), dp(7), dp(6));
        t.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        v.setPressed(true);
                        v.requestFocus();
                        return true;
                    case MotionEvent.ACTION_UP:
                        v.setPressed(false);
                        v.performClick();
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        return true;
                    default:
                        return false;
                }
            }
        });
        t.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean focused) {
                if (focused) {
                    v.setBackground(Ui.focusRing(activity, dp(10)));
                    Haptics.tick(v);
                } else {
                    Object tag = v.getTag();
                    style((TextView) v, tag instanceof Boolean && (Boolean) tag);
                }
            }
        });
        return t;
    }

    private LinearLayout row(List<TextView> chips) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < chips.size(); i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i < chips.size() - 1) lp.rightMargin = dp(4);
            row.addView(chips.get(i), lp);
        }
        return row;
    }

    private void section(LinearLayout card, String label) {
        TextView t = text(label, 9.5f, 0xFF8FB4FF, false);
        t.setLetterSpacing(0.12f);
        t.setPadding(0, dp(12), 0, dp(6));
        card.addView(t);
    }

    private TextView text(String value, float size, int color, boolean medium) {
        TextView t = new LTextView(activity);
        t.setText(value);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
        t.setTextColor(color);
        if (medium) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private int dp(float v) {
        return Ui.dp(activity, v);
    }
}
