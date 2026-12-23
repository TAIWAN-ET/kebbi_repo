package com.taiwanet.kebbi.solo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 音樂節拍偵測（音樂編舞模式）。邊解碼邊餵 PCM，不用 FFT，A53 也很輕鬆。
 *
 * <p>起音強度 = 低／中／高三個頻帶能量的對數增量（10 ms 一格）→ 自相關找速度 → 動態規劃找拍點
 * （Ellis, "Beat Tracking by Dynamic Programming", 2007）。
 */
public final class BeatTracker {

    public static final int HOP_MS = 10;
    private static final float MIN_BPM = 70f, MAX_BPM = 180f;

    public static final class Result {
        public float bpm;
        /** 每一拍的時間（ms）。 */
        public int[] beats;
        /** 每一拍的響度 0~1（以整首歌的最大值正規化）。 */
        public float[] energy;
    }

    private final int hop;
    private final float lowA, midA;
    private float low, mid;
    private final float[] acc = new float[3], prev = {-20f, -20f, -20f};
    private int count;
    private final List<Float> onset = new ArrayList<>(), loud = new ArrayList<>();

    public BeatTracker(int sampleRate) {
        hop = sampleRate * HOP_MS / 1000;
        lowA = 1f - (float) Math.exp(-2 * Math.PI * 150 / sampleRate);
        midA = 1f - (float) Math.exp(-2 * Math.PI * 2000 / sampleRate);
    }

    /** 餵單聲道取樣（-1~1）。 */
    public void feed(float[] pcm, int length) {
        for (int i = 0; i < length; i++) {
            low += lowA * (pcm[i] - low);
            mid += midA * (pcm[i] - mid);
            float m = mid - low, h = pcm[i] - mid;
            acc[0] += low * low;
            acc[1] += m * m;
            acc[2] += h * h;
            if (++count == hop) {
                flush();
            }
        }
    }

    private void flush() {
        float flux = 0f, sum = 0f;
        for (int b = 0; b < 3; b++) {
            float e = acc[b] / hop, db = (float) Math.log(e + 1e-7f);
            flux += Math.max(0f, db - prev[b]) * (b == 0 ? 1.5f : 1f);
            prev[b] = Math.max(db, prev[b] - 0.25f);        // 慢慢衰減，殘響不會當成新的起音
            sum += e;
            acc[b] = 0f;
        }
        onset.add(flux);
        loud.add((float) Math.sqrt(sum));
        count = 0;
    }

    /** @return 找不到穩定節拍（太短或沒聲音）時為 null */
    public Result finish() {
        int n = onset.size();
        if (n < 400) {
            return null;
        }
        float[] o = normalize();
        if (o == null) {
            return null;
        }
        int lo = Math.round(60000f / MAX_BPM / HOP_MS), hi = Math.round(60000f / MIN_BPM / HOP_MS);
        float[] ac = new float[2 * hi + 2];
        for (int lag = lo / 2; lag < ac.length; lag++) {
            float s = 0f;
            for (int i = lag; i < n; i++) {
                s += o[i] * o[i - lag];
            }
            ac[lag] = s / (n - lag);
        }
        float best = -Float.MAX_VALUE;
        int period = 0;
        for (int lag = lo; lag <= hi; lag++) {
            // 兩倍週期也要對得上；偏好 115 BPM 附近（人習慣打拍子的速度）
            float two = Math.max(ac[2 * lag], Math.max(ac[2 * lag - 1], ac[2 * lag + 1]));
            double oct = Math.log(60000.0 / HOP_MS / lag / 115.0) / Math.log(2);
            float s = (ac[lag] + 0.5f * two) * (float) Math.exp(-0.5 * oct * oct / 0.49);
            if (s > best) {
                best = s;
                period = lag;
            }
        }
        if (best <= 0f) {
            return null;
        }
        int[] beats = beats(o, period);
        if (beats.length < 8) {
            return null;
        }
        Result r = new Result();
        r.bpm = 60000f * (beats.length - 1) / ((beats[beats.length - 1] - beats[0]) * HOP_MS);
        r.beats = new int[beats.length];
        r.energy = new float[beats.length];
        float max = 1e-6f;
        for (int i = 0; i < beats.length; i++) {
            int end = i + 1 < beats.length ? beats[i + 1] : Math.min(n, beats[i] + period);
            float s = 0f;
            for (int k = beats[i]; k < end; k++) {
                s += loud.get(k);
            }
            r.beats[i] = beats[i] * HOP_MS;
            r.energy[i] = s / Math.max(1, end - beats[i]);
            max = Math.max(max, r.energy[i]);
        }
        for (int i = 0; i < beats.length; i++) {
            r.energy[i] /= max;
        }
        return r;
    }

    /** 減去 ±0.5 秒的區域平均再除以標準差；整首都沒起伏時回傳 null。 */
    private float[] normalize() {
        int n = onset.size(), w = 50;
        float[] o = new float[n];
        float sum = 0f, sq = 0f;
        for (int i = 0; i < Math.min(n, w); i++) {
            sum += onset.get(i);
        }
        for (int i = 0; i < n; i++) {
            if (i + w < n) {
                sum += onset.get(i + w);
            }
            if (i - w - 1 >= 0) {
                sum -= onset.get(i - w - 1);
            }
            int c = Math.min(n - 1, i + w) - Math.max(0, i - w) + 1;
            o[i] = Math.max(0f, onset.get(i) - sum / c);
            sq += o[i] * o[i];
        }
        float sd = (float) Math.sqrt(sq / n);
        if (sd < 1e-3f) {
            return null;
        }
        for (int i = 0; i < n; i++) {
            o[i] /= sd;
        }
        return o;
    }

    private static int[] beats(float[] o, int period) {
        int n = o.length;
        float[] score = new float[n];
        int[] back = new int[n];
        for (int i = 0; i < n; i++) {
            float best = 0f;
            back[i] = -1;
            for (int j = Math.max(0, i - 2 * period); j <= i - period / 2; j++) {
                float d = (float) Math.log((i - j) / (float) period);
                float s = score[j] - 60f * d * d;
                if (s > best) {
                    best = s;
                    back[i] = j;
                }
            }
            score[i] = o[i] + best;
        }
        int end = n - 1;
        for (int i = Math.max(0, n - period); i < n; i++) {
            if (score[i] > score[end]) {
                end = i;
            }
        }
        List<Integer> list = new ArrayList<>();
        for (int i = end; i >= 0; i = back[i]) {
            list.add(i);
        }
        Collections.reverse(list);
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = list.get(i);
        }
        return out;
    }
}
