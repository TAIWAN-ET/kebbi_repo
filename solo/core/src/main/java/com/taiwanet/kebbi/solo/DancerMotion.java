package com.taiwanet.kebbi.solo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 從單鏡頭的 17 個關鍵點估計舞者「身體轉向」與「往鏡頭走近或退後」，給底盤規劃用（FR-14）。
 *
 * <p>轉向的大小：肩膀在畫面上的寬度 ÷ 軀幹長，和這個人正對鏡頭時的比例相比，acos 得到偏了幾度。
 * 轉向的方向：鼻子偏向肩膀中點的哪一邊（頭通常跟著身體轉）；鼻子在中間時看兩耳哪邊比較看得到；都看不出來就沿用上一幀。
 * 背對鏡頭時（左右肩對調）方向看不出來，沿用之前的方向。
 *
 * <p>走近／退後：身體在畫面上變大多少（軀幹長與「肩寬 ÷ 正面比例」取大，彎腰或側身時各自會變短，取大比較穩）。
 * 不知道鏡頭焦距與實際距離，所以只給相對值；影片換鏡頭（畫面大小突然跳）時重新對齊，不當成移動。
 *
 * <p>左右平移（舞者橫著走）Kebbi 的兩輪底盤做不到，不估計。
 */
public final class DancerMotion {

    /** 每幀的估計值；看不到時是 NaN。 */
    public static final class Track {
        public final long[] tMs;
        /** 舞者轉向（°），正 = 轉向舞者自己的左邊。 */
        public final float[] yaw;
        /** 相對開頭的大小變化：0.2 = 大了 20%（走近），負 = 退後。 */
        public final float[] approach;
        /** 正面時的肩寬 ÷ 軀幹長。 */
        public float frontRatio;
        /** 偵測到的換鏡頭次數、因為不可信而丟掉的幀數。 */
        public int cuts, unreliable;

        Track(int n) {
            tMs = new long[n];
            yaw = new float[n];
            approach = new float[n];
        }
    }

    static final float DEFAULT_RATIO = 0.72f;
    /** 一幀內大小變超過這個倍數、或位置跳超過一個軀幹長，就當成換鏡頭。 */
    private static final float CUT_SCALE = 1.3f, CUT_SHIFT = 1.0f;
    private static final float NOSE_SIGN = 0.03f, EAR_SIGN = 0.25f, NOISE_FLOOR = 15f, SMOOTH_MS = 200f;
    /** 前後各 5 幀裡，肩寬比例每幀變化的中位數超過正面比例的 15% → 關鍵點在亂跳。 */
    private static final int JITTER_FRAMES = 5;
    private static final float MAX_JITTER = 0.15f;
    private static final long MIN_SHOT_MS = 2000, MIN_RUN_MS = 500;

    private DancerMotion() {
    }

    public static Track estimate(List<PoseFrame> raw) {
        // 不用 PoseCleaner：換鏡頭的跳變要保持在一幀之內才認得出來；比例另外平滑
        List<PoseFrame> frames = raw;
        int n = frames.size();
        Track out = new Track(n);
        float[] ratio = new float[n], scale = new float[n], mid = new float[n], nose = new float[n];
        List<Float> ratios = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            PoseFrame f = frames.get(i);
            out.tMs[i] = f.tMs;
            ratio[i] = scale[i] = mid[i] = nose[i] = Float.NaN;
            if (!ok(f, PoseFrame.L_SHOULDER) || !ok(f, PoseFrame.R_SHOULDER) || !ok(f, PoseFrame.L_HIP) || !ok(f, PoseFrame.R_HIP)) {
                continue;
            }
            float torso = torso(f);
            if (torso < 1f) {
                continue;
            }
            float dx = f.x[PoseFrame.L_SHOULDER] - f.x[PoseFrame.R_SHOULDER];
            ratio[i] = dx / torso;              // 帶正負：正 = 面向鏡頭
            scale[i] = torso;
            mid[i] = (f.x[PoseFrame.L_SHOULDER] + f.x[PoseFrame.R_SHOULDER]) / 2f;
            nose[i] = ok(f, PoseFrame.NOSE) ? (f.x[PoseFrame.NOSE] - mid[i]) / torso : Float.NaN;
        }
        // 比例與鼻子偏移先在時間上平滑（acos 在 1 附近會把雜訊放大成單邊的偏差）
        float[] sr = smooth(out.tMs, ratio), sn = smooth(out.tMs, nose);
        for (int i = 0; i < n; i++) {
            if (!Float.isNaN(sr[i])) {
                ratios.add(Math.abs(sr[i]));
            }
        }
        float r0 = DEFAULT_RATIO;
        if (ratios.size() >= 10) {
            float[] a = new float[ratios.size()];
            for (int i = 0; i < a.length; i++) {
                a[i] = ratios.get(i);
            }
            Arrays.sort(a);
            r0 = BaseSpec.clamp(a[(int) (a.length * 0.75f)], 0.5f, 0.95f);
        }
        out.frontRatio = r0;

