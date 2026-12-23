package com.taiwanet.kebbi.solo.cli;

import com.taiwanet.kebbi.solo.Body;
import com.taiwanet.kebbi.solo.JointTrack;
import com.taiwanet.kebbi.solo.Library;
import com.taiwanet.kebbi.solo.LivePlanner;
import com.taiwanet.kebbi.solo.Motors;
import com.taiwanet.kebbi.solo.Observation;
import com.taiwanet.kebbi.solo.PoseFrame;
import com.taiwanet.kebbi.solo.PoseMatcher;
import com.taiwanet.kebbi.solo.Timeline;
import com.taiwanet.kebbi.solo.TimelinePlanner;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 模擬互動模式並拆解延遲：用影片的關鍵點代替鏡頭，照「相機 → 推論 → 決策 → 馬達」的時間順序跑
 * {@link LivePlanner}，馬達用實測擬合的模型。
 *
 * <p>比較基準：同一支影片每一幀、未經濾波的關鍵點配對出的關節角度，放在「拍到的時間」，也就是人真正的動作。
 * 落後 = 讓兩條曲線最貼合的時間位移，每 2 秒一段、每顆有在動的馬達各算一次，取中位數與 P95。
 */
final class LiveSim {

    static final int STEP_MS = 20;
    private static final int WINDOW_MS = 2000;
    private static final long LOST_MS = 1500;

    /** 管線的時間參數（ms）。 */
    static final class Pipeline {
        /** 拍到影像 → App 拿到這一幀。 */
        int cameraMs = 40;
        /** 姿態推論 + 決策。MoveNet 在 Kebbi 上約 29 ms，Pose Lite 約 52 ms（先前實測）。 */
        int inferMs = 29;
        /** 舊的模擬：每一幀都在「拍到之後 fixedMs」決定，不考慮忙碌時掉幀。≥0 才用。 */
        int fixedMs = -1;
    }

    static final class Result {
        Timeline timeline;
        JointTrack reference, actual;
        JSONObject stats = new JSONObject();
    }

    private final Library lib;

    LiveSim(Library lib) {
        this.lib = lib;
    }

    Result run(List<PoseFrame> frames, Pipeline pipe, LivePlanner.Options opt) throws Exception {
        LivePlanner planner = new LivePlanner(lib, opt);
        List<long[]> times = new ArrayList<>();             // {拍到, 決定}
        List<float[]> raw = new ArrayList<>(), smooth = new ArrayList<>(), goal = new ArrayList<>();
        planner.trace((taken, now, r, s, g) -> {
            times.add(new long[]{taken, now});
            raw.add(r.clone());
            smooth.add(s.clone());
            goal.add(g.clone());
        });
        List<Timeline.Cmd> cmds = new ArrayList<>();
        long free = Long.MIN_VALUE / 2;
        for (int i = 0; i < frames.size(); ) {
            int pick = i;
            long now;
            if (pipe.fixedMs >= 0) {
                now = frames.get(i).tMs + pipe.fixedMs;
            } else {
                // 忙完之後拿最新的一幀（中間的就丟掉）
                long start = Math.max(free, frames.get(i).tMs + pipe.cameraMs);
                while (pick + 1 < frames.size() && frames.get(pick + 1).tMs + pipe.cameraMs <= start) {
                    pick++;
                }
                now = start + pipe.inferMs;
                free = now;
            }
            cmds.addAll(planner.next(frames.get(pick), now));
            i = pick + 1;
        }
        int end = (int) frames.get(frames.size() - 1).tMs + 1000;
        int n = end / STEP_MS + 1;
        Result r = new Result();
        r.timeline = new Timeline(end, 1f, Library.restPose(), cmds, new ArrayList<Timeline.Face>(),
                new ArrayList<Timeline.Action>());
        r.reference = reference(frames, n);
        r.actual = new TimelinePlanner(lib).simulate(Library.restPose(), cmds, STEP_MS, n);

        long[] taken = new long[times.size()], decided = new long[times.size()];
        for (int i = 0; i < taken.length; i++) {
            taken[i] = times.get(i)[0];
            decided[i] = times.get(i)[1];
        }
        JointTrack rawT = track(taken, raw, n), smoothT = track(taken, smooth, n);
        JointTrack goalT = track(decided, goal, n), sentT = sent(cmds, n);
        double age = 0;
        for (int i = 0; i < taken.length; i++) {
            age += decided[i] - taken[i];
        }
        age /= Math.max(1, taken.length);
        float[] total = lag(r.actual, r.reference);
        float[] keypoint = lag(rawT, r.reference), filter = lag(smoothT, rawT), decide = lag(goalT, smoothT);
        float[] deadband = lag(sentT, goalT), motor = lag(r.actual, sentT);
        float sum = keypoint[0] + filter[0] + decide[0] + deadband[0] + motor[0];
        float[] dir = direction(frames, r.actual);
        r.stats.put("frames", frames.size()).put("decisions", taken.length).put("cmds", cmds.size())
                .put("lagMedianMs", total[0]).put("lagP95Ms", total[1])
                .put("stages", new JSONObject()
                        .put("keypointSmoothingMs", keypoint[0])
                        .put("jointFilterMs", filter[0])
                        .put("imageToDecisionMs", Math.round(age))
                        .put("predictionMs", decide[0] - Math.round(age))
                        .put("deadbandAndResendMs", deadband[0])
                        .put("motorStartAndTravelMs", motor[0])
                        .put("sumMs", sum))
                .put("directionMedianDeg", dir[0]).put("directionP80Deg", dir[1])
                .put("minClearanceMm", minClearance(r.actual));
        return r;
    }

