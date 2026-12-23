package com.taiwanet.kebbi.solo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 舞蹈模式的離線流程：整段影片的姿態 → 演出時間軸。
 *
 * <pre>清理關鍵點 → 觀察 → 動作辨識 ┐
 *                    └→ 姿勢庫配對 ┴→ 合成軌跡 → 安全修正 → 馬達排時 → 試播檢查碰撞</pre>
 */
public final class DancePlanner {

    public static final int STEP_MS = 100;
    private static final float STILL_DEG = 8f, TRANSITION_DEG_PER_S = 60f;

    public static final class Options {
        /** 播放倍速；影片、馬達、表情一起放慢。人的動作 Kebbi 大多跟得上，預設不放慢。 */
        public float rate = 1f;
        public boolean useMoves = true;
        public boolean mirror = false;
    }

    /** 規劃結果與品質數字。 */
    public static final class Result {
        public Timeline timeline;
        /** 目標軌跡（播放時間軸）。 */
        public JointTrack target;
        /** 實測馬達模型試播的平均誤差、動作平均落後時間、最小間隙。 */
        public float errorDeg, minClearanceMm;
        public int lagMs, safetyFixes;
        /** 試播後的手臂方向和影片中的人差幾度，第 80 百分位（只有舞蹈模式有值）。 */
        public float shapeDeg;
        /** 看得到手臂的時間比例。 */
        public float armSeen;
    }

    private final Library lib;
    private final PoseMatcher matcher;
    private final TimelinePlanner planner;
    private final Safety safety;

    public DancePlanner(Library lib) {
        this.lib = lib;
        this.matcher = new PoseMatcher(lib);
        this.planner = new TimelinePlanner(lib);
        this.safety = new Safety(lib);
    }

    public Result plan(List<PoseFrame> frames, List<FaceTrack.Sample> faces, Options opt) {
        List<Observation> obs = observe(frames);
        if (opt.mirror) {
            for (int i = 0; i < obs.size(); i++) {
                obs.set(i, obs.get(i).mirrored());
            }
        }
        List<MoveRecognizer.Hit> hits = opt.useMoves
                ? new MoveRecognizer(lib).findHits(obs) : new ArrayList<MoveRecognizer.Hit>();
        List<Timeline.Action> actions = new ArrayList<>();
        for (MoveRecognizer.Hit h : hits) {
            actions.add(h.action);
        }
        List<Timeline.Face> faceEvents = FaceTrack.events(faces);

        Result r = finish(stretch(compose(obs, hits, opt.rate), opt.rate), opt.rate, actions, faceEvents);
        r.shapeDeg = shapeError(obs, r, opt.rate);
        int seen = 0;
        for (Observation o : obs) {
            seen += (o.armOk[0] ? 1 : 0) + (o.armOk[1] ? 1 : 0);
        }
        r.armSeen = seen / (2f * obs.size());
        return r;
    }

    /** 已經是馬達角度的軌跡（音樂編舞、舞步展示）→ 演出。 */
    public Result fromTrack(JointTrack track, List<Timeline.Action> actions, List<Timeline.Face> faces) {
        return finish(track, 1f, actions, faces);
    }

    /** 從現在的姿勢安全地轉到另一個姿勢（開演前就位、結束後休息）：慢慢走，路上不撞到自己。 */
    public Timeline transition(float[] from, float[] to) {
        float far = 0f;
        for (int m = 1; m <= Motors.COUNT; m++) {
            far = Math.max(far, Math.abs(to[m] - from[m]));
        }
        int n = Math.max(4, Math.round(far / TRANSITION_DEG_PER_S * 1000f / STEP_MS)) + 1;
        JointTrack t = new JointTrack(STEP_MS, n + 6);      // 尾端多停 0.6 秒，等馬達真的到位
        for (int i = 0; i < t.q.length; i++) {
            float r = Math.min(1f, i / (n - 1f)), ease = r * r * (3f - 2f * r);
            for (int m = 1; m <= Motors.COUNT; m++) {
                t.q[i][m] = from[m] + (to[m] - from[m]) * ease;
            }
        }
        return finish(t, 1f, new ArrayList<Timeline.Action>(), new ArrayList<Timeline.Face>()).timeline;
    }

