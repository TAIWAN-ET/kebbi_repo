package com.taiwanet.kebbi.solo;

/**
 * 從 17 個關鍵點取出「和體型、鏡頭遠近無關」的動作描述。
 *
 * <p>手臂：上臂與前臂在畫面上的投影向量 ÷ 該段實際長度 → (外, 上)，長度 0~1；
 * 長度不到 1 代表那一段朝鏡頭方向伸（被縮短）。配對時直接和 Kebbi 手臂投影比較，不需要估 3D。
 * 「外」以舞者自己的身體為準，所以面向或背對鏡頭都成立。
 */
public final class Observation {

    public final long tMs;
    /** [左/右][上臂外, 上臂上, 前臂外, 前臂上]。 */
    public final float[][] arm = new float[2][4];
    public final boolean[] armOk = new boolean[2], foreOk = new boolean[2];
    /** 頭的角度（度），正負號與馬達相同：上下 正 = 低頭，左右 正 = 轉向自己的左邊。 */
    public float headPitch, headYaw;
    public boolean headOk;

    Observation(long tMs) {
        this.tMs = tMs;
    }

    /** 左右對調（互動模式：Kebbi 像鏡子一樣面對人）。 */
    public Observation mirrored() {
        Observation o = new Observation(tMs);
        for (int s = 0; s < 2; s++) {
            System.arraycopy(arm[s], 0, o.arm[1 - s], 0, 4);
            o.armOk[1 - s] = armOk[s];
            o.foreOk[1 - s] = foreOk[s];
        }
        o.headPitch = headPitch;
        o.headYaw = -headYaw;
        o.headOk = headOk;
        return o;
    }

    /** 把關鍵點轉成 {@link Observation}；保留體型與正背面的狀態，要依時間順序餵。 */
    public static final class Builder {
        /** 上臂、前臂長度 ÷ 軀幹長（肩中點到髖中點）的人體平均值；肩寬 ÷ 軀幹長約 0.72。 */
        private static final float UPPER = 0.58f, FORE = 0.50f, SHOULDER_TO_TORSO = 1.4f;
        /** 投影長度到 88% 就視為完全攤平：關鍵點誤差造成的些微縮短，不要解讀成手往前伸。 */
        private static final float FLAT = 0.88f;
        /** 鼻子突出量 ÷ 半個耳距。 */
        private static final float NOSE_OUT = 1.25f;
        private static final float MIN = PoseCleaner.MIN_SCORE;

        private float scale;            // 軀幹長（像素）的平滑值
        private float facing;           // +1 面向鏡頭（左肩在畫面右側），-1 背對
        private float pitchBias = Float.NaN;
        private final float[] upperRatio = {UPPER, UPPER}, foreRatio = {FORE, FORE};

        public Observation next(PoseFrame f) {
            Observation o = new Observation(f.tMs);
            boolean shoulders = ok(f, PoseFrame.L_SHOULDER) && ok(f, PoseFrame.R_SHOULDER);
            if (shoulders) {
                updateScale(f);
            }
            if (scale > 0f && facing != 0f) {
                arm(f, o, Motors.LEFT, PoseFrame.L_SHOULDER, PoseFrame.L_ELBOW, PoseFrame.L_WRIST);
                arm(f, o, Motors.RIGHT, PoseFrame.R_SHOULDER, PoseFrame.R_ELBOW, PoseFrame.R_WRIST);
            }
            head(f, o);
            return o;
        }

