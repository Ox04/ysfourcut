package com.example.booth;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;

/**
 * 네 컷 → 최종 흑백 비트맵. 웹(packages/imaging)의 가로 배치(landscapeLayout)·프레임·글자 규칙과
 * 실측 감열 번짐 모델(bleed.ts)을 그대로 옮겼다.
 * 웹과 다른 점: 번짐 모델의 세로축은 종이 이송 방향이므로 돌린 뒤(인쇄 방향에서) 디더링한다.
 */
final class Strip {

    private Strip() {
    }

    static final String TITLE = "YS FOURCUT";

    /** 인쇄 방향 결과. bits: 1 = 검정, width = 종이 인쇄 폭. */
    static final class Result {
        final int width, height;
        final byte[] bits;

        Result(int width, int height, byte[] bits) {
            this.width = width;
            this.height = height;
            this.bits = bits;
        }

        /** 계약: msb-first, blackBit=1, stride = ceil(width/8), 남는 비트는 흰색 0. */
        byte[] packed() {
            int stride = (width + 7) / 8;
            byte[] out = new byte[stride * height];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    if (bits[y * width + x] != 0) out[y * stride + (x >> 3)] |= (byte) (0x80 >> (x & 7));
                }
            }
            return out;
        }

        /** 번진 종이 모습(회색). 화면 미리보기용이고 인쇄에는 bits가 그대로 간다. */
        Bitmap paperPreview() {
            float[] dark = simulateBleed(bits, width, height);
            int[] px = new int[width * height];
            for (int i = 0; i < px.length; i++) {
                int v = Math.round(255 * (1 - dark[i]));
                px[i] = Color.rgb(v, v, v);
            }
            return Bitmap.createBitmap(px, width, height, Bitmap.Config.ARGB_8888);
        }
    }

    // ---------------- 실측 번짐 모델 (bleed.ts MEASURED_BLEED) ----------------

    static float bleedStrength = 1f; // 관리자 화면 "번짐 세기" (웹 장치·점검 패널과 같은 뜻)
    private static final float H = 0.333f, V2 = 0.334f, D = 0.142f, THRESHOLD = 1f, SPAN = 1.332f;

    private static float darkness(float heat) {
        float t = THRESHOLD / bleedStrength, s = SPAN / bleedStrength;
        return Math.min(1f, Math.max(0f, (heat - t) / s));
    }

    static float[] simulateBleed(byte[] bits, int w, int h) {
        float[] out = new float[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                if (bits[i] != 0) {
                    out[i] = 1;
                    continue;
                }
                float heat = at(bits, w, h, x, y - 1) + at(bits, w, h, x, y + 1)
                        + H * (at(bits, w, h, x - 1, y) + at(bits, w, h, x + 1, y))
                        + V2 * (at(bits, w, h, x, y - 2) + at(bits, w, h, x, y + 2))
                        + D * (at(bits, w, h, x - 1, y - 1) + at(bits, w, h, x + 1, y - 1)
                        + at(bits, w, h, x - 1, y + 1) + at(bits, w, h, x + 1, y + 1));
                out[i] = darkness(heat);
            }
        }
        return out;
    }

    private static int at(byte[] b, int w, int h, int x, int y) {
        return x < 0 || y < 0 || x >= w || y >= h ? 0 : b[y * w + x];
    }

    /** bleed.ts ditherWithBleed와 같은 계산. gray: 0 검정 ~ 255 흰색. */
    static byte[] ditherWithBleed(int[] gray, int w, int h) {
        float[] want = new float[gray.length];
        for (int i = 0; i < gray.length; i++) want[i] = (255 - gray[i]) / 255f;
        byte[] bits = new byte[w * h];
        float[] heat = new float[w * h];
        int[][] off = {{0, -1}, {0, -2}, {-1, 0}, {-1, -1}, {1, -1}};
        float[] wt = {1, V2, H, D, D};
        int[] nIdx = new int[5];
        float[] nW = new float[5];

        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                int n = 0;
                for (int k = 0; k < 5; k++) {
                    int nx = x + off[k][0], ny = y + off[k][1];
                    if (nx >= 0 && ny >= 0 && nx < w) {
                        nIdx[n] = ny * w + nx;
                        nW[n++] = wt[k];
                    }
                }
                float received = 0, asBlack = 1;
                for (int k = 0; k < n; k++) {
                    if (bits[nIdx[k]] != 0) received += nW[k];
                    else asBlack += darkness(heat[nIdx[k]] + nW[k]) - darkness(heat[nIdx[k]]);
                }
                float asWhite = darkness(received);
                float target = want[i], error;
                if (Math.abs(target - asBlack) < Math.abs(target - asWhite)) {
                    bits[i] = 1;
                    for (int k = 0; k < n; k++) if (bits[nIdx[k]] == 0) heat[nIdx[k]] += nW[k];
                    error = target - asBlack;
                } else {
                    heat[i] = received;
                    error = target - asWhite;
                }
                if (x + 1 < w) want[i + 1] += error * 7 / 16;
                if (y + 1 < h) {
                    if (x > 0) want[i + w - 1] += error * 3 / 16;
                    want[i + w] += error * 5 / 16;
                    if (x + 1 < w) want[i + w + 1] += error / 16;
                }
            }
        }
        return bits;
    }

    // ---------------- 배치·합성 ----------------

    private static int scaled(float v, float scale, int min) {
        return Math.max(min, Math.round(v * scale));
    }

    /**
     * photos: 네 컷(어떤 크기든 가운데를 4:3으로 잘라 쓴다). paperWidth: 프로필의 인쇄 내용 폭(dot).
     * brightness·contrast: 웹 applyBrightnessContrast와 같은 -100~100.
     */
    static Result compose(Bitmap[] photos, int paperWidth, boolean receiptFrame, int brightness, int contrast,
                          String caption, String date, Typeface font) {
        // landscapeLayout: 돌려서 보는 좌표(가로 W × 세로 paperWidth)
        float scale = paperWidth / 576f;
        int margin = scaled(16, scale, 2), band = scaled(64, scale, 12);
        int rawH = paperWidth - band - margin;
        int photoH = rawH - rawH % 3, photoW = photoH / 3 * 4;
        int gap = scaled(12, scale, 2), n = photos.length;
        int W = margin * 2 + photoW * n + gap * (n - 1), Hh = paperWidth;
        int t = scaled(2, scale, 1);
        int ruleY = Math.max(1, band - t - Math.max(1, gap / 2));
        int bandW = W - margin * 2, half = bandW / 2;

        // 1) 사진만 회색으로 그린다
        Bitmap page = Bitmap.createBitmap(W, Hh, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(page);
        c.drawColor(Color.WHITE);
        Paint smooth = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        for (int k = 0; k < n; k++) {
            Bitmap p = photos[k];
            int cw = p.getWidth(), ch = p.getHeight();
            Rect src = cw * 3 > ch * 4
                    ? new Rect((cw - ch * 4 / 3) / 2, 0, (cw + ch * 4 / 3) / 2, ch)
                    : new Rect(0, (ch - cw * 3 / 4) / 2, cw, (ch + cw * 3 / 4) / 2);
            int x = margin + k * (photoW + gap);
            c.drawBitmap(p, src, new Rect(x, band, x + photoW, band + photoH), smooth);
        }
        int[] px = new int[W * Hh];
        page.getPixels(px, 0, W, 0, 0, W, Hh);
        page.recycle();

        // 2) 회색 + 명암, 시계 방향 90°로 돌려 인쇄 방향(폭 Hh, 높이 W)에 놓는다
        float b = Math.max(-100, Math.min(100, brightness)) * 1.27f;
        float cc = Math.max(-100, Math.min(100, contrast)) * 1.27f;
        float factor = (259 * (cc + 255)) / (255 * (259 - cc));
        int[] gray = new int[W * Hh];
        for (int y = 0; y < Hh; y++) {
            for (int x = 0; x < W; x++) {
                int v = px[y * W + x];
                float l = 0.299f * Color.red(v) + 0.587f * Color.green(v) + 0.114f * Color.blue(v);
                int g = Math.round(factor * (Math.round(l) - 128) + 128 + b);
                gray[x * Hh + (Hh - 1 - y)] = Math.max(0, Math.min(255, g));
            }
        }
        // 사진 밖(여백)은 명암 조정 없이 흰색
        for (int y = 0; y < Hh; y++) {
            for (int x = 0; x < W; x++) {
                boolean inPhoto = y >= band && y < band + photoH && x >= margin && x < W - margin
                        && (x - margin) % (photoW + gap) < photoW;
                if (!inPhoto) gray[x * Hh + (Hh - 1 - y)] = 255;
            }
        }
        byte[] bits = ditherWithBleed(gray, Hh, W);

        // 3) 프레임·글자를 검정으로 얹는다 (웹 drawStripFrame·textLayer)
        Bitmap ink = Bitmap.createBitmap(W, Hh, Bitmap.Config.ARGB_8888);
        Canvas ic = new Canvas(ink);
        ic.drawColor(Color.WHITE);
        Paint fill = new Paint();
        fill.setColor(Color.BLACK);
        if (receiptFrame) {
            strokeRect(ic, 0, 0, W, Hh, t, fill);
            Paint dash = new Paint();
            dash.setColor(Color.BLACK);
            dash.setStrokeWidth(t);
            int d = Math.max(2, t * 3);
            dash.setPathEffect(new DashPathEffect(new float[]{d, d}, 0));
            ic.drawLine(margin, ruleY + t / 2f, margin + bandW, ruleY + t / 2f, dash);
        } else {
            ic.drawRect(margin, ruleY, margin + bandW, ruleY + t, fill);
        }
        for (int k = 0; k < n; k++) {
            int x = margin + k * (photoW + gap);
            strokeRect(ic, x - t, band - t, photoW + t * 2, photoH + t * 2, t, fill);
        }
        int pad = Math.max(1, t * 2);
        drawLines(ic, new RectF(margin, 0, margin + half, ruleY), pad, font,
                new String[]{TITLE}, new int[]{scaled(28, scale, 6)});
        String[] lines = caption == null || caption.isEmpty() ? new String[]{date} : new String[]{caption, date};
        int[] sizes = lines.length == 1 ? new int[]{scaled(20, scale, 5)}
                : new int[]{scaled(24, scale, 6), scaled(20, scale, 5)};
        drawLines(ic, new RectF(margin + half, 0, margin + bandW, ruleY), pad, font, lines, sizes);

        ink.getPixels(px, 0, W, 0, 0, W, Hh);
        ink.recycle();
        for (int y = 0; y < Hh; y++) {
            for (int x = 0; x < W; x++) {
                int v = px[y * W + x];
                float l = 0.299f * Color.red(v) + 0.587f * Color.green(v) + 0.114f * Color.blue(v);
                if (l < 160) bits[x * Hh + (Hh - 1 - y)] = 1;
            }
        }
        return new Result(Hh, W, bits);
    }

    private static void strokeRect(Canvas c, int x, int y, int w, int h, int t, Paint p) {
        c.drawRect(x, y, x + w, y + t, p);
        c.drawRect(x, y + h - t, x + w, y + h, p);
        c.drawRect(x, y, x + t, y + h, p);
        c.drawRect(x + w - t, y, x + w, y + h, p);
    }

    /** textLayer.drawLines: 가운데 정렬, 넘치면 줄여 맞추고, 줄 간격은 첫 줄 크기의 20%. */
    private static void drawLines(Canvas c, RectF box, int pad, Typeface font, String[] lines, int[] want) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.BLACK);
        p.setTypeface(font);
        p.setTextAlign(Paint.Align.CENTER);
        float usable = box.width() - pad * 2;
        int gap = Math.max(1, Math.round(want[0] * 0.2f));
        int[] size = new int[lines.length];
        int total = gap * (lines.length - 1);
        for (int i = 0; i < lines.length; i++) {
            p.setTextSize(want[i]);
            float m = p.measureText(lines[i]);
            size[i] = m <= usable || m == 0 ? want[i] : Math.max(6, (int) Math.floor(want[i] * usable / m));
            total += size[i];
        }
        float cursor = box.top + (box.height() - total) / 2f;
        for (int i = 0; i < lines.length; i++) {
            p.setTextSize(size[i]);
            Paint.FontMetrics fm = p.getFontMetrics();
            float mid = cursor + size[i] / 2f;
            c.drawText(lines[i], box.centerX(), mid - (fm.ascent + fm.descent) / 2f, p);
            cursor += size[i] + gap;
        }
    }
}
