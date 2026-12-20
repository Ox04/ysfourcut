package com.example.booth;

/** Strip의 순수 계산(디더링·번짐·비트 묶기) 자체 점검. build.sh가 빌드 전에 돌린다. */
public final class StripCheck {
    public static void main(String[] a) {
        int w = 48, h = 48;
        for (int level : new int[]{64, 128, 192}) {
            int[] g = new int[w * h];
            java.util.Arrays.fill(g, level);
            byte[] bits = Strip.ditherWithBleed(g, w, h);
            float[] paper = Strip.simulateBleed(bits, w, h);
            double sum = 0;
            for (int y = 4; y < h - 4; y++) for (int x = 4; x < w - 4; x++) sum += paper[y * w + x];
            double mean = sum / ((w - 8) * (h - 8)), want = (255 - level) / 255.0;
            check(Math.abs(mean - want) < 0.06, "gray " + level + ": paper " + mean + " want " + want);
        }
        int[] white = new int[w * h], black = new int[w * h];
        java.util.Arrays.fill(white, 255);
        for (byte b : Strip.ditherWithBleed(white, w, h)) check(b == 0, "white stays white");
        for (byte b : Strip.ditherWithBleed(black, w, h)) check(b == 1, "black stays black");
        // 10dot 폭: 첫 dot과 마지막 dot만 검정 → msb-first, 남는 6비트는 0
        byte[] row = new byte[10];
        row[0] = 1;
        row[9] = 1;
        byte[] p = new Strip.Result(10, 1, row).packed();
        check(p.length == 2 && (p[0] & 0xFF) == 0x80 && (p[1] & 0xFF) == 0x40, "packing");
        System.out.println("StripCheck OK");
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