    /** 影片姿態重新取樣成等間隔 100 ms，再轉成觀察。 */
    public static List<Observation> observe(List<PoseFrame> frames) {
        if (frames.size() < 2) {
            throw new IllegalArgumentException("影片太短，至少要 2 幀");
        }
        List<PoseFrame> clean = PoseCleaner.clean(frames);
        long end = clean.get(clean.size() - 1).tMs;
        List<PoseFrame> grid = new ArrayList<>();
        int i = 0;
        for (long t = 0; t <= end; t += STEP_MS) {
            while (i + 2 < clean.size() && clean.get(i + 1).tMs <= t) {
                i++;
            }
            grid.add(between(clean.get(i), clean.get(i + 1), t));
        }
        // 先掃一遍取得「平視」的中位數，再正式轉換
        List<Float> pitch = new ArrayList<>();
        Observation.Builder first = new Observation.Builder();
        first.setPitchBias(0f);
        for (PoseFrame f : grid) {
            first.setPitchBias(0f);
            Observation o = first.next(f);
            if (o.headOk) {
                pitch.add(o.headPitch);
            }
        }
        Collections.sort(pitch);
        Observation.Builder b = new Observation.Builder();
        List<Observation> out = new ArrayList<>();
        for (PoseFrame f : grid) {
            if (!pitch.isEmpty()) {
                b.setPitchBias(pitch.get(pitch.size() / 2));
            }
            out.add(b.next(f));
        }
        return out;
    }

    private static PoseFrame between(PoseFrame a, PoseFrame b, long t) {
        PoseFrame f = new PoseFrame(t);
        float r = b.tMs > a.tMs ? Math.max(0f, Math.min(1f, (t - a.tMs) / (float) (b.tMs - a.tMs))) : 0f;
        for (int k = 0; k < PoseFrame.COUNT; k++) {
            boolean oa = a.score[k] >= PoseCleaner.MIN_SCORE, ob = b.score[k] >= PoseCleaner.MIN_SCORE;
            float w = oa && ob ? r : oa && r < 0.5f ? 0f : ob && r >= 0.5f ? 1f : r;
            f.x[k] = a.x[k] + (b.x[k] - a.x[k]) * w;
            f.y[k] = a.y[k] + (b.y[k] - a.y[k]) * w;
            f.score[k] = oa && ob ? Math.min(a.score[k], b.score[k]) : r < 0.5f ? a.score[k] : b.score[k];
        }
        return f;
    }

    /** 配對結果 + 辨識到的舞步 → 影片時間軸上的目標軌跡。 */
    private JointTrack compose(List<Observation> obs, List<MoveRecognizer.Hit> hits, float rate) {
        int n = obs.size();
        JointTrack track = new JointTrack(STEP_MS, n);
        for (int side = 0; side < 2; side++) {
            boolean[] known = new boolean[n];
            for (int i = 0; i < n; ) {
                if (!obs.get(i).armOk[side]) {
                    i++;
                    continue;
                }
                int j = i;
                while (j < n && obs.get(j).armOk[side]) {
                    j++;
                }
                if (j - i >= 3) {               // 只出現一兩幀的不可信
                    float[][] a = matcher.track(obs, side, i, j, rate);
                    for (int k = i; k < j; k++) {
                        Motors.setArm(track.q[k], side, a[k - i]);
                        known[k] = true;
                    }
                }
                i = j;
            }
            for (int motor : Motors.ARM[side]) {
                fill(track, motor, known);
            }
        }
        boolean[] head = new boolean[n];
        for (int i = 0; i < n; i++) {
            Observation o = obs.get(i);
            head[i] = o.headOk;
            track.q[i][Motors.HEAD_PITCH] = o.headPitch;
            track.q[i][Motors.HEAD_YAW] = o.headYaw;
        }
        fill(track, Motors.HEAD_PITCH, head);
        fill(track, Motors.HEAD_YAW, head);

        float[] q = new float[Motors.COUNT + 1];
        for (MoveRecognizer.Hit h : hits) {
            Timeline.Action a = h.action;
            Library.Move move = lib.move(a.moveId);
            for (int i = a.fromMs / STEP_MS; i <= a.toMs / STEP_MS && i < n; i++) {
                float t = i * STEP_MS;
                move.sample(h.beat[i - a.fromMs / STEP_MS], q);     // 照 DTW 對出的拍子，跟著人忽快忽慢
                // 頭尾 200 ms 和配對結果交叉淡入淡出；頭部仍跟影片
                float w = Math.min(1f, Math.min(t - a.fromMs + STEP_MS, a.toMs - t + STEP_MS) / 300f);
                for (int m = 3; m <= Motors.COUNT; m++) {
                    track.q[i][m] += (q[m] - track.q[i][m]) * w;
                }
            }
        }
        calm(track);
        track.smooth(50f, 3, Motors.COUNT);
        track.smooth(120f, Motors.HEAD_PITCH, Motors.HEAD_YAW);     // 臉上的點靠得近，角度雜訊大
        return track;
    }

