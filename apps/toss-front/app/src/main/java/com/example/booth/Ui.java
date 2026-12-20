package com.example.booth;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

/** 화면 곳곳에서 쓰는 그리기 도구: 스퀘어클 모양, 아이콘 심볼, 누름 애니메이션, 서체. */
final class Ui {

    private Ui() {
    }

    // ---------------- 아이콘 종류 ----------------

    static final int G_CAMERA = 0;
    static final int G_FRAME = 1;
    static final int G_SPARKLE = 2;
    static final int G_GRID = 3;
    static final int G_PRINTER = 4;
    static final int G_PERSON = 5;
    static final int G_TIMER = 6;
    static final int G_QUESTION = 7;
    static final int G_BELL = 8;
    static final int G_GEAR = 9;
    static final int G_SEARCH = 10;
    static final int G_CHECK = 11;
    static final int G_WIFI = 12;
    static final int G_SUN = 13;
    static final int G_SPEAKER = 14;
    static final int G_WRENCH = 15;

    // ---------------- 서체 ----------------

    static Typeface light, regular, medium, semibold, bold, heavy;

    /**
     * Pretendard 가변 폰트(assets/fonts)에서 굵기별 서체를 만든다.
     * 가변 폰트의 'wght' 축을 직접 지정해야 굵기가 실제로 달라진다.
     */
    static void loadFonts(Context ctx) {
        try {
            light = weight(ctx, 300);
            regular = weight(ctx, 400);
            medium = weight(ctx, 500);
            semibold = weight(ctx, 600);
            bold = weight(ctx, 700);
            heavy = weight(ctx, 800);
            return;
        } catch (Exception ignored) {
            // 폰트 파일이 없으면 아래 기본값
        }
        light = Typeface.create("sans-serif-light", Typeface.NORMAL);
        regular = Typeface.create("sans-serif", Typeface.NORMAL);
        medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        semibold = medium;
        bold = Typeface.create("sans-serif", Typeface.BOLD);
        heavy = bold;
    }

    private static Typeface weight(Context ctx, int w) {
        Typeface t = new Typeface.Builder(ctx.getAssets(), "fonts/PretendardVariable.ttf")
                .setFontVariationSettings("'wght' " + w)
                .setWeight(w)
                .build();
        if (t == null) throw new IllegalStateException("font");
        return t;
    }

    // ---------------- 모양 ----------------

    /** iOS 아이콘처럼 모서리가 매끈하게 이어지는 스퀘어클(초타원, n=5). */
    static Path squircle(RectF r) {
        Path p = new Path();
        float cx = r.centerX(), cy = r.centerY();
        float a = r.width() / 2f, b = r.height() / 2f;
        double n = 5.0;
        int steps = 96;
        for (int i = 0; i <= steps; i++) {
            double t = 2 * Math.PI * i / steps;
            double ct = Math.cos(t), st = Math.sin(t);
            float x = (float) (cx + a * Math.signum(ct) * Math.pow(Math.abs(ct), 2.0 / n));
            float y = (float) (cy + b * Math.signum(st) * Math.pow(Math.abs(st), 2.0 / n));
            if (i == 0) p.moveTo(x, y);
            else p.lineTo(x, y);
        }
        p.close();
        return p;
    }

