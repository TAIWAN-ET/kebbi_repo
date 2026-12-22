package com.taiwanet.kebbi.solo;

/** 一張畫面，來源可以是解碼器、相機或照片。座標一律是轉正之後的像素座標。 */
public abstract class Frame {

    public final int width, height;

    protected Frame(int width, int height) {
        this.width = width;
        this.height = height;
    }

    /** 以 (cx, cy) 為中心、邊長 side 的正方形 → size×size 的 ARGB；超出畫面補黑。 */
    public abstract void sample(float cx, float cy, float side, int size, int[] argb);
}