    /** 前後 0.6 秒內起伏不到 {@link #STILL_DEG} 的馬達視為沒在動，取平均：不為了關鍵點抖動一直送小指令。 */
    private static void calm(JointTrack t) {
        int n = t.q.length, w = 600 / STEP_MS;
        for (int m = 1; m <= Motors.COUNT; m++) {
            float[] v = new float[n];
            for (int i = 0; i < n; i++) {
                float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE, sum = 0f;
                int a = Math.max(0, i - w), b = Math.min(n - 1, i + w);
                for (int k = a; k <= b; k++) {
                    lo = Math.min(lo, t.q[k][m]);
                    hi = Math.max(hi, t.q[k][m]);
                    sum += t.q[k][m];
                }
                // 起伏從 STILL 到 2×STILL 之間漸進，避免邊界跳動
                float still = Math.max(0f, Math.min(1f, 2f - (hi - lo) / STILL_DEG));
                v[i] = t.q[i][m] + (sum / (b - a + 1) - t.q[i][m]) * still;
            }
            for (int i = 0; i < n; i++) {
                t.q[i][m] = v[i];
            }
        }
    }

    /** 補看不到的時段：短的內插；長的先停住，再慢慢回休息姿勢，快看到人時接回去。 */
    private static void fill(JointTrack t, int motor, boolean[] known) {
        int n = known.length, last = -1;
        float rest = Library.restPose()[motor];
        for (int i = 0; i <= n; i++) {
            if (i < n && !known[i]) {
                continue;
            }
            int gap = i - last - 1;
            if (gap > 0) {
                float a = last >= 0 ? t.q[last][motor] : rest, b = i < n ? t.q[i][motor] : rest;
                for (int k = 1; k <= gap; k++) {
                    float v;
                    if (gap * STEP_MS <= 1200) {
                        v = a + (b - a) * k / (gap + 1f);
                    } else {
                        float back = Math.max(0f, Math.min(1f, (k * STEP_MS - 500f) / 1000f));
                        float ahead = i < n ? Math.max(0f, 1f - (gap + 1 - k) * STEP_MS / 1000f) : 0f;
                        v = a + (rest - a) * back;
                        v += (b - v) * ahead;
                    }
                    t.q[last + k][motor] = v;
                }
            }
            last = i;
        }
    }

    /** 試播的手臂投影方向和人的差（度）。取第 80 百分位：站著不動的時段不會把快動作的誤差稀釋掉。 */
    private float shapeError(List<Observation> obs, Result r, float rate) {
        JointTrack actual = planner.simulate(r.timeline.start, r.timeline.cmds, STEP_MS, r.target.q.length);
        Body.ArmPoints tmp = new Body.ArmPoints();
        float[] d = new float[6], q = new float[Motors.COUNT + 1];
        List<Float> diff = new ArrayList<>();
        for (Observation o : obs) {
            actual.pose(o.tMs / rate, q);
            for (int side = 0; side < 2; side++) {
                if (o.armOk[side]) {
                    lib.body.directions(side, Motors.armOf(q, side), tmp, d);
                    diff.add((float) Math.hypot(d[0] - o.arm[side][0], d[1] - o.arm[side][1]));
                    if (o.foreOk[side]) {
                        diff.add((float) Math.hypot(d[3] - o.arm[side][2], d[4] - o.arm[side][3]));
                    }
                }
            }
        }
        Collections.sort(diff);
        return diff.isEmpty() ? 0f : (float) Math.toDegrees(diff.get(diff.size() * 4 / 5));
    }

