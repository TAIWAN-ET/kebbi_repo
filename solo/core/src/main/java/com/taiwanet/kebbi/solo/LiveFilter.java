package com.taiwanet.kebbi.solo;

/**
 * 即時關鍵點濾波：擋掉單幀跳點；smooth 時再加 One Euro filter（慢動作時多平滑、快動作時少延遲）。
 *
 * <p>互動模式預設不平滑關鍵點，平滑只在 {@link LivePlanner} 的關節角度做一層，少一層延遲。
 * Casiez et al., "1€ Filter", CHI 2012。
 */
final class LiveFilter {

    private static final float MIN_CUTOFF = 2.5f, BETA = 6f, D_CUTOFF = 1.5f;
    /** 一幀內移動超過肩寬的這個倍數就先不信，下一幀還在那裡才接受。 */
    private static final float JUMP = 1.2f;

    private final float[] x = new float[PoseFrame.COUNT], y = new float[PoseFrame.COUNT];
    private final float[] vx = new float[PoseFrame.COUNT], vy = new float[PoseFrame.COUNT];
    private final boolean[] has = new boolean[PoseFrame.COUNT], suspect = new boolean[PoseFrame.COUNT];
    private final boolean smooth;
    private long last = -1;

    LiveFilter(boolean smooth) {
        this.smooth = smooth;
    }

    PoseFrame apply(PoseFrame in) {
        PoseFrame out = in.copy();
        float dt = last < 0 ? 0.1f : Math.max(0.02f, Math.min(0.5f, (in.tMs - last) / 1000f));
        last = in.tMs;
        float size = Math.max(20f, (float) Math.hypot(
                in.x[PoseFrame.L_SHOULDER] - in.x[PoseFrame.R_SHOULDER],
                in.y[PoseFrame.L_SHOULDER] - in.y[PoseFrame.R_SHOULDER]));
        for (int k = 0; k < PoseFrame.COUNT; k++) {
            if (in.score[k] < PoseCleaner.MIN_SCORE) {
                has[k] = false;
                continue;
            }
            if (!has[k]) {
                reset(k, in);
                continue;
            }
            float d = (float) Math.hypot(in.x[k] - x[k], in.y[k] - y[k]);
            if (d > JUMP * size && !suspect[k]) {
                suspect[k] = true;
                out.x[k] = x[k];
                out.y[k] = y[k];
                continue;
            }
            if (suspect[k]) {
                suspect[k] = false;
                if (d > JUMP * size) {
                    reset(k, in);
                    continue;
                }
            }
            if (!smooth) {
                x[k] = in.x[k];
                y[k] = in.y[k];
                continue;
            }
            float ad = alpha(D_CUTOFF, dt);
            vx[k] += ad * ((in.x[k] - x[k]) / dt - vx[k]);
            vy[k] += ad * ((in.y[k] - y[k]) / dt - vy[k]);
            float a = alpha(MIN_CUTOFF + BETA * (float) Math.hypot(vx[k], vy[k]) / size, dt);
            x[k] += a * (in.x[k] - x[k]);
            y[k] += a * (in.y[k] - y[k]);
            out.x[k] = x[k];
            out.y[k] = y[k];
        }
        return out;
    }

    private void reset(int k, PoseFrame in) {
        has[k] = true;
        suspect[k] = false;
        x[k] = in.x[k];
        y[k] = in.y[k];
        vx[k] = vy[k] = 0f;
    }

    private static float alpha(float cutoff, float dt) {
        float r = (float) (2 * Math.PI * cutoff * dt);
        return r / (r + 1f);
    }
}
