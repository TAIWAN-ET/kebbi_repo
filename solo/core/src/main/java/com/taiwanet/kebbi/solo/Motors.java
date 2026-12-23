package com.taiwanet.kebbi.solo;

/**
 * 10 顆馬達的實測反應模型：限位、起動延遲、「指令速度 → 實際轉速」、最後的趨近時間常數。
 *
 * <p>數值由 solo/library/fit_motors.py 從實機量測擬合，模型說明見該檔開頭。
 *
 * <p>整個 solo 專案的角度都放在長度 11 的陣列，索引 = 馬達編號 1~10（和 ctlMotor 相同），索引 0 不用。
 */
public final class Motors {

    public static final int COUNT = 10;
    public static final int HEAD_PITCH = 1, HEAD_YAW = 2;
    public static final int LEFT = 0, RIGHT = 1;
    /** 手臂關節順序固定為 [肩Z, 肩Y, 肩X, 肘]。 */
    public static final int[][] ARM = {{7, 8, 9, 10}, {3, 4, 5, 6}};
    /** 距離上一個指令多久以內算「正在動」，延遲用 movingDelayMs。 */
    public static final int MOVING_WINDOW_MS = 400;

    /** 單顆馬達的規格。 */
    public static final class Spec {
        public final String name;
        public final float min, max, minCmd, maxCmd;
        public final int delayMs, movingDelayMs;
        /** 離目標剩「轉速 × tauMs」以內時改成指數趨近（實測最後幾度會慢慢靠上去）；0 = 等速到底。 */
        public final int tauMs;
        /** 每列 {指令 °/s, 實際 °/s}，遞增。 */
        private final float[][] table;

        public Spec(String name, float min, float max, float minCmd, float maxCmd,
                    int delayMs, int movingDelayMs, int tauMs, float[][] table) {
            this.name = name;
            this.min = min;
            this.max = max;
            this.minCmd = minCmd;
            this.maxCmd = maxCmd;
            this.delayMs = delayMs;
            this.movingDelayMs = movingDelayMs;
            this.tauMs = tauMs;
            this.table = table;
        }

        public float clamp(float deg) {
            return Math.max(min, Math.min(max, deg));
        }

        /** 指令速度 → 實際轉速。 */
        public float actual(float cmd) {
            float[][] t = table;
            if (cmd <= t[0][0]) {
                return cmd * t[0][1] / t[0][0];
            }
            for (int i = 1; i < t.length; i++) {
                if (cmd <= t[i][0]) {
                    float f = (cmd - t[i - 1][0]) / (t[i][0] - t[i - 1][0]);
                    return t[i - 1][1] + f * (t[i][1] - t[i - 1][1]);
                }
            }
            return t[t.length - 1][1];
        }

        /** 想要的實際轉速 → 要下的指令速度；超過能力時回傳上限。 */
        public float command(float wanted) {
            if (wanted >= actual(maxCmd)) {
                return maxCmd;
            }
            float lo = 0f, hi = maxCmd;
            for (int i = 0; i < 20; i++) {
                float mid = (lo + hi) / 2f;
                if (actual(mid) < wanted) {
                    lo = mid;
                } else {
                    hi = mid;
                }
            }
            return Math.max(minCmd, hi);
        }

        public float maxActual() {
            return actual(maxCmd);
        }

        public int delay(boolean moving) {
            return moving ? movingDelayMs : delayMs;
        }
    }

    private final Spec[] specs;

    public Motors(Spec[] specs) {
        this.specs = specs;
    }

    public Spec get(int motor) {
        return specs[motor];
    }

    public void clamp(float[] q) {
        for (int m = 1; m <= COUNT; m++) {
            q[m] = specs[m].clamp(q[m]);
        }
    }

    public static float[] armOf(float[] q, int side) {
        int[] ids = ARM[side];
        return new float[]{q[ids[0]], q[ids[1]], q[ids[2]], q[ids[3]]};
    }

    public static void setArm(float[] q, int side, float[] joints) {
        for (int i = 0; i < 4; i++) {
            q[ARM[side][i]] = joints[i];
        }
    }
}