    static int lerpColor(int a, int b, float t) {
        t = clamp(t, 0f, 1f);
        return Color.argb(
                Math.round(Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * t),
                Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * t),
                Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * t),
                Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t));
    }

    static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    // ---------------- 누름 애니메이션 ----------------

    /**
     * 누르면 스프링으로 살짝 작아지고, 떼면 통 하고 돌아오면서 onClick 실행.
     * iOS 홈 화면 아이콘을 눌렀을 때 느낌.
     */
    static void pressable(View v, float pressedScale, Runnable onClick) {
        Spring s = new Spring(1f, 700f, 0.75f, value -> {
            v.setScaleX(value);
            v.setScaleY(value);
        });
        v.setOnTouchListener((view, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    s.config(700f, 0.75f).animateTo(pressedScale);
                    view.setAlpha(0.85f);
                    return true;
                case MotionEvent.ACTION_UP: {
                    view.setAlpha(1f);
                    boolean inside = e.getX() >= 0 && e.getY() >= 0
                            && e.getX() <= view.getWidth() && e.getY() <= view.getHeight();
                    s.config(380f, 0.42f).animateTo(1f);
                    if (inside && onClick != null) onClick.run();
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    view.setAlpha(1f);
                    s.config(380f, 0.6f).animateTo(1f);
                    return true;
                default:
                    return true;
            }
        });
    }

    // ---------------- 아이콘 심볼 (흰색 선/면) ----------------

    static void drawGlyph(Canvas c, int glyph, float cx, float cy, float s, int color, int alpha) {
        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(s * 0.07f);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setColor(color);
        stroke.setAlpha(alpha);
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(color);
        fill.setAlpha(alpha);

        switch (glyph) {
            case G_CAMERA: {
                c.drawRoundRect(new RectF(cx - .30f * s, cy - .16f * s, cx + .30f * s, cy + .22f * s),
                        .08f * s, .08f * s, stroke);
                Path bump = new Path();
                bump.moveTo(cx - .12f * s, cy - .16f * s);
                bump.lineTo(cx - .08f * s, cy - .24f * s);
                bump.lineTo(cx + .08f * s, cy - .24f * s);
                bump.lineTo(cx + .12f * s, cy - .16f * s);
                c.drawPath(bump, stroke);
                c.drawCircle(cx, cy + .03f * s, .095f * s, stroke);
                c.drawCircle(cx + .2f * s, cy - .08f * s, .025f * s, fill);
                break;
            }
            case G_FRAME: {
                c.drawRoundRect(new RectF(cx - .28f * s, cy - .24f * s, cx + .28f * s, cy + .24f * s),
                        .07f * s, .07f * s, stroke);
                Path m = new Path();
                m.moveTo(cx - .19f * s, cy + .14f * s);
                m.lineTo(cx - .05f * s, cy - .02f * s);
                m.lineTo(cx + .05f * s, cy + .08f * s);
                m.lineTo(cx + .11f * s, cy + .02f * s);
                m.lineTo(cx + .19f * s, cy + .14f * s);
                c.drawPath(m, stroke);
                c.drawCircle(cx + .1f * s, cy - .1f * s, .04f * s, fill);
                break;
            }
            case G_SPARKLE: {
                c.drawPath(star(cx - .04f * s, cy + .04f * s, .25f * s, .06f * s), fill);
                c.drawPath(star(cx + .18f * s, cy - .18f * s, .1f * s, .028f * s), fill);
                break;
            }
            case G_GRID: {
                float q = .19f * s, g = .06f * s;
                for (int i = 0; i < 2; i++) {
                    for (int j = 0; j < 2; j++) {
                        float l = cx - q - g / 2 + i * (q + g);
                        float t = cy - q - g / 2 + j * (q + g);
                        c.drawRoundRect(new RectF(l, t, l + q, t + q), .05f * s, .05f * s, fill);
                    }
                }
                break;
            }
            case G_PRINTER: {
                c.drawRect(new RectF(cx - .15f * s, cy - .27f * s, cx + .15f * s, cy - .1f * s), stroke);
                c.drawRoundRect(new RectF(cx - .3f * s, cy - .1f * s, cx + .3f * s, cy + .14f * s),
                        .06f * s, .06f * s, stroke);
                c.drawRect(new RectF(cx - .15f * s, cy + .05f * s, cx + .15f * s, cy + .28f * s), fill);
                break;
            }
            case G_PERSON: {
                c.drawCircle(cx, cy - .11f * s, .1f * s, stroke);
                c.drawArc(new RectF(cx - .22f * s, cy + .04f * s, cx + .22f * s, cy + .44f * s),
                        180, 180, false, stroke);
                break;
            }
            case G_TIMER: {
                c.drawCircle(cx, cy + .03f * s, .25f * s, stroke);
                c.drawLine(cx, cy + .03f * s, cx, cy - .1f * s, stroke);
                c.drawLine(cx, cy + .03f * s, cx + .1f * s, cy + .03f * s, stroke);
                c.drawLine(cx - .06f * s, cy - .3f * s, cx + .06f * s, cy - .3f * s, stroke);
                break;
            }
            case G_QUESTION: {
                Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
                t.setColor(color);
                t.setAlpha(alpha);
                t.setTextSize(.6f * s);
                t.setTypeface(bold);
                t.setTextAlign(Paint.Align.CENTER);
                c.drawText("?", cx, cy + .21f * s, t);
                break;
            }
            case G_BELL: {
                Path b = new Path();
                b.moveTo(cx - .24f * s, cy + .14f * s);
                b.quadTo(cx - .18f * s, cy + .08f * s, cx - .18f * s, cy - .04f * s);
                b.cubicTo(cx - .18f * s, cy - .3f * s, cx + .18f * s, cy - .3f * s, cx + .18f * s, cy - .04f * s);
                b.quadTo(cx + .18f * s, cy + .08f * s, cx + .24f * s, cy + .14f * s);
                b.close();
                c.drawPath(b, fill);
                c.drawCircle(cx, cy + .21f * s, .05f * s, fill);
                break;
            }
            case G_GEAR: {
                c.drawCircle(cx, cy, .17f * s, stroke);
                c.drawCircle(cx, cy, .06f * s, fill);
                for (int i = 0; i < 8; i++) {
                    double a = Math.PI * i / 4;
                    float x1 = (float) (cx + Math.cos(a) * .19f * s), y1 = (float) (cy + Math.sin(a) * .19f * s);
                    float x2 = (float) (cx + Math.cos(a) * .27f * s), y2 = (float) (cy + Math.sin(a) * .27f * s);
                    c.drawLine(x1, y1, x2, y2, stroke);
                }
                break;
            }
            case G_SEARCH: {
                c.drawCircle(cx - .06f * s, cy - .06f * s, .2f * s, stroke);
                c.drawLine(cx + .09f * s, cy + .09f * s, cx + .26f * s, cy + .26f * s, stroke);
                break;
            }
            case G_CHECK: {
                Path k = new Path();
                k.moveTo(cx - .26f * s, cy + .02f * s);
                k.lineTo(cx - .08f * s, cy + .2f * s);
                k.lineTo(cx + .28f * s, cy - .2f * s);
                stroke.setStrokeWidth(s * .11f);
                c.drawPath(k, stroke);
                break;
            }
            case G_WIFI: {
                for (int i = 0; i < 3; i++) {
                    float r = (.12f + i * .12f) * s;
                    c.drawArc(new RectF(cx - r, cy + .18f * s - r, cx + r, cy + .18f * s + r),
                            225, 90, false, stroke);
                }
                c.drawCircle(cx, cy + .18f * s, .05f * s, fill);
                break;
            }
            case G_SUN: {
                c.drawCircle(cx, cy, .12f * s, fill);
                for (int i = 0; i < 8; i++) {
                    double a = Math.PI * i / 4;
                    c.drawLine((float) (cx + Math.cos(a) * .2f * s), (float) (cy + Math.sin(a) * .2f * s),
                            (float) (cx + Math.cos(a) * .28f * s), (float) (cy + Math.sin(a) * .28f * s), stroke);
                }
                break;
            }
            case G_SPEAKER: {
                Path sp = new Path();
                sp.moveTo(cx - .28f * s, cy - .08f * s);
                sp.lineTo(cx - .14f * s, cy - .08f * s);
                sp.lineTo(cx + .02f * s, cy - .24f * s);
                sp.lineTo(cx + .02f * s, cy + .24f * s);
                sp.lineTo(cx - .14f * s, cy + .08f * s);
                sp.lineTo(cx - .28f * s, cy + .08f * s);
                sp.close();
                c.drawPath(sp, fill);
                c.drawArc(new RectF(cx - .06f * s, cy - .16f * s, cx + .26f * s, cy + .16f * s), -50, 100, false, stroke);
                break;
            }
            case G_WRENCH: {
                stroke.setStrokeWidth(s * .1f);
                c.drawLine(cx - .2f * s, cy + .2f * s, cx + .08f * s, cy - .08f * s, stroke);
                c.drawCircle(cx + .14f * s, cy - .14f * s, .1f * s, stroke);
                break;
            }
            default:
                break;
        }
    }

    private static Path star(float cx, float cy, float outer, float inner) {
        Path p = new Path();
        for (int i = 0; i < 8; i++) {
            double a = -Math.PI / 2 + Math.PI * i / 4;
            float r = (i % 2 == 0) ? outer : inner;
            float x = (float) (cx + Math.cos(a) * r), y = (float) (cy + Math.sin(a) * r);
            if (i == 0) p.moveTo(x, y);
            else p.lineTo(x, y);
        }
        p.close();
        return p;
    }
}