    static String describe(JSONObject s) {
        JSONObject g = s.getJSONObject("stages");
        return String.format(Locale.US,
                "落後 中位數 %.0f ms、P95 %.0f ms；手臂方向誤差 中位數 %.1f°（P80 %.1f°）；決策 %d 次、指令 %d 個；最小間隙 %.1f mm%n"
                        + "  拆解（中位數）：關鍵點平滑 %.0f + 關節濾波 %.0f + 影像到決策 %d + 預測 %.0f + 死區與重送 %.0f"
                        + " + 馬達起動與轉動 %.0f = %.0f ms（和總落後差 %.0f ms）",
                s.getDouble("lagMedianMs"), s.getDouble("lagP95Ms"), s.getDouble("directionMedianDeg"),
                s.getDouble("directionP80Deg"), s.getInt("decisions"), s.getInt("cmds"), s.getDouble("minClearanceMm"),
                g.getDouble("keypointSmoothingMs"), g.getDouble("jointFilterMs"), g.getLong("imageToDecisionMs"),
                g.getDouble("predictionMs"), g.getDouble("deadbandAndResendMs"), g.getDouble("motorStartAndTravelMs"),
                g.getDouble("sumMs"), g.getDouble("sumMs") - s.getDouble("lagMedianMs"));
    }

    /** 人真正的動作：每一幀未濾波的關鍵點配對，放在拍到的時間。 */
    private JointTrack reference(List<PoseFrame> frames, int n) {
        Observation.Builder b = new Observation.Builder();
        PoseMatcher matcher = new PoseMatcher(lib);
        float[] prev = Library.restPose();
        long seen = Long.MIN_VALUE / 2;
        long[] t = new long[frames.size()];
        List<float[]> q = new ArrayList<>();
        for (int i = 0; i < frames.size(); i++) {
            Observation o = b.next(frames.get(i)).mirrored();
            if (o.armOk[0] || o.armOk[1] || o.headOk) {
                seen = o.tMs;
            }
            float[] out = new float[Motors.COUNT + 1];
            if (o.tMs - seen <= LOST_MS) {
                LivePlanner.target(o, matcher, prev, out);
            } else {
                out = Library.restPose();
            }
            t[i] = o.tMs;
            q.add(out);
            prev = out;
        }
        return track(t, q, n);
    }

    /** 不規則時間的樣本 → 每 STEP_MS 一個（線性內插）。 */
    private static JointTrack track(long[] t, List<float[]> v, int n) {
        JointTrack out = new JointTrack(STEP_MS, n);
        int k = 0;
        for (int i = 0; i < n; i++) {
            long at = (long) i * STEP_MS;
            while (k + 1 < t.length && t[k + 1] <= at) {
                k++;
            }
            float[] a = v.get(k), b = k + 1 < t.length ? v.get(k + 1) : a;
            float f = k + 1 >= t.length || at <= t[k] ? 0f : Math.min(1f, (at - t[k]) / (float) (t[k + 1] - t[k]));
            if (at < t[0]) {
                f = 0f;
            }
            for (int m = 1; m <= Motors.COUNT; m++) {
                out.q[i][m] = a[m] + (b[m] - a[m]) * f;
            }
        }
        return out;
    }

