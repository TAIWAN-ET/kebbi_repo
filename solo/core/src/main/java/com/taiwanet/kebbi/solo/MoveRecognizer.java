package com.taiwanet.kebbi.solo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 動作辨識：在觀察到的姿態序列裡找出動作庫的舞步（哪一支、從何時到何時、多快）。
 *
 * <p>比對方式：把每支舞步以不同速度播放，和同長度的影片片段比「手臂投影方向」。
 * 分數 = 1 − 誤差 ÷ 舞步本身的變化量，所以站著不動不會被誤認成幅度很小的舞步。
 */
public final class MoveRecognizer {

    /** 低於這個分數不算辨識成功（1 = 完全相同）。 */
    public static final float MIN_SCORE = 0.6f;
    private static final int STEP_MS = 100;
    private static final float MIN_BEAT_S = 0.35f, MAX_BEAT_S = 1.05f, TEMPO_RATIO = 1.12f;
    /** 手臂幾乎不動的舞步（點頭、搖頭）不在這裡辨識，由頭部角度直接跟。 */
    private static final float MIN_VARIANCE = 0.045f;

    private final Library lib;

    public MoveRecognizer(Library lib) {
        this.lib = lib;
    }

    /** @param obs 等間隔 100 ms 的觀察 */
    public List<Timeline.Action> find(List<Observation> obs) {
        List<Timeline.Action> hits = new ArrayList<>();
        for (Library.Move move : lib.moves) {
            for (float beat = MIN_BEAT_S; beat <= MAX_BEAT_S; beat *= TEMPO_RATIO) {
                int n = Math.round(move.beats * beat * 1000f / STEP_MS) + 1;
                if (n < 8 || n > obs.size() || 60f / beat > move.maxBpm * 1.3f) {
                    continue;
                }
                float[][] pattern = pattern(move, n);
                float variance = variance(pattern);
                if (variance < MIN_VARIANCE) {
                    continue;
                }
                for (int at = 0; at + n <= obs.size(); at++) {
                    float s = score(pattern, variance, obs, at);
                    if (s >= MIN_SCORE) {
                        hits.add(new Timeline.Action(at * STEP_MS, (at + n - 1) * STEP_MS, move.id, s));
                    }
                }
            }
        }
        // 分數高、時間長的優先，彼此不重疊
        Collections.sort(hits, new Comparator<Timeline.Action>() {
            @Override
            public int compare(Timeline.Action a, Timeline.Action b) {
                return Float.compare(value(b), value(a));
            }
        });
        List<Timeline.Action> out = new ArrayList<>();
        for (Timeline.Action h : hits) {
            boolean free = true;
            for (Timeline.Action o : out) {
                free &= h.toMs <= o.fromMs || h.fromMs >= o.toMs;
            }
            if (free) {
                out.add(h);
            }
        }
        Collections.sort(out, new Comparator<Timeline.Action>() {
            @Override
            public int compare(Timeline.Action a, Timeline.Action b) {
                return Integer.compare(a.fromMs, b.fromMs);
            }
        });
        return out;
    }

    private static float value(Timeline.Action a) {
        return a.score * (float) Math.sqrt(a.toMs - a.fromMs);
    }

    /** 舞步在 n 個取樣點的手臂投影：[取樣][左 4 個、右 4 個]。 */
    private float[][] pattern(Library.Move move, int n) {
        float[][] out = new float[n][8];
        float[] q = new float[Motors.COUNT + 1], d = new float[6];
        Body.ArmPoints tmp = new Body.ArmPoints();
        for (int i = 0; i < n; i++) {
            move.sample(move.beats * i / (n - 1), q);
            for (int side = 0; side < 2; side++) {
                lib.body.directions(side, Motors.armOf(q, side), tmp, d);
                out[i][side * 4] = d[0];
                out[i][side * 4 + 1] = d[1];
                out[i][side * 4 + 2] = d[3];
                out[i][side * 4 + 3] = d[4];
            }
        }
        return out;
    }

    private static float variance(float[][] p) {
        float total = 0f;
        for (int k = 0; k < 8; k++) {
            float mean = 0f;
            for (float[] row : p) {
                mean += row[k] / p.length;
            }
            for (float[] row : p) {
                total += (row[k] - mean) * (row[k] - mean) / p.length;
            }
        }
        return total;
    }

    private static float score(float[][] p, float variance, List<Observation> obs, int at) {
        float err = 0f, limit = (1f - MIN_SCORE) * variance * p.length;
        int missing = 0;
        for (int i = 0; i < p.length; i++) {
            Observation o = obs.get(at + i);
            for (int side = 0; side < 2; side++) {
                if (!o.armOk[side] || !o.foreOk[side]) {
                    missing++;
                    err += variance / 2f;           // 看不到的手不加分
                    continue;
                }
                for (int k = 0; k < 4; k++) {
                    float d = p[i][side * 4 + k] - o.arm[side][k];
                    err += d * d;
                }
            }
            if (err > limit || missing > p.length / 4) {
                return 0f;                          // 早退：不可能及格
            }
        }
        return 1f - err / (variance * p.length);
    }
}
