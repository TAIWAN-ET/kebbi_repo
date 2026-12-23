package com.taiwanet.kebbi.solo;

import java.util.List;

/**
 * 姿勢庫配對：在畫面平面上比較「人的上臂／前臂」和「Kebbi 的上臂／前臂」，找出看起來最像的馬達角度。
 *
 * <p>離線（舞蹈模式）用 Viterbi 選整段最順的路徑：同樣的畫面投影常對應好幾組馬達角度，
 * 逐幀各選最像的會讓手臂在幾組解之間跳來跳去。互動模式沒有未來資訊，用 {@link #nearest}。
 */
public final class PoseMatcher {

    private static final int CANDIDATES = 24;
    private static final float FORE_WEIGHT = 0.8f;
    /** 轉換成本：以最快轉速也來不及的部分重罰，來得及的部分輕罰（少動比多動好）。 */
    private static final float LATE_COST = 0.6f, MOVE_COST = 0.06f;

    private final Library lib;
    private final Body.ArmPoints tmp = new Body.ArmPoints();
    private final float[] dir = new float[6];

    public PoseMatcher(Library lib) {
        this.lib = lib;
    }

    /** 某組上臂／前臂方向和觀察到的手臂有多不像（0 = 一樣，單位約為 |方向差|²）。 */
    static float distance(float[] d, float[] arm, boolean foreOk) {
        float a = d[0] - arm[0], b = d[1] - arm[1];
        float cost = a * a + b * b;
        if (foreOk) {
            a = d[3] - arm[2];
            b = d[4] - arm[3];
            cost += FORE_WEIGHT * (a * a + b * b);
        }
        // 投影看不出手在身體前面還是後面；人跳舞時多半在前面
        return cost + 0.15f * Math.max(0f, -d[2] - 0.25f);
    }

    /** 兩個姿勢之間的轉換成本；dt 為可用時間（秒）。 */
    private float transition(int side, float[] a, float[] b, float dt) {
        float slowest = 0f, total = 0f;
        for (int i = 0; i < 4; i++) {
            float t = Math.abs(a[i] - b[i]) / lib.motors.get(Motors.ARM[side][i]).maxActual();
            slowest = Math.max(slowest, t);
            total += t;
        }
        float late = Math.max(0f, slowest / dt - 1f);
        return LATE_COST * Math.min(late, 3f) + MOVE_COST * total;
    }

    /**
     * 一段連續看得到手臂的觀察 → 每幀的關節角度。
     *
     * @param obs  from（含）到 to（不含）的每一幀 armOk[side] 都要成立
     * @param rate 播放倍速；放慢時馬達有更多時間，能選到更像但更遠的姿勢
     */
    public float[][] track(List<Observation> obs, int side, int from, int to, float rate) {
        int n = to - from, p = lib.armPoses.size();
        int[][] cand = new int[n][];
        float[][] cost = new float[n][];
        int[][] back = new int[n][];
        for (int t = 0; t < n; t++) {
            Observation o = obs.get(from + t);
            float[] emission = new float[p];
            for (int i = 0; i < p; i++) {
                emission[i] = distance(lib.armPoses.get(i).dir, o.arm[side], o.foreOk[side]);
            }
            cand[t] = smallest(emission, CANDIDATES);
            cost[t] = new float[CANDIDATES];
            back[t] = new int[CANDIDATES];
            float dt = t == 0 ? 1f : Math.max(0.03f, (o.tMs - obs.get(from + t - 1).tMs) / 1000f / rate);
            for (int c = 0; c < CANDIDATES; c++) {
                float[] j = lib.armPoses.get(cand[t][c]).joints;
                float best = 0f;
                if (t > 0) {
                    best = Float.MAX_VALUE;
                    for (int q = 0; q < CANDIDATES; q++) {
                        float v = cost[t - 1][q] + transition(side, lib.armPoses.get(cand[t - 1][q]).joints, j, dt);
                        if (v < best) {
                            best = v;
                            back[t][c] = q;
                        }
                    }
                }
                cost[t][c] = best + emission[cand[t][c]];
            }
        }
        int c = 0;
        for (int i = 1; i < CANDIDATES; i++) {
            if (cost[n - 1][i] < cost[n - 1][c]) {
                c = i;
            }
        }
        float[][] out = new float[n][];
        for (int t = n - 1; t >= 0; t--) {
            Observation o = obs.get(from + t);
            out[t] = refine(side, lib.armPoses.get(cand[t][c]).joints, o.arm[side], o.foreOk[side]);
            c = back[t][c];
        }
        return out;
    }

    /**
     * 單幀配對：最像、而且離目前姿勢 current 近的。
     *
     * <p>不罰「一幀內來不及」：互動時本來就是一路追著人走，罰了反而會停在原地不動。
     */
    public float[] nearest(Observation o, int side, float[] current) {
        float best = Float.MAX_VALUE;
        float[] pick = current;
        for (Library.ArmPose p : lib.armPoses) {
            float d = distance(p.dir, o.arm[side], o.foreOk[side]);
            if (d < best) {
                d += transition(side, current, p.joints, 10f);
                if (d < best) {
                    best = d;
                    pick = p.joints;
                }
            }
        }
        return refine(side, pick, o.arm[side], o.foreOk[side]);
    }

    /** 姿勢庫是 15~25° 的格點；在格點附近微調，補回格點間的誤差。 */
    private float[] refine(int side, float[] start, float[] arm, boolean foreOk) {
        float[] j = start.clone();
        float best = refineCost(side, j, start, arm, foreOk);
        for (float step = 8f; step >= 2f; step /= 2f) {
            for (int round = 0; round < 2; round++) {
                for (int i = 0; i < 4; i++) {
                    Motors.Spec m = lib.motors.get(Motors.ARM[side][i]);
                    float keep = j[i], pick = keep;
                    for (int s = -1; s <= 1; s += 2) {
                        j[i] = m.clamp(keep + s * step);
                        float c = refineCost(side, j, start, arm, foreOk);
                        if (c < best) {
                            best = c;
                            pick = j[i];
                        }
                    }
                    j[i] = pick;
                }
            }
        }
        return j;
    }

    private float refineCost(int side, float[] j, float[] start, float[] arm, boolean foreOk) {
        lib.body.directions(side, j, tmp, dir);
        float away = 0f;
        for (int i = 0; i < 4; i++) {
            away += (j[i] - start[i]) * (j[i] - start[i]);
        }
        return distance(dir, arm, foreOk) + 4e-5f * away;
    }

    private static int[] smallest(float[] v, int k) {
        int[] idx = new int[k];
        int n = 0;
        for (int i = 0; i < v.length; i++) {
            if (n == k && v[i] >= v[idx[k - 1]]) {
                continue;
            }
            int j = n < k ? n++ : k - 1;
            while (j > 0 && v[idx[j - 1]] > v[i]) {
                idx[j] = idx[j - 1];
                j--;
            }
            idx[j] = i;
        }
        return idx;
    }
}
