package com.taiwanet.kebbi.solo;

import java.nio.ByteBuffer;

/**
 * 解碼器或相機給的 YUV 4:2:0 畫面。只對模型需要的像素取樣並轉成 RGB，
 * 不先把整張 1080p 轉成 Bitmap（那是舊流程在 Kebbi CPU 上的大宗開銷）。
 *
 * <p>座標一律是「轉正之後」的像素座標。
 */
public final class YuvFrame {

    /** 轉正後的寬高。 */
    public final int width, height;
    private final ByteBuffer y, u, v;
    private final int yRow, yStep, uvRow, uvStep, left, top, rawW, rawH, rotation;

    /**
     * @param left,top 有效畫面在緩衝區中的左上角（MediaCodec 的 crop）
     * @param rotation 要順時針轉幾度才是正的：0、90、180、270
     */
    public YuvFrame(ByteBuffer y, int yRow, int yStep, ByteBuffer u, ByteBuffer v, int uvRow, int uvStep,
                    int left, int top, int rawW, int rawH, int rotation) {
        this.y = y;
        this.u = u;
        this.v = v;
        this.yRow = yRow;
        this.yStep = yStep;
        this.uvRow = uvRow;
        this.uvStep = uvStep;
        this.left = left;
        this.top = top;
        this.rawW = rawW;
        this.rawH = rawH;
        this.rotation = ((rotation % 360) + 360) % 360;
        boolean swap = this.rotation % 180 != 0;
        width = swap ? rawH : rawW;
        height = swap ? rawW : rawH;
    }

    /** 以 (cx, cy) 為中心、邊長 side 的正方形 → size×size 的 ARGB；超出畫面補黑。 */
    public void sample(float cx, float cy, float side, int size, int[] argb) {
        float step = side / size, x0 = cx - side / 2f + step / 2f, y0 = cy - side / 2f + step / 2f;
        int half = step >= 2f ? Math.round(step / 4f) : 0;      // 縮小超過一半時亮度取 4 點平均，減少鋸齒
        int base = y.position(), baseU = u.position(), baseV = v.position();
        for (int row = 0, i = 0; row < size; row++) {
            int py = (int) Math.floor(y0 + row * step);
            for (int col = 0; col < size; col++, i++) {
                int px = (int) Math.floor(x0 + col * step);
                if (px < 0 || py < 0 || px >= width || py >= height) {
                    argb[i] = 0xFF000000;
                    continue;
                }
                int rx, ry;
                switch (rotation) {
                    case 90:
                        rx = py;
                        ry = rawH - 1 - px;
                        break;
                    case 180:
                        rx = rawW - 1 - px;
                        ry = rawH - 1 - py;
                        break;
                    case 270:
                        rx = rawW - 1 - py;
                        ry = px;
                        break;
                    default:
                        rx = px;
                        ry = py;
                }
                int luma;
                if (half > 0 && rx >= half && ry >= half && rx + half < rawW && ry + half < rawH) {
                    luma = (luma(base, rx - half, ry - half) + luma(base, rx + half, ry - half)
                            + luma(base, rx - half, ry + half) + luma(base, rx + half, ry + half) + 2) >> 2;
                } else {
                    luma = luma(base, rx, ry);
                }
                int c = ((ry + top) >> 1) * uvRow + ((rx + left) >> 1) * uvStep;
                int cu = (u.get(baseU + c) & 255) - 128, cv = (v.get(baseV + c) & 255) - 128;
                int l = 1192 * Math.max(0, luma - 16);          // BT.601 有限範圍
                argb[i] = 0xFF000000 | clip(l + 1634 * cv) << 16 | clip(l - 833 * cv - 400 * cu) << 8
                        | clip(l + 2066 * cu);
            }
        }
    }

    private int luma(int base, int rx, int ry) {
        return y.get(base + (ry + top) * yRow + (rx + left) * yStep) & 255;
    }

    private static int clip(int v) {
        return v <= 0 ? 0 : v >= 261120 ? 255 : v >> 10;
    }
}
