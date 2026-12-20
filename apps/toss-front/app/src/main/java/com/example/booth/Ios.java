package com.example.booth;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/** iOS 기본 색과 컨트롤(세그먼트, 스테퍼). */
final class Ios {

    private Ios() {
    }

    // iOS 라이트 모드 시스템 색
    static final int GROUPED_BG = 0xFFF2F2F7;
    static final int CARD = 0xFFFFFFFF;
    static final int LABEL = 0xFF000000;
    static final int LABEL2 = 0x993C3C43;   // secondaryLabel
    static final int LABEL3 = 0x4D3C3C43;   // tertiaryLabel
    static final int SEPARATOR = 0xFFC6C6C8;
    static final int FILL = 0xFFEEEEEF;     // 세그먼트·스테퍼 바탕
    static final int FILL_PRESSED = 0xFFD8D8DC;
    static final int BLUE = 0xFF007AFF;
    static final int RED = 0xFFFF3B30;
    static final int PINK = 0xFFFF2D55;
    static final int ORANGE = 0xFFFF9500;
    static final int GREEN = 0xFF34C759;
    static final int PURPLE = 0xFFAF52DE;
    static final int INDIGO = 0xFF5856D6;
    static final int TEAL = 0xFF30B0C7;
    static final int GRAY = 0xFF8E8E93;

    interface OnChange {
        void changed(int value);
    }

    /** iOS 세그먼트 컨트롤: 흰 손잡이가 스프링으로 미끄러진다. */
    static final class Segmented extends View {
        private final String[] items;
        private int selected;
        private final OnChange listener;
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumb = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint sep = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Spring pos;
        private final Spring squeeze;
        private float thumbPos;
        private float thumbScale = 1f;

        Segmented(Context c, String[] items, int selected, OnChange listener) {
            super(c);
            this.items = items;
            this.selected = selected;
            this.listener = listener;
            this.thumbPos = selected;
            setLayerType(LAYER_TYPE_SOFTWARE, null); // 손잡이 그림자용
            bg.setColor(FILL);
            thumb.setColor(Color.WHITE);
            float d = c.getResources().getDisplayMetrics().density;
            thumb.setShadowLayer(4 * d, 0, 1.5f * d, 0x26000000);
            sep.setColor(0x4D8E8E93);
            text.setTextAlign(Paint.Align.CENTER);
            text.setColor(LABEL);
            pos = new Spring(selected, 420f, 0.82f, v -> {
                thumbPos = v;
                invalidate();
            });
            squeeze = new Spring(1f, 600f, 0.7f, v -> {
                thumbScale = v;
                invalidate();
            });
        }

        @Override
        protected void onDraw(Canvas c) {
            float d = getResources().getDisplayMetrics().density;
            float w = getWidth(), h = getHeight();
            float r = Math.min(h / 2f, 9 * d);
            c.drawRoundRect(new RectF(0, 0, w, h), r, r, bg);
            float seg = w / items.length;
            // 구분선 (손잡이 근처는 숨김)
            for (int i = 1; i < items.length; i++) {
                float x = seg * i;
                float near = Math.min(Math.abs(thumbPos - (i - 1)), Math.abs(thumbPos - i));
                sep.setAlpha(Math.round(255 * Ui.clamp(near * 2f - 0.2f, 0, 1) * 0.3f));
                c.drawRect(x - 0.5f * d, h * 0.28f, x + 0.5f * d, h * 0.72f, sep);
            }
            float in = 2 * d;
            float cx = seg * thumbPos + seg / 2f;
            float tw = (seg - 2 * in) * thumbScale, th = (h - 2 * in) * thumbScale;
            c.drawRoundRect(new RectF(cx - tw / 2, h / 2 - th / 2, cx + tw / 2, h / 2 + th / 2),
                    r - in, r - in, thumb);
            text.setTextSize(Math.min(15 * d, h * 0.42f));
            for (int i = 0; i < items.length; i++) {
                text.setTypeface(i == selected ? Ui.semibold : Ui.medium);
                Paint.FontMetrics fm = text.getFontMetrics();
                c.drawText(items[i], seg * i + seg / 2f, h / 2f - (fm.ascent + fm.descent) / 2f, text);
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            int idx = (int) Ui.clamp(e.getX() / (getWidth() / (float) items.length), 0, items.length - 1);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    getParent().requestDisallowInterceptTouchEvent(true);
                    if (idx == selected) squeeze.config(600f, 0.7f).animateTo(0.94f);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    return true;
                case MotionEvent.ACTION_UP:
                    squeeze.config(500f, 0.5f).animateTo(1f);
                    if (idx != selected) {
                        selected = idx;
                        pos.animateTo(idx);
                        if (listener != null) listener.changed(idx);
                    }
                    invalidate();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    squeeze.animateTo(1f);
                    return true;
                default:
                    return true;
            }
        }
    }

