package com.taiwanet.kebbi.solo;

/** 已經是 RGB 的畫面（照片測試用）。 */
public final class RgbFrame extends Frame {

    private final int[] argb;

    /** @param argb 逐列排列，長度至少 width × height */
    public RgbFrame(int[] argb, int width, int height) {
        super(width, height);
        this.argb = argb;
    }

    @Override
    public void sample(float cx, float cy, float side, int size, int[] out) {
        float step = side / size, x0 = cx - side / 2f, y0 = cy - side / 2f;
        int n = Math.max(1, Math.min(4, Math.round(step)));     // 縮小時每個輸出像素取 n×n 點平均，減少鋸齒
        for (int row = 0, i = 0; row < size; row++) {
            for (int col = 0; col < size; col++, i++) {
                int r = 0, g = 0, b = 0;
                for (int k = 0; k < n * n; k++) {
                    int px = (int) Math.floor(x0 + (col + (k % n + 0.5f) / n) * step);
                    int py = (int) Math.floor(y0 + (row + (k / n + 0.5f) / n) * step);
                    if (px >= 0 && py >= 0 && px < width && py < height) {
                        int p = argb[py * width + px];
                        r += p >> 16 & 255;
                        g += p >> 8 & 255;
                        b += p & 255;
                    }
                }
                out[i] = 0xFF000000 | r / (n * n) << 16 | g / (n * n) << 8 | b / (n * n);
            }
        }
    }
}
