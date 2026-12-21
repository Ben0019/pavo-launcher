package com.ben.pavo;

import android.content.Context;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.widget.TextView;

/** TextView that translates exact English catalogue strings as they are set. */
final class LTextView extends TextView {
    private boolean localize = true;

    void setLocalize(boolean value) {
        localize = value;
    }

    public LTextView(Context c) {
        super(c);
        applyFont();
    }

    public LTextView(Context c, AttributeSet attrs) {
        super(c, attrs);
        applyFont();
    }

    public LTextView(Context c, AttributeSet attrs, int defStyle) {
        super(c, attrs, defStyle);
        applyFont();
    }

    private void applyFont() {
        try {
            setTypeface(Fonts.ui());
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void setText(CharSequence text, BufferType type) {
        CharSequence value = localize ? Loc.t(getContext(), text) : text;
        if (localize && value instanceof android.text.Spanned) {
            value = Loc.spanned(getContext(), (android.text.Spanned) value);
        }
        super.setText(value, type);
    }

    @Override
    public void setContentDescription(CharSequence description) {
        super.setContentDescription(localize ? Loc.t(getContext(), description) : description);
    }
}