    /** iOS 스테퍼: [ − | + ] */
    static final class Stepper extends View {
        private int value;
        private final int min, max;
        private final OnChange listener;
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint press = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int pressedSide = -1;
        private float pressAlpha;
        private final Spring pressSpring;
        private int fg = LABEL, fgOff = LABEL3;

        void setDarkMode() {
            bg.setColor(0xFF2C2C2E);
            press.setColor(0xFF48484A);
            fg = Color.WHITE;
            fgOff = 0x4DEBEBF5;
            invalidate();
        }

        Stepper(Context c, int value, int min, int max, OnChange listener) {
            super(c);
            this.value = value;
            this.min = min;
            this.max = max;
            this.listener = listener;
            bg.setColor(FILL);
            press.setColor(FILL_PRESSED);
            line.setStrokeCap(Paint.Cap.ROUND);
            pressSpring = new Spring(0f, 500f, 1f, v -> {
                pressAlpha = v;
                invalidate();
            });
        }

        @Override
        protected void onDraw(Canvas c) {
            float d = getResources().getDisplayMetrics().density;
            float w = getWidth(), h = getHeight(), half = w / 2f;
            float r = 8 * d;
            c.drawRoundRect(new RectF(0, 0, w, h), r, r, bg);
            if (pressedSide >= 0 && pressAlpha > 0) {
                press.setAlpha(Math.round(255 * Ui.clamp(pressAlpha, 0, 1)));
                c.save();
                c.clipRect(pressedSide * half, 0, pressedSide * half + half, h);
                c.drawRoundRect(new RectF(0, 0, w, h), r, r, press);
                c.restore();
            }
            line.setColor(0x4D8E8E93);
            line.setStrokeWidth(1 * d);
            c.drawLine(half, h * 0.28f, half, h * 0.72f, line);
            line.setStrokeWidth(2 * d);
            float g = 7 * d;
            line.setColor(value > min ? fg : fgOff);
            c.drawLine(half / 2 - g, h / 2, half / 2 + g, h / 2, line);
            line.setColor(value < max ? fg : fgOff);
            c.drawLine(half * 1.5f - g, h / 2, half * 1.5f + g, h / 2, line);
            c.drawLine(half * 1.5f, h / 2 - g, half * 1.5f, h / 2 + g, line);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            int side = e.getX() < getWidth() / 2f ? 0 : 1;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    getParent().requestDisallowInterceptTouchEvent(true);
                    pressedSide = side;
                    pressSpring.snapTo(1f);
                    return true;
                case MotionEvent.ACTION_UP: {
                    pressSpring.animateTo(0f);
                    int nv = value + (side == 0 ? -1 : 1);
                    if (nv >= min && nv <= max) {
                        value = nv;
                        if (listener != null) listener.changed(value);
                    } else if (listener != null) {
                        listener.changed(Integer.MIN_VALUE); // 끝에 닿음
                    }
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    pressSpring.animateTo(0f);
                    return true;
                default:
                    return true;
            }
        }
    }
}
