package com.example.myapplication.ondevice;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 動作庫配對（FR-6、FR-9、FR-10）。
 *
 * <p>對每個肢體：在候選集合（{@link MotionPredictor} 剪枝後）中找成本最小的 {@link KeyPose}：
 * <pre>
 * 手臂成本 = 上臂方向夾角(°) + wBend·|彎肘差| + wTransition·轉換時間(ms)/100 + 換姿勢的遲滯 hysteresis
 * 頭成本   = |pitch 差| + |yaw 差|               + wTransition·轉換時間(ms)/100 + hysteresis
 * </pre>
 * 「轉換時間」用實測馬達模型算（{@link KeyPose#transitionMs}），所以同樣像的兩個姿勢，會選機器人來得及做到的那個。
 * 遲滯讓配對結果不會在兩個差不多的姿勢之間來回跳（穩定度，5.4 採用門檻）。
 *
 * <p>無把握（FR-9）：最小的「純相似度距離」超過 {@code maxArmDist}/{@code maxHeadDist}，或輸入無效 →
 * 這個肢體回傳 null＝保持目前姿勢，不送任何指令。
 *
 * <p>兩手互撞（NFR-11）：兩手各取前 K 名，挑總成本最小且 {@link CollisionGuard#pairSafe} 的組合。
 */
public final class MotionMatcher {

    public float wBend = 0.5f;
    public float wTransition = 2.0f;
    public float hysteresis = 6f;
    public float maxArmDist = 45f;
    public float maxHeadDist = 18f;
    /** 互撞檢查時每隻手保留幾名。 */
    public int topK = 6;
    /** 是否用預測半徑剪枝（關掉＝全部遍歷，用來對照效能，FR-7 / NFR-1）。 */
    public boolean prune = true;

    private final KeyPoseLibrary library;
    private final List<Integer> scratch = new ArrayList<>();

    /** 每個肢體目前（最後選定）的姿勢。 */
    private final KeyPose[] current = new KeyPose[3];

    public MotionMatcher(KeyPoseLibrary library) {
        this.library = library;
    }

    public KeyPoseLibrary library() {
        return library;
    }

    public void reset() {
        current[0] = current[1] = current[2] = null;
    }

    /** 目前選定的姿勢（null＝還沒選過，機器人在休息姿勢或手動位置）。 */
    public KeyPose current(Limb limb) {
        return current[limb.ordinal()];
    }

    /** 一次配對的結果。 */
    public static final class Result {
        /** 各肢體選到的姿勢；null＝保持（無把握或輸入無效）。 */
        public final KeyPose[] chosen = new KeyPose[3];
        /** 各肢體的相似度距離（不含轉換與遲滯）。 */
        public final float[] distance = new float[3];
        public final boolean[] confident = new boolean[3];
        /** 實際比較的候選數 / 動作庫總數。 */
        public int evaluated, librarySize;
        /** 兩手組合因碰撞被換掉。 */
        public boolean collisionAvoided;
        /** 決策耗時（ns）。 */
        public long elapsedNs;

        public String describe() {
            StringBuilder sb = new StringBuilder();
            for (Limb l : Limb.values()) {
                int i = l.ordinal();
                sb.append(l.name()).append('=')
                        .append(chosen[i] == null ? "HOLD" : chosen[i].id())
                        .append(String.format(Locale.US, "(d=%.0f) ", distance[i]));
            }
            sb.append(String.format(Locale.US, "eval=%d/%d %.3fms%s", evaluated, librarySize,
                    elapsedNs / 1e6, collisionAvoided ? " collision-avoided" : ""));
            return sb.toString();
        }
    }

    /**
     * 配對一個（已攔截、必要時已預測的）目標。
     *
     * @param target    人體目標
     * @param predictor 用來決定搜尋半徑；null 時全部遍歷
     * @param horizonMs 搜尋半徑對應的時間（通常＝取樣間隔）
     * @param moving    馬達是否正在動（影響轉換時間的起動延遲）
     */
    public Result match(HumanTarget target, MotionPredictor predictor, long horizonMs, boolean moving) {
        long t0 = System.nanoTime();
        Result r = new Result();
        r.librarySize = library.size();

        // 頭：動作庫只有 ~100 個，直接遍歷
        matchHead(target, moving, r);

        // 手臂：各取前 K 名
        List<Scored> left = matchArm(Limb.LEFT_ARM, target, predictor, horizonMs, moving, r);
        List<Scored> right = matchArm(Limb.RIGHT_ARM, target, predictor, horizonMs, moving, r);
        pickArmPair(left, right, r);

        for (Limb l : Limb.values()) {
            int i = l.ordinal();
            if (r.chosen[i] != null) {
                current[i] = r.chosen[i];
            }
        }
        r.elapsedNs = System.nanoTime() - t0;
        return r;
    }

    private void matchHead(HumanTarget t, boolean moving, Result r) {
        int i = Limb.HEAD.ordinal();
        if (!t.headValid) {
            r.distance[i] = Float.NaN;
            return;
        }
        KeyPose cur = current[i];
        float best = Float.MAX_VALUE, bestDist = Float.MAX_VALUE;
        KeyPose bestPose = null;
        for (KeyPose k : library.entries(Limb.HEAD)) {
            r.evaluated++;
            float dist = Math.abs(k.descriptor[0] - t.headPitch) + Math.abs(k.descriptor[1] - t.headYaw);
            float cost = dist + transitionCost(k, cur, moving);
            if (cost < best) {
                best = cost;
                bestDist = dist;
                bestPose = k;
            }
        }
        r.distance[i] = bestDist;
        r.confident[i] = bestDist <= maxHeadDist;
        r.chosen[i] = r.confident[i] ? bestPose : null;
    }

    private static final class Scored {
        final KeyPose pose;
        final float cost, dist;

        Scored(KeyPose pose, float cost, float dist) {
            this.pose = pose;
            this.cost = cost;
            this.dist = dist;
        }
    }

    private List<Scored> matchArm(Limb limb, HumanTarget t, MotionPredictor predictor, long horizonMs,
                                  boolean moving, Result r) {
        List<Scored> top = new ArrayList<>(topK + 1);
        int i = limb.ordinal();
        if (!t.valid(limb)) {
            r.distance[i] = Float.NaN;
            return top;
        }
        List<KeyPose> entries = library.entries(limb);
        float[] dir = t.dir(limb);
        float bend = t.bend(limb);
        KeyPose cur = current[i];

        List<Integer> cand = null;
        if (prune && predictor != null) {
            library.armCandidates(limb, dir, predictor.searchRadiusDeg(limb, horizonMs), scratch);
            cand = scratch;
            if (cand.isEmpty()) {
                cand = null;   // 剪過頭：退回全部遍歷
            }
        }
        int n = cand == null ? entries.size() : cand.size();
        for (int c = 0; c < n; c++) {
            KeyPose k = entries.get(cand == null ? c : cand.get(c));
            r.evaluated++;
            float dist = ArmKinematics.angleDeg(dir, k.descriptor) + wBend * Math.abs(k.descriptor[3] - bend);
            float cost = dist + transitionCost(k, cur, moving);
            insertTop(top, new Scored(k, cost, dist));
        }
        return top;
    }

    private void insertTop(List<Scored> top, Scored s) {
        int pos = top.size();
        while (pos > 0 && top.get(pos - 1).cost > s.cost) {
            pos--;
        }
        if (pos < topK) {
            top.add(pos, s);
            if (top.size() > topK) {
                top.remove(top.size() - 1);
            }
        }
    }

    private float transitionCost(KeyPose k, KeyPose cur, boolean moving) {
        if (cur == null) {
            return 0f;
        }
        if (k == cur) {
            return 0f;
        }
        return hysteresis + wTransition * k.transitionMs(cur.joints, moving) / 100f;
    }

    private void pickArmPair(List<Scored> left, List<Scored> right, Result r) {
        int li = Limb.LEFT_ARM.ordinal(), ri = Limb.RIGHT_ARM.ordinal();
        Scored bl = left.isEmpty() ? null : left.get(0);
        Scored br = right.isEmpty() ? null : right.get(0);
        float[] lj = bl != null ? bl.pose.joints : current[li] != null ? current[li].joints : null;
        float[] rj = br != null ? br.pose.joints : current[ri] != null ? current[ri].joints : null;
        if (!CollisionGuard.pairSafe(lj, rj)) {
            r.collisionAvoided = true;
            float best = Float.MAX_VALUE;
            Scored sl = null, sr = null;
            for (Scored a : left.isEmpty() ? java.util.Collections.<Scored>singletonList(null) : left) {
                for (Scored b : right.isEmpty() ? java.util.Collections.<Scored>singletonList(null) : right) {
                    float[] aj = a != null ? a.pose.joints : lj;
                    float[] bj = b != null ? b.pose.joints : rj;
                    if (!CollisionGuard.pairSafe(aj, bj)) {
                        continue;
                    }
                    float c = (a != null ? a.cost : 0f) + (b != null ? b.cost : 0f);
                    if (c < best) {
                        best = c;
                        sl = a;
                        sr = b;
                    }
                }
            }
            bl = sl;
            br = sr;
            if (bl == null && br == null) {
                // 前 K 名都會撞：兩手都保持，不送指令（FR-9）
                r.distance[li] = r.distance[ri] = Float.NaN;
                return;
            }
        }
        fill(bl, li, maxArmDist, r);
        fill(br, ri, maxArmDist, r);
    }

    private static void fill(Scored s, int i, float maxDist, Result r) {
        if (s == null) {
            if (Float.isNaN(r.distance[i]) || r.distance[i] == 0f) {
                r.distance[i] = Float.NaN;
            }
            return;
        }
        r.distance[i] = s.dist;
        r.confident[i] = s.dist <= maxDist;
        r.chosen[i] = r.confident[i] ? s.pose : null;
    }
}
