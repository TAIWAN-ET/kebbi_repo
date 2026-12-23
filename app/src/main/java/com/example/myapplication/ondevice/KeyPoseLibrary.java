package com.example.myapplication.ondevice;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 分肢體的姿勢動作庫（FR-3、FR-4）＋ 方向索引（FR-7 剪枝用）。
 *
 * <p>建庫：在<b>實測限位內</b>（{@link KebbiHardware#libMinDeg}）以固定步距掃過每顆馬達，
 * 用 {@link CollisionGuard#armSafe} 排除會撞的姿勢，再把「看起來一樣」的姿勢合併
 * （上臂方向差 &lt; {@link #DEDUP_DEG} 且彎肘相同時，留離休息姿勢最近的那個）。
 * 建庫在 App 啟動時做一次（純數學，PC 上約數毫秒），不需要存檔，也不占 Kebbi 的 10 GB。
 *
 * <p>索引：手臂條目依上臂方向的（仰角, 方位角）放進 15°×30° 的格子；查詢時只掃
 * 「預測方向 ± 半徑」涵蓋的格子，而不是整個庫。
 *
 * <p>犧牲（FR-11）：姿勢解析度＝格子步距（手臂 20°、頭 6°/~4°），比逐幀映射粗；
 * 換來的是每個姿勢都保證在限位內、不會撞、而且轉換時間可預先算。
 */
public final class KeyPoseLibrary {

    /** 手臂掃描步距（度）。 */
    public static final float ARM_STEP_Y = 20f, ARM_STEP_X = 15f, ARM_STEP_Z = 25f, ARM_STEP_ELBOW = 20f;
    /** 頭掃描點數。 */
    public static final int HEAD_YAW_STEPS = 11, HEAD_PITCH_STEPS = 9;
    /** 視為重複的上臂方向差（度）。 */
    public static final float DEDUP_DEG = 4f;

    private static final float ELEV_BIN_DEG = 15f;
    private static final float AZIM_BIN_DEG = 30f;
    private static final int ELEV_BINS = 12;   // -90..90
    private static final int AZIM_BINS = 12;   // -180..180

    private final List<KeyPose> head;
    private final List<KeyPose> leftArm;
    private final List<KeyPose> rightArm;
    /** [limb 0/1 for arms][elev][azim] → 條目索引。 */
    private final int[][][][] armIndex = new int[2][][][];

    private KeyPoseLibrary(List<KeyPose> head, List<KeyPose> leftArm, List<KeyPose> rightArm) {
        this.head = Collections.unmodifiableList(head);
        this.leftArm = Collections.unmodifiableList(leftArm);
        this.rightArm = Collections.unmodifiableList(rightArm);
        armIndex[0] = buildIndex(leftArm);
        armIndex[1] = buildIndex(rightArm);
    }

    /** 建立預設動作庫。 */
    public static KeyPoseLibrary buildDefault() {
        return new KeyPoseLibrary(buildHead(), buildArm(Limb.LEFT_ARM), buildArm(Limb.RIGHT_ARM));
    }

    public List<KeyPose> entries(Limb limb) {
        switch (limb) {
            case HEAD:
                return head;
            case LEFT_ARM:
                return leftArm;
            default:
                return rightArm;
        }
    }

    public int size() {
        return head.size() + leftArm.size() + rightArm.size();
    }

    // ------------------------------------------------------------------
    // 建庫
    // ------------------------------------------------------------------

    private static List<KeyPose> buildHead() {
        int pitchMotor = Limb.HEAD.motors[Limb.HEAD_PITCH];
        int yawMotor = Limb.HEAD.motors[Limb.HEAD_YAW];
        float pLo = KebbiHardware.libMinDeg(pitchMotor), pHi = KebbiHardware.libMaxDeg(pitchMotor);
        float yLo = KebbiHardware.libMinDeg(yawMotor) + 1f, yHi = KebbiHardware.libMaxDeg(yawMotor) - 1f;
        List<KeyPose> out = new ArrayList<>();
        for (int pi = 0; pi < HEAD_PITCH_STEPS; pi++) {
            float p = pLo + (pHi - pLo) * pi / (HEAD_PITCH_STEPS - 1);
            for (int yi = 0; yi < HEAD_YAW_STEPS; yi++) {
                float y = yLo + (yHi - yLo) * yi / (HEAD_YAW_STEPS - 1);
                out.add(new KeyPose(out.size(), Limb.HEAD, new float[]{p, y}, new float[]{p, y}));
            }
        }
        return out;
    }

    private static List<KeyPose> buildArm(Limb limb) {
        int mz = limb.motors[Limb.ARM_Z], my = limb.motors[Limb.ARM_Y];
        int mx = limb.motors[Limb.ARM_X], me = limb.motors[Limb.ARM_ELBOW];
        List<float[]> zs = steps(KebbiHardware.libMinDeg(mz), KebbiHardware.libMaxDeg(mz), ARM_STEP_Z, 0f);
        // 肩 Y 只掃到 -180（垂直向上）；-200 只是多轉過頭，方向和 -160 重複
        List<float[]> ys = steps(Math.max(-180f, KebbiHardware.libMinDeg(my)), KebbiHardware.libMaxDeg(my) - 2f,
                ARM_STEP_Y, 0f);
        List<float[]> xs = steps(KebbiHardware.libMinDeg(mx), KebbiHardware.libMaxDeg(mx) - 1f, ARM_STEP_X,
                KebbiHardware.libMinDeg(mx));
        List<float[]> es = steps(KebbiHardware.libMinDeg(me), KebbiHardware.libMaxDeg(me), ARM_STEP_ELBOW, 0f);

        List<KeyPose> out = new ArrayList<>();
        float[] dir = new float[3];
        for (float[] z : zs) {
            for (float[] y : ys) {
                for (float[] x : xs) {
                    for (float[] e : es) {
                        float[] j = {z[0], y[0], x[0], e[0]};
                        if (!CollisionGuard.armSafe(j)) {
                            continue;
                        }
                        ArmKinematics.upperArmDir(j[0], j[1], j[2], dir);
                        float[] d = {dir[0], dir[1], dir[2], -j[3]};
                        int dup = findDuplicate(out, d);
                        if (dup < 0) {
                            out.add(new KeyPose(out.size(), limb, j, d));
                        } else if (effort(j) < effort(out.get(dup).joints)) {
                            out.set(dup, new KeyPose(dup, limb, j, d));
                        }
                    }
                }
            }
        }
        return out;
    }

    /** 從 lo 到 hi，含 anchor（通常是 0＝休息角）的等距點。 */
    private static List<float[]> steps(float lo, float hi, float step, float anchor) {
        List<float[]> v = new ArrayList<>();
        float start = anchor - (float) Math.floor((anchor - lo) / step) * step;
        for (float a = start; a <= hi + 1e-3f; a += step) {
            v.add(new float[]{a});
        }
        if (v.isEmpty() || v.get(v.size() - 1)[0] < hi - step * 0.5f) {
            v.add(new float[]{hi});
        }
        return v;
    }

    private static int findDuplicate(List<KeyPose> list, float[] d) {
        float cosLimit = (float) Math.cos(Math.toRadians(DEDUP_DEG));
        for (int i = 0; i < list.size(); i++) {
            float[] o = list.get(i).descriptor;
            if (Math.abs(o[3] - d[3]) > 1f) {
                continue;
            }
            if (o[0] * d[0] + o[1] * d[1] + o[2] * d[2] >= cosLimit) {
                return i;
            }
        }
        return -1;
    }

    /** 離休息姿勢（全 0）多遠：同樣方向時選轉動最少的解。 */
    private static float effort(float[] j) {
        float s = 0f;
        for (float a : j) {
            s += Math.abs(a);
        }
        return s;
    }

    // ------------------------------------------------------------------
    // 方向索引
    // ------------------------------------------------------------------

    private static int[][][] buildIndex(List<KeyPose> arm) {
        List<List<Integer>> bins = new ArrayList<>();
        for (int i = 0; i < ELEV_BINS * AZIM_BINS; i++) {
            bins.add(new ArrayList<Integer>());
        }
        for (KeyPose k : arm) {
            bins.get(binOf(k.descriptor)).add(k.index);
        }
        int[][][] idx = new int[ELEV_BINS][AZIM_BINS][];
        for (int e = 0; e < ELEV_BINS; e++) {
            for (int a = 0; a < AZIM_BINS; a++) {
                List<Integer> b = bins.get(e * AZIM_BINS + a);
                idx[e][a] = new int[b.size()];
                for (int i = 0; i < b.size(); i++) {
                    idx[e][a][i] = b.get(i);
                }
            }
        }
        return idx;
    }

    private static float elevDeg(float[] d) {
        return (float) Math.toDegrees(Math.asin(Math.max(-1f, Math.min(1f, d[2]))));
    }

    private static float azimDeg(float[] d) {
        return (float) Math.toDegrees(Math.atan2(d[1], d[0]));
    }

    private static int elevBin(float elev) {
        return Math.max(0, Math.min(ELEV_BINS - 1, (int) Math.floor((elev + 90f) / ELEV_BIN_DEG)));
    }

    private static int azimBin(float azim) {
        int b = (int) Math.floor((azim + 180f) / AZIM_BIN_DEG);
        return ((b % AZIM_BINS) + AZIM_BINS) % AZIM_BINS;
    }

    private static int binOf(float[] d) {
        return elevBin(elevDeg(d)) * AZIM_BINS + azimBin(azimDeg(d));
    }

    /**
     * 找出上臂方向離 dir 不超過 radiusDeg 的候選（可能多回傳一些邊界外的，配對時會再算真正距離）。
     *
     * @param out 結果條目索引（會先清空）
     */
    public void armCandidates(Limb limb, float[] dir, float radiusDeg, List<Integer> out) {
        out.clear();
        int[][][] idx = armIndex[limb == Limb.LEFT_ARM ? 0 : 1];
        float elev = elevDeg(dir);
        int e0 = elevBin(elev - radiusDeg), e1 = elevBin(elev + radiusDeg);
        float azim = azimDeg(dir);
        // 與 dir 夾角 ≤ r 的點，方位角差最多 asin(sin r / cos e)；dir 離極點不到 r 時整圈都要掃
        float absElev = Math.abs(elev);
        float azRadius;
        if (absElev + radiusDeg >= 89f) {
            azRadius = 180f;
        } else {
            double s = Math.sin(Math.toRadians(radiusDeg)) / Math.cos(Math.toRadians(absElev));
            azRadius = s >= 1.0 ? 180f : (float) Math.toDegrees(Math.asin(s)) + 1f;
        }
        for (int e = e0; e <= e1; e++) {
            if (azRadius >= 180f - AZIM_BIN_DEG) {
                for (int a = 0; a < AZIM_BINS; a++) {
                    addAll(idx[e][a], out);
                }
            } else {
                int a0 = (int) Math.floor((azim - azRadius + 180f) / AZIM_BIN_DEG);
                int a1 = (int) Math.floor((azim + azRadius + 180f) / AZIM_BIN_DEG);
                for (int a = a0; a <= a1; a++) {
                    addAll(idx[e][((a % AZIM_BINS) + AZIM_BINS) % AZIM_BINS], out);
                }
            }
        }
    }

    private static void addAll(int[] src, List<Integer> out) {
        for (int i : src) {
            out.add(i);
        }
    }

    public String describe() {
        return String.format(Locale.US, "KeyPoseLibrary: head=%d leftArm=%d rightArm=%d (total %d)",
                head.size(), leftArm.size(), rightArm.size(), size());
    }
}