        private void updateScale(PoseFrame f) {
            float dx = f.x[PoseFrame.L_SHOULDER] - f.x[PoseFrame.R_SHOULDER];
            float width = (float) Math.hypot(dx, f.y[PoseFrame.L_SHOULDER] - f.y[PoseFrame.R_SHOULDER]);
            float s = width * SHOULDER_TO_TORSO;                 // 側身時肩寬會縮，所以和軀幹長取大
            if (ok(f, PoseFrame.L_HIP) && ok(f, PoseFrame.R_HIP)) {
                float mx = (f.x[PoseFrame.L_SHOULDER] + f.x[PoseFrame.R_SHOULDER] - f.x[PoseFrame.L_HIP] - f.x[PoseFrame.R_HIP]) / 2f;
                float my = (f.y[PoseFrame.L_SHOULDER] + f.y[PoseFrame.R_SHOULDER] - f.y[PoseFrame.L_HIP] - f.y[PoseFrame.R_HIP]) / 2f;
                s = Math.max(s, (float) Math.hypot(mx, my));
            }
            scale = scale == 0f ? s : scale + 0.25f * (s - scale);
            // 側身時左右肩幾乎重疊，方向不可信，維持原本的判斷
            if (facing == 0f || Math.abs(dx) > 0.25f * scale) {
                facing = dx >= 0f ? 1f : -1f;
            }
        }

        private void arm(PoseFrame f, Observation o, int side, int sh, int el, int wr) {
            if (!ok(f, sh) || !ok(f, el)) {
                return;
            }
            float outward = side == Motors.LEFT ? facing : -facing;
            segment(f, sh, el, outward, upperRatio, side, o.arm[side], 0);
            o.armOk[side] = true;
            if (ok(f, wr)) {
                segment(f, el, wr, outward, foreRatio, side, o.arm[side], 2);
                o.foreOk[side] = true;
            }
        }

        private void segment(PoseFrame f, int a, int b, float outward, float[] ratio, int side, float[] out, int i) {
            float dx = (f.x[b] - f.x[a]) * outward / scale, dy = (f.y[a] - f.y[b]) / scale;
            float len = (float) Math.hypot(dx, dy);
            // 看到比平均更長的手臂就更新體型（上限 1.35 倍，避免誤判的點把比例拉壞）
            float avg = i == 0 ? UPPER : FORE;
            ratio[side] = Math.max(ratio[side], Math.min(len, avg * 1.35f));
            float full = Math.max(len, ratio[side] * FLAT);
            out[i] = dx / full;
            out[i + 1] = dy / full;
        }

        private void head(PoseFrame f, Observation o) {
            boolean ears = ok(f, PoseFrame.L_EAR) && ok(f, PoseFrame.R_EAR);
            boolean eyes = ok(f, PoseFrame.L_EYE) && ok(f, PoseFrame.R_EYE);
            if (!ok(f, PoseFrame.NOSE) || (!ears && !eyes)) {
                return;
            }
            int l = ears ? PoseFrame.L_EAR : PoseFrame.L_EYE, r = ears ? PoseFrame.R_EAR : PoseFrame.R_EYE;
            float half = (f.x[l] - f.x[r]) / 2f;
            if (half <= 0f) {
                return;                 // 背對鏡頭或判斷錯誤
            }
            // 眼距約為耳距的 0.45，鼻子相對兩眼的突出量也較小
            float noseOut = ears ? NOSE_OUT : 0.9f;
            float dx = (f.x[PoseFrame.NOSE] - (f.x[l] + f.x[r]) / 2f) / noseOut;
            o.headYaw = (float) Math.toDegrees(Math.atan2(dx, half));
            float size = (float) Math.hypot(dx, half) * noseOut;
            float dy = f.y[PoseFrame.NOSE] - (f.y[l] + f.y[r]) / 2f;
            float raw = (float) Math.toDegrees(Math.atan2(dy, size));
            // 每個人、每個鏡頭高度的「平視」都不同，用緩慢平均當零點
            pitchBias = Float.isNaN(pitchBias) ? raw : pitchBias + 0.02f * (raw - pitchBias);
            o.headPitch = raw - pitchBias;
            o.headOk = true;
        }

        /** 離線模式先看完整段影片，把「平視」零點設成中位數。 */
        void setPitchBias(float bias) {
            pitchBias = bias;
        }

        private static boolean ok(PoseFrame f, int k) {
            return f.score[k] >= MIN;
        }
    }
}
