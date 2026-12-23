package com.taiwanet.kebbi.solo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 動作辨識：在觀察到的姿態序列裡找出動作庫的舞步（哪一支、從何時到何時、每一刻跳到第幾拍）。
 *
 * <p>比對方式：子序列 DTW。每支舞步取幾個基準速度做成樣板，樣板可以從影片任何一刻開始對，
 * 對的時候允許局部忽快忽慢，但整段長度只能和基準速度差 {@link #SPEED_TOLERANCE} 倍以內；
 * 相鄰的基準速度彼此重疊，所以涵蓋每拍 {@link #MIN_BEAT_S}～{@link #MAX_BEAT_S} 秒之間的任何速度。
 *
 * <p>特徵是上臂、前臂在畫面上的<b>角度</b>與投影長度。角度容許固定偏差 {@link #MAX_OFFSET_DEG} 度以內
 * （人的手常舉得比 Kebbi 高一點或低一點），超過的部分才算誤差。投影太短（朝鏡頭伸）時角度不可信，只比長度。
 *
 * <p>分數 = 1 − √(平均誤差 ÷ 舞步本身的起伏)，站著不動 ≈ 0，完全一樣 = 1；
 * 所以站著不動不會被誤認成幅度很小的舞步。只看得到一隻手時用那隻手比，
 * 但舞步主要在動的那隻手看得到的時間要夠（{@link #MIN_COVERAGE}）。
 */
public final class MoveRecognizer {

    /**
     * 低於這個分數不算辨識成功。合成資料的 ROC（{@code MoveBench}）上 0.34 起就符合「精確率 ≥ 90%、
     * 每分鐘誤判 ≤ 1 次」，合成資料比真人乾淨，所以先取 0.50 留餘裕；有真人影片後要重定，見 docs/move-recognition.md。
     */
    public static final float MIN_SCORE = 0.50f;
    /** 一次對上的整段長度可以比基準速度快或慢多少倍。 */
    public static final float SPEED_TOLERANCE = 1.2f;
    /** 角度的固定偏差容許量（度）。 */
    public static final float MAX_OFFSET_DEG = 20f;
    /** 舞步主要在動的手，看得到的時間比例至少要這麼多。 */
    public static final float MIN_COVERAGE = 0.6f;
    public static final float MIN_BEAT_S = 0.35f, MAX_BEAT_S = 1.1f;
    private static final int STEP_MS = 100;
    /** 基準速度的間隔；小於 SPEED_TOLERANCE² 才能讓相鄰兩個重疊。 */
    private static final float TEMPO_RATIO = 1.3f;
    /** 投影長度差 1 相當於幾度的誤差。 */
    private static final float LEN_DEG = 60f;
    /** 起伏的均方根小於這個角度的舞步不在這裡辨識：點頭、搖頭由頭部角度直接跟；groove、cheer 的手只動幾度，和關鍵點雜訊分不開，交給逐幀配對。 */
    private static final float MIN_SPREAD_DEG = 7f;
    /** 分數的分母最多算到這麼大（度）：幅度很大的舞步也要對得夠準，不然亂揮大動作就會像。 */
    private static final float SPREAD_CAP = 30f;
    /** 第一輪（還沒扣偏差）的候選可以比門檻低多少。 */
    private static final float REFINE_MARGIN = 0.3f;
    /** 人不一定正對鏡頭：樣板也做側身這些角度的版本，取最像的。 */
    private static final float[] YAWS_DEG = {-20f, 0f, 20f};

    /** 一次辨識結果。 */
    public static final class Hit {
        public final Timeline.Action action;
        /** 從 action.fromMs 開始每 100 ms 一個：這一刻跳到舞步的第幾拍（DTW 對出來的，不是等速）。 */
        public final float[] beat;
        /** 舞步主要在動的手，在這段時間內看得到的比例。 */
        public final float coverage;
        /** 基準速度：每拍幾毫秒。 */
        public final int beatMs;

        Hit(Timeline.Action action, float[] beat, float coverage, int beatMs) {
            this.action = action;
            this.beat = beat;
            this.coverage = coverage;
            this.beatMs = beatMs;
        }
    }

    private final Library lib;

    public MoveRecognizer(Library lib) {
        this.lib = lib;
    }

    /** @param obs 等間隔 100 ms 的觀察 */
    public List<Timeline.Action> find(List<Observation> obs) {
        List<Timeline.Action> out = new ArrayList<>();
        for (Hit h : findHits(obs)) {
            out.add(h.action);
        }
        return out;
    }

    /** 分數過門檻、彼此不重疊的辨識結果，依時間排序。 */
    public List<Hit> findHits(List<Observation> obs) {
        return select(candidates(obs, MIN_SCORE), MIN_SCORE);
    }

    /** 所有分數 ≥ min 的候選（會互相重疊）；調門檻時先取一次候選，再用 {@link #select} 換不同門檻。 */
    public List<Hit> candidates(List<Observation> obs, float min) {
        List<Hit> hits = new ArrayList<>();
        Features f = Features.of(obs);
        for (Library.Move move : lib.moves) {
            scan(move, f, min, true, hits);
        }
        return hits;
    }

    /** 從候選裡挑分數 ≥ min 的：分數高、時間長的優先，彼此不重疊，依時間排序。 */
    public static List<Hit> select(List<Hit> candidates, float min) {
        List<Hit> hits = new ArrayList<>();
        for (Hit h : candidates) {
            if (h.action.score >= min) {
                hits.add(h);
            }
        }
        Collections.sort(hits, new Comparator<Hit>() {
            @Override
            public int compare(Hit a, Hit b) {
                return Float.compare(value(b.action), value(a.action));
            }
        });
        List<Hit> out = new ArrayList<>();
        for (Hit h : hits) {
            boolean free = true;
            for (Hit o : out) {
                free &= h.action.toMs <= o.action.fromMs || h.action.fromMs >= o.action.toMs;
            }
            if (free) {
                out.add(h);
            }
        }
        Collections.sort(out, new Comparator<Hit>() {
            @Override
            public int compare(Hit a, Hit b) {
                return Integer.compare(a.action.fromMs, b.action.fromMs);
            }
        });
        return out;
    }

    /** 這支舞步會不會被辨識（手臂幾乎不動的點頭、搖頭等不會）。 */
    public boolean recognizable(Library.Move move) {
        return new Template(lib, move, Math.round(move.beats * 6f) + 1, 0f).spread >= MIN_SPREAD_DEG * MIN_SPREAD_DEG;
    }

    /** 診斷用：每支舞步在整段裡最像的一段，不管門檻與看得到的比例。不辨識的舞步（頭部）不在裡面。 */
    public Map<String, Hit> best(List<Observation> obs) {
        Map<String, Hit> out = new HashMap<>();
        Features f = Features.of(obs);
        for (Library.Move move : lib.moves) {
            List<Hit> all = new ArrayList<>();
            scan(move, f, -Float.MAX_VALUE, false, all);
            for (Hit h : all) {
                Hit b = out.get(move.id);
                if (b == null || h.action.score > b.action.score) {
                    out.put(move.id, h);
                }
            }
        }
        return out;
    }

    private static float value(Timeline.Action a) {
        return a.score * (float) Math.sqrt(a.toMs - a.fromMs);
    }

    private void scan(Library.Move move, Features obs, float minScore, boolean needCoverage, List<Hit> out) {
        for (float beat = MIN_BEAT_S; beat <= MAX_BEAT_S * 1.001f; beat *= TEMPO_RATIO) {
            int n = Math.round(move.beats * beat * 1000f / STEP_MS) + 1;
            if (n < 6 || n / SPEED_TOLERANCE > obs.n || 60f / beat > move.maxBpm * 1.3f) {
                continue;
            }
            if (new Template(lib, move, n, 0f).spread < MIN_SPREAD_DEG * MIN_SPREAD_DEG) {
                return;                                     // 和速度無關，直接跳過這支舞步
            }
            for (float yaw : YAWS_DEG) {
                scan(move, new Template(lib, move, n, yaw), obs, Math.round(beat * 1000f), minScore, needCoverage, out);
            }
        }
    }

    private static void scan(Library.Move move, Template t, Features obs, int beatMs, float minScore,
                             boolean needCoverage, List<Hit> out) {
        int n = t.n;
        // 第一輪不扣偏差，找出候選；第二輪用候選路徑估偏差，在附近重對一次
        Dp first = new Dp(t, obs, new float[4], 0, obs.n);
        for (int j : first.peaks(minScore - REFINE_MARGIN, needCoverage)) {
            float[] off = first.offsets(j);
            int from = first.start(j);
            Dp second = new Dp(t, obs, off, Math.max(0, from - n / 2), Math.min(obs.n, j + n / 2 + 1));
            int best = -1;
            for (int k : second.peaks(minScore, needCoverage)) {
                if (best < 0 || second.score(k, needCoverage) > second.score(best, needCoverage)) {
                    best = k;
                }
            }
            if (best >= 0) {
                out.add(second.hit(move, best, beatMs, needCoverage));
            }
        }
    }

    /** 子序列 DTW 的表格：樣板每走一格，影片走 0、1 或 2 格；起點任意。只算影片 [lo, hi) 這一段。 */
    private static final class Dp {
        final Template t;
        final Features f;
        final float[] off;
        final int lo, m;
        final float[][] d, cov;
        final int[][] start;
        final byte[][] step;

        Dp(Template t, Features f, float[] off, int lo, int hi) {
            this.t = t;
            this.f = f;
            this.off = off;
            this.lo = lo;
            int n = t.n;
            m = hi - lo;
            d = new float[n][m];
            cov = new float[n][m];
            start = new int[n][m];
            step = new byte[n][m];
            float[] c = new float[2];
            for (int j = 0; j < m; j++) {
                t.cost(0, f, off, lo + j, c);
                d[0][j] = c[0];
                cov[0][j] = c[1];
                start[0][j] = j;
            }
            for (int i = 1; i < n; i++) {
                float min = i / SPEED_TOLERANCE - 1f, max = i * SPEED_TOLERANCE + 1f;
                for (int j = 0; j < m; j++) {
                    float best = Float.MAX_VALUE;
                    int k = -1;
                    for (int s = 0; s <= 2 && s <= j; s++) {
                        float prev = d[i - 1][j - s];
                        int span = j - start[i - 1][j - s];
                        if (prev < best && span >= min && span <= max) {
                            best = prev;
                            k = s;
                        }
                    }
                    if (k < 0) {
                        d[i][j] = Float.MAX_VALUE;
                        continue;
                    }
                    t.cost(i, f, off, lo + j, c);
                    d[i][j] = best + c[0];
                    cov[i][j] = cov[i - 1][j - k] + c[1];
                    start[i][j] = start[i - 1][j - k];
                    step[i][j] = (byte) k;
                }
            }
        }

        /** 在影片第 lo + j 格結束的最佳對法的分數；整段速度超出範圍或看不到太多時是 NaN。 */
        float score(int j, boolean needCoverage) {
            int n = t.n;
            if (d[n - 1][j] == Float.MAX_VALUE) {
                return Float.NaN;
            }
            float ratio = (j - start[n - 1][j]) / (n - 1f);
            if (ratio < 1f / SPEED_TOLERANCE - 0.5f / n || ratio > SPEED_TOLERANCE + 0.5f / n) {
                return Float.NaN;
            }
            if (needCoverage && cov[n - 1][j] / n < MIN_COVERAGE) {
                return Float.NaN;
            }
            return 1f - (float) Math.sqrt(d[n - 1][j] / n / Math.min(t.spread, SPREAD_CAP * SPREAD_CAP));
        }

        /** 分數是局部最高、而且不低於 min 的結尾（表格內的索引）。 */
        List<Integer> peaks(float min, boolean needCoverage) {
            List<Integer> out = new ArrayList<>();
            float[] s = new float[m];
            for (int j = 0; j < m; j++) {
                s[j] = score(j, needCoverage);
            }
            for (int j = 0; j < m; j++) {
                if (!Float.isNaN(s[j]) && s[j] >= min
                        && !(j > 0 && s[j - 1] > s[j]) && !(j + 1 < m && s[j + 1] >= s[j])) {
                    out.add(j);
                }
            }
            return out;
        }

        int start(int j) {
            return lo + start[t.n - 1][j];
        }

        /** 沿著路徑：每一格影片對到樣板的第幾格（平均）。 */
        float[] path(int j) {
            int n = t.n, from = start[n - 1][j];
            float[] idx = new float[j - from + 1];
            int[] count = new int[idx.length];
            for (int i = n - 1, jj = j; i >= 0; i--) {
                idx[jj - from] += i;
                count[jj - from]++;
                jj -= step[i][jj];
            }
            for (int k = 0; k < idx.length; k++) {
                if (count[k] > 0) {
                    idx[k] /= count[k];
                }
            }
            for (int k = 0; k < idx.length; k++) {
                if (count[k] == 0) {                        // 影片跳了一格：取前後平均
                    idx[k] = (idx[k - 1] + idx[k + 1]) / 2f;
                }
            }
            return idx;
        }

        /** 沿著路徑估每段手臂的固定角度偏差，限制在 ±MAX_OFFSET_DEG。 */
        float[] offsets(int j) {
            float[] idx = path(j);
            int from = lo + start[t.n - 1][j];
            float[] out = new float[4];
            for (int seg = 0; seg < 4; seg++) {
                double x = 0, y = 0;
                for (int k = 0; k < idx.length; k++) {
                    int o = from + k, i = Math.round(idx[k]);
                    if (!f.ok[o][seg]) {
                        continue;
                    }
                    double w = angleWeight(f.len[o][seg], t.f.len[i][seg]);
                    double r = Math.toRadians(wrap(f.ang[o][seg] - t.f.ang[i][seg]));
                    x += w * Math.cos(r);
                    y += w * Math.sin(r);
                }
                if (x * x + y * y > 0) {
                    out[seg] = clamp((float) Math.toDegrees(Math.atan2(y, x)), MAX_OFFSET_DEG);
                }
            }
            return out;
        }

        Hit hit(Library.Move move, int j, int beatMs, boolean needCoverage) {
            float[] idx = path(j);
            float[] beats = new float[idx.length];
            for (int k = 0; k < idx.length; k++) {
                beats[k] = move.beats * idx[k] / (t.n - 1);
            }
            int from = start(j);
            return new Hit(new Timeline.Action(from * STEP_MS, (lo + j) * STEP_MS, move.id, score(j, needCoverage)),
                    beats, cov[t.n - 1][j] / t.n, beatMs);
        }
    }

    // ---------------------------------------------------------------- 特徵

    /** 4 段手臂（左上臂、左前臂、右上臂、右前臂）的角度與投影長度。 */
    static final class Features {
        final int n;
        final float[][] ang, len;
        final boolean[][] ok;

        Features(int n) {
            this.n = n;
            ang = new float[n][4];
            len = new float[n][4];
            ok = new boolean[n][4];
        }

        /** 前後各一格做 1:2:1 平滑（只用看得到的格子），壓低關鍵點的抖動。 */
        static Features of(List<Observation> obs) {
            Features f = new Features(obs.size());
            for (int i = 0; i < f.n; i++) {
                for (int side = 0; side < 2; side++) {
                    for (int s = 0; s < 2; s++) {
                        if (!seen(obs.get(i), side, s)) {
                            continue;
                        }
                        float x = 0f, y = 0f, w = 0f;
                        for (int k = Math.max(0, i - 1); k <= Math.min(f.n - 1, i + 1); k++) {
                            Observation o = obs.get(k);
                            if (seen(o, side, s)) {
                                float wk = k == i ? 2f : 1f;
                                x += wk * o.arm[side][s * 2];
                                y += wk * o.arm[side][s * 2 + 1];
                                w += wk;
                            }
                        }
                        f.set(i, side * 2 + s, x / w, y / w, true);
                    }
                }
            }
            return f;
        }

        private static boolean seen(Observation o, int side, int seg) {
            return o.armOk[side] && (seg == 0 || o.foreOk[side]);
        }

        void set(int i, int seg, float out, float up, boolean seen) {
            ang[i][seg] = (float) Math.toDegrees(Math.atan2(up, out));
            len[i][seg] = (float) Math.hypot(out, up);
            ok[i][seg] = seen;
        }
    }

    /** 一支舞步在某個速度下的樣板。 */
    static final class Template {
        final int n;
        final Features f;
        /** 4 段手臂的權重：舞步裡動得多的比較重要；不動的也佔一點，免得亂揮也算對。 */
        final float[] weight = new float[4];
        /** 舞步本身的起伏（平均誤差的單位，度²）。 */
        final float spread;

        /** @param yawDeg 人側身的角度：Kebbi 的手臂轉這個角度再投影到畫面 */
        Template(Library lib, Library.Move move, int n, float yawDeg) {
            this.n = n;
            f = new Features(n);
            float[] q = new float[Motors.COUNT + 1], d = new float[6];
            float cos = (float) Math.cos(Math.toRadians(yawDeg)), sin = (float) Math.sin(Math.toRadians(yawDeg));
            Body.ArmPoints tmp = new Body.ArmPoints();
            for (int i = 0; i < n; i++) {
                move.sample(move.beats * i / (n - 1), q);
                for (int side = 0; side < 2; side++) {
                    lib.body.directions(side, Motors.armOf(q, side), tmp, d);
                    // 側身時往前伸的手會在畫面上偏向一邊：外 = 外·cos + 前·sin（左右手方向相反）
                    float sign = side == Motors.LEFT ? sin : -sin;
                    f.set(i, side * 2, d[0] * cos + d[2] * sign, d[1], true);
                    f.set(i, side * 2 + 1, d[3] * cos + d[5] * sign, d[4], true);
                }
            }
            float[] segSpread = new float[4];
            float top = 0f;
            for (int seg = 0; seg < 4; seg++) {
                double x = 0, y = 0;
                float meanLen = 0f;
                for (int i = 0; i < n; i++) {
                    double r = Math.toRadians(f.ang[i][seg]);
                    x += f.len[i][seg] * Math.cos(r);
                    y += f.len[i][seg] * Math.sin(r);
                    meanLen += f.len[i][seg] / n;
                }
                float meanAng = (float) Math.toDegrees(Math.atan2(y, x));
                for (int i = 0; i < n; i++) {
                    segSpread[seg] += segCost(f.ang[i][seg], f.len[i][seg], meanAng, meanLen) / n;
                }
                top = Math.max(top, segSpread[seg]);
            }
            float sum = 0f, total = 0f;
            for (int seg = 0; seg < 4; seg++) {
                weight[seg] = segSpread[seg] + 0.25f * top;
                sum += weight[seg];
                total += weight[seg] * segSpread[seg];
            }
            spread = sum > 0f ? total / sum : 0f;
        }

        /** out[0] = 這一格的誤差，out[1] = 看得到的權重比例（0~1）。 */
        void cost(int i, Features obs, float[] off, int j, float[] out) {
            float err = 0f, w = 0f, all = 0f;
            for (int seg = 0; seg < 4; seg++) {
                all += weight[seg];
                if (obs.ok[j][seg]) {
                    err += weight[seg] * segCost(obs.ang[j][seg] - off[seg], obs.len[j][seg], f.ang[i][seg], f.len[i][seg]);
                    w += weight[seg];
                }
            }
            out[0] = w > 0f ? err / w : spread;             // 都看不到：當作和站著不動一樣
            out[1] = all > 0f ? w / all : 0f;
        }
    }

    /** 投影太短（朝鏡頭伸）時角度不可信：兩邊投影長度都到 0.5 以上才完全算角度。 */
    static float angleWeight(float lenA, float lenB) {
        return Math.max(0f, Math.min(1f, (Math.min(lenA, lenB) - 0.15f) / 0.35f));
    }

    /** 一段手臂的誤差（度²）：角度差（投影太短時不算）加上投影長度差。 */
    static float segCost(float angA, float lenA, float angB, float lenB) {
        float w = angleWeight(lenA, lenB);
        float da = wrap(angA - angB), dl = (lenA - lenB) * LEN_DEG;
        return w * da * da + dl * dl;
    }

    static float wrap(float deg) {
        while (deg > 180f) {
            deg -= 360f;
        }
        while (deg < -180f) {
            deg += 360f;
        }
        return deg;
    }

    private static float clamp(float v, float limit) {
        return Math.max(-limit, Math.min(limit, v));
    }
}