        float sign = 1f, facing = 0f, ref = Float.NaN, prevScale = Float.NaN, prevMid = Float.NaN, prevApproach = 0f;
        List<Float> first = new ArrayList<>();
        List<Integer> cutAt = new ArrayList<>();
        long firstUntil = Long.MIN_VALUE;
        for (int i = 0; i < n; i++) {
            out.yaw[i] = out.approach[i] = Float.NaN;
            if (Float.isNaN(ratio[i])) {
                continue;
            }
            PoseFrame f = frames.get(i);
            float r = Float.isNaN(sr[i]) ? ratio[i] : sr[i], size = Math.max(scale[i], Math.abs(ratio[i]) * scale[i] / r0);
            if (facing == 0f || Math.abs(r) > 0.35f * r0) {
                facing = r >= 0f ? 1f : -1f;
            }
            // 轉向的方向
            float cue = Float.isNaN(sn[i]) ? 0f : sn[i] * facing;
            float ears = f.score[PoseFrame.R_EAR] - f.score[PoseFrame.L_EAR];
            if (facing > 0f && Math.abs(cue) > NOSE_SIGN) {
                sign = Math.signum(cue);
            } else if (facing > 0f && Math.abs(ears) > EAR_SIGN) {
                sign = Math.signum(ears);
            }
            float a = (float) Math.toDegrees(Math.acos(Math.min(1f, Math.abs(r) / r0)));
            // 正面附近 acos 對雜訊很敏感（比例差 2% 就是 11°），扣掉雜訊底：√(a² − F²)
            a = a < NOISE_FLOOR ? 0f : (float) Math.sqrt(a * a - NOISE_FLOOR * NOISE_FLOOR);
            out.yaw[i] = facing > 0f ? sign * a : sign * (180f - a);

            // 走近／退後
            boolean cut = !Float.isNaN(prevScale) && (size > prevScale * CUT_SCALE || size * CUT_SCALE < prevScale
                    || Math.abs(mid[i] - prevMid) > CUT_SHIFT * prevScale);
            if (cut) {
                out.cuts++;
                cutAt.add(i);
                ref = size / (1f + prevApproach);
            }
            if (Float.isNaN(ref)) {
                if (firstUntil == Long.MIN_VALUE) {
                    firstUntil = f.tMs + 1000;
                }
                first.add(size);
                if (f.tMs >= firstUntil || i == n - 1) {
                    ref = median(first);
                }
            }
            if (!Float.isNaN(ref)) {
                prevApproach = out.approach[i] = size / ref - 1f;
            }
            prevScale = size;
            prevMid = mid[i];
        }
        dropUnreliable(out, ratio, r0, cutAt);
        // 開頭一秒拿來定基準，那段先當成沒有移動
        for (int i = 0; i < n && Float.isNaN(out.approach[i]); i++) {
            if (!Float.isNaN(out.yaw[i])) {
                out.approach[i] = 0f;
            }
        }
        return out;
    }

    /**
     * 不可信的估計改成 NaN（底盤就維持原狀）：
     * 肩寬比例一幀一幀亂跳的地方（關鍵點在抖，例如衣服蓋住肩膀），以及兩次換鏡頭之間不到 2 秒的片段。
     */
    private static void dropUnreliable(Track out, float[] ratio, float r0, List<Integer> cutAt) {
        int n = ratio.length;
        float[] jump = new float[n];
        for (int i = 0; i < n; i++) {
            jump[i] = Float.NaN;
            if (i > 0 && !Float.isNaN(ratio[i]) && !Float.isNaN(ratio[i - 1])) {
                jump[i] = Math.abs(ratio[i] - ratio[i - 1]) / r0;
            }
        }
        boolean[] bad = new boolean[n];
        for (int i = 0; i < n; i++) {
            List<Float> near = new ArrayList<>();
            for (int k = Math.max(0, i - JITTER_FRAMES); k <= Math.min(n - 1, i + JITTER_FRAMES); k++) {
                if (!Float.isNaN(jump[k])) {
                    near.add(jump[k]);
                }
            }
            bad[i] = near.size() >= 3 && median(near) > MAX_JITTER;
        }
        List<Integer> edges = new ArrayList<>();
        edges.add(0);
        edges.addAll(cutAt);
        edges.add(n);
        for (int e = 0; e + 1 < edges.size(); e++) {
            int a = edges.get(e), b = edges.get(e + 1);
            if (b - 1 >= a && out.tMs[b - 1] - out.tMs[a] < MIN_SHOT_MS && edges.size() > 2) {
                for (int i = a; i < b; i++) {
                    bad[i] = true;
                }
            }
        }
        for (int i = 0; i < n; i++) {
            if (bad[i]) {
                out.yaw[i] = out.approach[i] = Float.NaN;
            }
        }
        // 剩下零星幾幀（不到 0.5 秒）的估計也不信
        for (int i = 0; i < n; ) {
            int j = i;
            while (j < n && !Float.isNaN(out.yaw[j])) {
                j++;
            }
            if (j > i && out.tMs[j - 1] - out.tMs[i] < MIN_RUN_MS) {
                for (int k = i; k < j; k++) {
                    out.yaw[k] = out.approach[k] = Float.NaN;
                    bad[k] = true;
                }
            }
            i = j + 1;
        }
        for (boolean x : bad) {
            out.unreliable += x ? 1 : 0;
        }
    }

    /** 忽略 NaN 的高斯平滑（σ = 200 ms）。 */
    private static float[] smooth(long[] t, float[] v) {
        float[] out = new float[v.length];
        for (int i = 0; i < v.length; i++) {
            float sum = 0f, w = 0f;
            for (int k = Math.max(0, i - 6); k <= Math.min(v.length - 1, i + 6); k++) {
                if (!Float.isNaN(v[k])) {
                    float d = (t[k] - t[i]) / SMOOTH_MS, g = (float) Math.exp(-0.5f * d * d);
                    sum += g * v[k];
                    w += g;
                }
            }
            out[i] = Float.isNaN(v[i]) || w == 0f ? Float.NaN : sum / w;
        }
        return out;
    }

    static float torso(PoseFrame f) {
        float mx = (f.x[PoseFrame.L_SHOULDER] + f.x[PoseFrame.R_SHOULDER] - f.x[PoseFrame.L_HIP] - f.x[PoseFrame.R_HIP]) / 2f;
        float my = (f.y[PoseFrame.L_SHOULDER] + f.y[PoseFrame.R_SHOULDER] - f.y[PoseFrame.L_HIP] - f.y[PoseFrame.R_HIP]) / 2f;
        return (float) Math.hypot(mx, my);
    }

    static boolean ok(PoseFrame f, int k) {
        return f.score[k] >= PoseCleaner.MIN_SCORE;
    }

    private static float median(List<Float> v) {
        float[] a = new float[v.size()];
        for (int i = 0; i < a.length; i++) {
            a[i] = v.get(i);
        }
        Arrays.sort(a);
        return a[a.length / 2];
    }
}