    /** 影片時間 → 播放時間（倍速 rate）。 */
    private static JointTrack stretch(JointTrack v, float rate) {
        JointTrack out = new JointTrack(STEP_MS, (int) Math.ceil(v.durationMs() / rate / STEP_MS) + 1);
        for (int i = 0; i < out.q.length; i++) {
            v.pose(i * STEP_MS * rate, out.q[i]);
        }
        return out;
    }

    private Result finish(JointTrack target, float rate, List<Timeline.Action> actions, List<Timeline.Face> faces) {
        Result r = new Result();
        r.safetyFixes = safety.resolve(target, Safety.MARGIN);
        // 各馬達快慢不同，實際路徑會偏離目標；試播後還會撞的時段，把目標推得更開再排一次
        List<Timeline.Cmd> cmds = null;
        JointTrack actual = null;
        int fine = 20, samples = (int) (target.durationMs() / fine) + 1;
        for (int round = 0; round < 5; round++) {
            cmds = planner.plan(target);
            actual = planner.simulate(target.q[0], cmds, fine, samples);
            boolean[] bad = new boolean[target.q.length];
            boolean any = false;
            r.minClearanceMm = Float.MAX_VALUE;
            for (int i = 0; i < samples; i++) {
                float c = lib.body.clearance(actual.q[i]);
                r.minClearanceMm = Math.min(r.minClearanceMm, c * 1000f);
                if (c < 0f) {
                    any = true;
                    int k = i * fine / STEP_MS;
                    Arrays.fill(bad, Math.max(0, k - 4), Math.min(bad.length, k + 5), true);
                }
            }
            if (!any) {
                break;
            }
            for (int k = 0; k < bad.length; k++) {
                if (bad[k]) {
                    safety.resolve(target.q[k], Safety.MARGIN + 0.006f * (round + 1));
                    r.safetyFixes++;
                }
            }
        }
        r.target = target;
        r.errorDeg = error(target, actual, 0);
        r.lagMs = lag(target, actual);
        List<Timeline.Action> a2 = new ArrayList<>();
        for (Timeline.Action a : actions) {
            a2.add(new Timeline.Action(Math.round(a.fromMs / rate), Math.round(a.toMs / rate), a.moveId, a.score));
        }
        List<Timeline.Face> f2 = new ArrayList<>();
        for (Timeline.Face f : faces) {
            f2.add(new Timeline.Face(Math.round(f.tMs / rate), f.expression));
        }
        r.timeline = new Timeline((int) target.durationMs(), rate, target.q[0].clone(), cmds, f2, a2);
        return r;
    }

    /** 有在動的馬達，實際與目標（延後 shiftMs）的平均角度差。 */
    private static float error(JointTrack target, JointTrack actual, int shiftMs) {
        float sum = 0f;
        int count = 0;
        for (int m = 1; m <= Motors.COUNT; m++) {
            float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
            for (float[] q : target.q) {
                lo = Math.min(lo, q[m]);
                hi = Math.max(hi, q[m]);
            }
            if (hi - lo < 5f) {
                continue;
            }
            for (int i = 0; i < actual.q.length; i++) {
                sum += Math.abs(actual.q[i][m] - target.at(m, i * actual.stepMs - shiftMs));
                count++;
            }
        }
        return count == 0 ? 0f : sum / count;
    }

    /** 動作落後目標多少：找讓誤差最小的時間位移（正值 = 機器人較晚）。 */
    private static int lag(JointTrack target, JointTrack actual) {
        int best = 0;
        float bestErr = Float.MAX_VALUE;
        for (int s = -200; s <= 400; s += 10) {
            float e = error(target, actual, s);
            if (e < bestErr) {
                bestErr = e;
                best = s;
            }
        }
        return best;
    }
}