    /** 最後送出的目標（保持到下一個指令）。 */
    private static JointTrack sent(List<Timeline.Cmd> cmds, int n) {
        JointTrack out = new JointTrack(STEP_MS, n);
        float[] q = Library.restPose();
        int c = 0;
        for (int i = 0; i < n; i++) {
            while (c < cmds.size() && cmds.get(c).tMs <= i * STEP_MS) {
                q[cmds.get(c).motor] = cmds.get(c).deg;
                c++;
            }
            out.q[i] = q.clone();
        }
        return out;
    }

    /** a 比 b 晚多少（ms）：{中位數, P95}。每 2 秒一段、每顆有在動的馬達各找一個最貼合的位移。 */
    static float[] lag(JointTrack a, JointTrack b) {
        List<Float> out = new ArrayList<>();
        int win = WINDOW_MS / STEP_MS, n = Math.min(a.q.length, b.q.length);
        for (int m = 1; m <= Motors.COUNT; m++) {
            for (int s = 0; s + win <= n; s += win / 2) {
                float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
                for (int i = s; i < s + win; i++) {
                    lo = Math.min(lo, b.q[i][m]);
                    hi = Math.max(hi, b.q[i][m]);
                }
                if (hi - lo < 8f) {
                    continue;
                }
                int best = 0;
                float bestErr = Float.MAX_VALUE;
                for (int shift = -10; shift <= 40; shift++) {
                    float e = 0f;
                    for (int i = s; i < s + win; i++) {
                        e += Math.abs(a.q[i][m] - b.at(m, (i - shift) * STEP_MS));
                    }
                    if (e < bestErr - 1e-3f) {
                        bestErr = e;
                        best = shift;
                    }
                }
                out.add((float) best * STEP_MS);
            }
        }
        if (out.isEmpty()) {
            return new float[]{0f, 0f};
        }
        float[] v = new float[out.size()];
        for (int i = 0; i < v.length; i++) {
            v[i] = out.get(i);
        }
        Arrays.sort(v);
        return new float[]{v[v.length / 2], v[Math.min(v.length - 1, (int) Math.ceil(v.length * 0.95) - 1)]};
    }

    /** 機器人手臂在畫面上的方向和人的差（度）：{中位數, P80}，只算手臂看得清楚的幀。 */
    private float[] direction(List<PoseFrame> frames, JointTrack actual) {
        Observation.Builder b = new Observation.Builder();
        Body.ArmPoints tmp = new Body.ArmPoints();
        float[] d = new float[6], q = new float[Motors.COUNT + 1];
        List<Float> diff = new ArrayList<>();
        for (PoseFrame f : frames) {
            Observation o = b.next(f).mirrored();
            actual.pose(f.tMs, q);
            for (int side = 0; side < 2; side++) {
                if (o.armOk[side]) {
                    lib.body.directions(side, Motors.armOf(q, side), tmp, d);
                    diff.add((float) Math.toDegrees(Math.hypot(d[0] - o.arm[side][0], d[1] - o.arm[side][1])));
                    if (o.foreOk[side]) {
                        diff.add((float) Math.toDegrees(Math.hypot(d[3] - o.arm[side][2], d[4] - o.arm[side][3])));
                    }
                }
            }
        }
        if (diff.isEmpty()) {
            return new float[]{0f, 0f};
        }
        float[] v = new float[diff.size()];
        for (int i = 0; i < v.length; i++) {
            v[i] = diff.get(i);
        }
        Arrays.sort(v);
        return new float[]{v[v.length / 2], v[v.length * 4 / 5]};
    }

    private float minClearance(JointTrack t) {
        float worst = Float.MAX_VALUE;
        for (float[] q : t.q) {
            worst = Math.min(worst, lib.body.clearance(q));
        }
        return Math.round(worst * 10000f) / 10f;
    }

    static JSONObject track(JointTrack t) {
        JSONArray q = new JSONArray();
        for (float[] row : t.q) {
            JSONArray x = new JSONArray();
            for (int m = 1; m <= Motors.COUNT; m++) {
                x.put(Math.round(row[m] * 10) / 10.0);
            }
            q.put(x);
        }
        return new JSONObject().put("stepMs", t.stepMs).put("q", q);
    }
}
