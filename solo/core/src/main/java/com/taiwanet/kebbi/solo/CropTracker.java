package com.taiwanet.kebbi.solo;

/**
 * 依上一幀的關鍵點決定這一幀要裁哪一塊給模型：人在畫面中越大，MoveNet 越準，也不用另外跑人體偵測器。
 *
 * <p>裁切區是正方形，可以超出畫面（超出的部分補黑）。
 */
public final class CropTracker {

    private static final float MIN_SCORE = 0.3f, PADDING = 1.6f, MIN_SIDE = 160f;

    private final float width, height;
    public float cx, cy, side;

    public CropTracker(int width, int height) {
        this.width = width;
        this.height = height;
        reset();
    }

    public void reset() {
        cx = width / 2f;
        cy = height / 2f;
        side = Math.max(width, height);
    }

    /** 用這一幀的結果決定下一幀的裁切；沒看到人就回到整張畫面。 */
    public void update(PoseFrame f) {
        int seen = 0, torso = 0;
        float x0 = Float.MAX_VALUE, y0 = Float.MAX_VALUE, x1 = -Float.MAX_VALUE, y1 = -Float.MAX_VALUE;
        for (int k = 0; k < PoseFrame.COUNT; k++) {
            if (f.score[k] <= MIN_SCORE) {
                continue;
            }
            seen++;
            if (k == PoseFrame.L_SHOULDER || k == PoseFrame.R_SHOULDER || k == PoseFrame.L_HIP || k == PoseFrame.R_HIP) {
                torso++;
            }
            x0 = Math.min(x0, f.x[k]);
            x1 = Math.max(x1, f.x[k]);
            y0 = Math.min(y0, f.y[k]);
            y1 = Math.max(y1, f.y[k]);
        }
        reset();
        if (torso >= 2 && seen >= 6) {
            cx = (x0 + x1) / 2f;
            cy = (y0 + y1) / 2f;
            side = Math.min(side, Math.max(MIN_SIDE, PADDING * Math.max(x1 - x0, y1 - y0)));
        }
    }
}
