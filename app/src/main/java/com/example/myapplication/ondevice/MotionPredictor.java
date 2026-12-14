package com.example.myapplication.ondevice;

/**
 * 自然動作預測（FR-7）：用 alpha-beta 濾波估每個通道的速度，預測 horizonMs 之後的人體目標。
 *
 * <p>兩個用途：
 * <ol>
 *   <li><b>補償延遲</b>：互動模式下，從拍到畫面到馬達真的開始動，中間有「姿態推論時間 + 起動延遲
 *       （35~210 ms）」。往前預測這段時間，馬達比較不會永遠慢半拍。</li>
 *   <li><b>縮小搜尋範圍</b>：{@link #searchRadiusDeg} 給出「人在 horizon 內最多會跑多遠」，
 *       配對只掃這個範圍內的動作庫格子（{@link KeyPoseLibrary#armCandidates}）。
 *       上限由 {@link PlausibilityGate} 的人體角速度上限決定——超過的姿勢人做不到，不必比。</li>
 * </ol>
 *
 * <p>預測刻意保守：速度乘 {@link #damping}、外推最多 {@link #maxHorizonMs}，避免甩過頭。
 */
public final class MotionPredictor {

    /** alpha-beta 濾波係數。 */
    public float alpha = 0.6f, beta = 0.25f;
    /** 預測速度打折（0~1）。 */
    public float damping = 0.6f;
    /** 最長外推時間（ms）。 */
    public long maxHorizonMs = 250;
    /** 搜尋半徑下限（度）：就算人不動，也要容許姿態估計誤差與動作庫格距。 */
    public float baseRadiusDeg = 35f;

    // 通道：0 headPitch, 1 headYaw, 2..4 leftDir, 5 leftBend, 6..8 rightDir, 9 rightBend
    private static final int N = 10;
    private final float[] x = new float[N];
    private final float[] v = new float[N];
    private long lastMs;
    private boolean init;
    private final PlausibilityGate limits;

    public MotionPredictor(PlausibilityGate limits) {
        this.limits = limits;
    }

    public void reset() {
        init = false;
        java.util.Arrays.fill(v, 0f);
    }

    /** 輸入一個（已攔截的）觀測。無效的肢體不更新。 */
    public void update(HumanTarget t) {
        float[] z = pack(t);
        if (!init) {
            System.arraycopy(z, 0, x, 0, N);
            java.util.Arrays.fill(v, 0f);
            lastMs = t.timeMs;
            init = true;
            return;
        }
        float dt = Math.max(0.001f, (t.timeMs - lastMs) / 1000f);
        lastMs = t.timeMs;
        for (int i = 0; i < N; i++) {
            if (!channelValid(t, i)) {
                continue;
            }
            float pred = x[i] + v[i] * dt;
            float r = z[i] - pred;
            x[i] = pred + alpha * r;
            v[i] = v[i] + beta * r / dt;
        }
    }

    /** 預測 horizonMs 後的目標（以最後一個觀測為底，只改數值）。 */
    public HumanTarget predict(HumanTarget last, long horizonMs) {
        HumanTarget out = last.copy();
        if (!init) {
            return out;
        }
        float h = Math.min(horizonMs, maxHorizonMs) / 1000f * damping;
        float[] p = new float[N];
        for (int i = 0; i < N; i++) {
            p[i] = x[i] + v[i] * h;
        }
        unpack(p, out);
        out.timeMs = last.timeMs + horizonMs;
        return out;
    }

    /**
     * horizonMs 內上臂方向可能偏離目前預測多少度：估計速度 × 時間，再加基本半徑；
     * 不超過「人體上限 × 時間」（再遠的姿勢在物理上做不到）。
     */
    public float searchRadiusDeg(Limb limb, long horizonMs) {
        float h = horizonMs / 1000f;
        int o = limb == Limb.LEFT_ARM ? 2 : 6;
        float speed = (float) Math.toDegrees(Math.sqrt(v[o] * v[o] + v[o + 1] * v[o + 1] + v[o + 2] * v[o + 2]));
        float est = baseRadiusDeg + speed * h;
        float physical = baseRadiusDeg + limits.maxArmDirSpeed * h;
        return Math.min(est, physical);
    }

    private static boolean channelValid(HumanTarget t, int i) {
        if (i < 2) {
            return t.headValid;
        }
        return i < 6 ? t.leftValid : t.rightValid;
    }

    private static float[] pack(HumanTarget t) {
        return new float[]{t.headPitch, t.headYaw,
                t.leftDir[0], t.leftDir[1], t.leftDir[2], t.leftBend,
                t.rightDir[0], t.rightDir[1], t.rightDir[2], t.rightBend};
    }

    private static void unpack(float[] p, HumanTarget t) {
        t.headPitch = p[0];
        t.headYaw = p[1];
        t.leftDir[0] = p[2];
        t.leftDir[1] = p[3];
        t.leftDir[2] = p[4];
        ArmKinematics.normalize(t.leftDir);
        t.leftBend = Math.max(0f, p[5]);
        t.rightDir[0] = p[6];
        t.rightDir[1] = p[7];
        t.rightDir[2] = p[8];
        ArmKinematics.normalize(t.rightDir);
        t.rightBend = Math.max(0f, p[9]);
    }
}
