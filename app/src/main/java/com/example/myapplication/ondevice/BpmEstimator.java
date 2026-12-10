package com.example.myapplication.ondevice;

/**
 * BPM 偵測（FR-13）：對「起音強度」序列做自相關，取 60~180 BPM 中最強的週期。
 *
 * <p>輸入可以是：
 * <ul>
 *   <li>影片音軌的音量包絡（100 Hz，{@code AudioEnvelopeExtractor}）— 首選，準確；</li>
 *   <li>沒有音軌時退回動作能量（各關節變化量總和，取樣率＝抽幀頻率 5 Hz）— 只能粗估，
 *       5 Hz 的 Nyquist 上限是 150 BPM，而且舞者常常半拍/兩拍才動一次。</li>
 * </ul>
 * 自相關乘上以 {@link #PRIOR_BPM} 為中心的對數高斯先驗（常見做法，避免選到半速/倍速）。
 */
public final class BpmEstimator {

    public static final float MIN_BPM = 60f, MAX_BPM = 180f;
    public static final float PRIOR_BPM = 110f;
    private static final float PRIOR_OCTAVE_WIDTH = 1.0f;

    /** 偵測結果。 */
    public static final class Result {
        public final float bpm;
        /** 0~1，自相關峰值相對 lag 0 的比例。 */
        public final float confidence;
        public final String source;

        public Result(float bpm, float confidence, String source) {
            this.bpm = bpm;
            this.confidence = confidence;
            this.source = source;
        }
    }

    private BpmEstimator() {
    }

    /**
     * @param envelope 音量或動作能量序列
     * @param rateHz   序列取樣率
     * @param source   標記用（"audio" / "motion"）
     * @return 偵測結果；資料太短時 bpm = NaN
     */
    public static Result estimate(float[] envelope, float rateHz, String source) {
        if (envelope == null || envelope.length < rateHz * 4) {
            return new Result(Float.NaN, 0f, source);
        }
        // Step1：起音強度＝正向差分（只看「變大」）
        int n = envelope.length;
        float[] onset = new float[n];
        float mean = 0f;
        for (int i = 1; i < n; i++) {
            onset[i] = Math.max(0f, envelope[i] - envelope[i - 1]);
            mean += onset[i];
        }
        mean /= n;
        for (int i = 0; i < n; i++) {
            onset[i] -= mean;
        }
        // Step2：自相關，lag 範圍對應 MAX_BPM..MIN_BPM
        int minLag = Math.max(1, (int) Math.floor(rateHz * 60f / MAX_BPM));
        int maxLag = Math.min(n - 1, (int) Math.ceil(rateHz * 60f / MIN_BPM));
        double r0 = 0;
        for (int i = 0; i < n; i++) {
            r0 += onset[i] * onset[i];
        }
        if (r0 <= 0 || maxLag <= minLag) {
            return new Result(Float.NaN, 0f, source);
        }
        double[] ac = new double[maxLag + 2];
        for (int lag = minLag; lag <= Math.min(maxLag + 1, n - 1); lag++) {
            double s = 0;
            for (int i = lag; i < n; i++) {
                s += onset[i] * onset[i - lag];
            }
            ac[lag] = s / r0;
        }
        int best = -1;
        double bestScore = -Double.MAX_VALUE;
        for (int lag = minLag; lag <= maxLag; lag++) {
            double bpm = 60.0 * rateHz / lag;
            double oct = Math.log(bpm / PRIOR_BPM) / Math.log(2);
            double w = Math.exp(-0.5 * oct * oct / (PRIOR_OCTAVE_WIDTH * PRIOR_OCTAVE_WIDTH));
            double score = ac[lag] * w;
            if (score > bestScore) {
                bestScore = score;
                best = lag;
            }
        }
        // Step3：拋物線內插得到小數 lag（低取樣率時很重要）
        double lag = best;
        if (best > minLag && best < maxLag) {
            double a = ac[best - 1], b = ac[best], c = ac[best + 1];
            double den = a - 2 * b + c;
            if (Math.abs(den) > 1e-12) {
                lag = best + 0.5 * (a - c) / den;
            }
        }
        float bpm = (float) (60.0 * rateHz / lag);
        return new Result(bpm, (float) Math.max(0, Math.min(1, ac[best])), source);
    }

    /**
     * 舞蹈模式放慢倍率（FR-13）：讓 (BPM × 倍率) 落在目標上限內，且不低於 minRate。
     *
     * @return 播放倍率（≤ 1；1＝原速）
     */
    public static float rateForTarget(float bpm, float targetMaxBpm, float minRate) {
        if (Float.isNaN(bpm) || bpm <= targetMaxBpm) {
            return 1f;
        }
        return Math.max(minRate, targetMaxBpm / bpm);
    }
}
