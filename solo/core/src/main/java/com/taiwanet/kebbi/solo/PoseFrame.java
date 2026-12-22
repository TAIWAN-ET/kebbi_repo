package com.taiwanet.kebbi.solo;

/** 一幀人體姿態：MoveNet 的 17 個關鍵點（影像像素座標，y 朝下）。 */
public final class PoseFrame {

    public static final int COUNT = 17;
    public static final int NOSE = 0, L_EYE = 1, R_EYE = 2, L_EAR = 3, R_EAR = 4,
            L_SHOULDER = 5, R_SHOULDER = 6, L_ELBOW = 7, R_ELBOW = 8, L_WRIST = 9, R_WRIST = 10,
            L_HIP = 11, R_HIP = 12;

    public final long tMs;
    public final float[] x = new float[COUNT], y = new float[COUNT], score = new float[COUNT];

    public PoseFrame(long tMs) {
        this.tMs = tMs;
    }

    public PoseFrame copy() {
        PoseFrame f = new PoseFrame(tMs);
        System.arraycopy(x, 0, f.x, 0, COUNT);
        System.arraycopy(y, 0, f.y, 0, COUNT);
        System.arraycopy(score, 0, f.score, 0, COUNT);
        return f;
    }
}
