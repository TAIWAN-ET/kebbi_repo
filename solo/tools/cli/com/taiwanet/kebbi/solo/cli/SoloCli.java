package com.taiwanet.kebbi.solo.cli;

import com.taiwanet.kebbi.solo.BasePlanner;
import com.taiwanet.kebbi.solo.BaseSpec;
import com.taiwanet.kebbi.solo.BaseTimeline;
import com.taiwanet.kebbi.solo.BeatTracker;
import com.taiwanet.kebbi.solo.Choreographer;
import com.taiwanet.kebbi.solo.DancePlanner;
import com.taiwanet.kebbi.solo.FaceTrack;
import com.taiwanet.kebbi.solo.JointTrack;
import com.taiwanet.kebbi.solo.Library;
import com.taiwanet.kebbi.solo.LiveBase;
import com.taiwanet.kebbi.solo.LivePlanner;
import com.taiwanet.kebbi.solo.Motors;
import com.taiwanet.kebbi.solo.PoseFile;
import com.taiwanet.kebbi.solo.PoseFrame;
import com.taiwanet.kebbi.solo.Timeline;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 在電腦上跑「和 APK 完全相同的核心」，輸出給 MuJoCo 模擬用的 JSON。
 *
 * <pre>
 *   plan      library.json poses.json out.json [rate] [--no-moves] [--mirror] [--base]
 *   live      library.json poses.json out.json [延遲ms] [--base]
 *   music     library.json audio.wav  out.json [seed] [--base]
 *   showcase  library.json out.json [bpm]
 *   fk        library.json q.json out.json      （對照 MuJoCo 用）
 *   faces     library.json events.jsonl         （測試工具在電腦上跑時，補上表情分數與穩定後的表情）
 * </pre>
 */
public final class SoloCli {

    public static void main(String[] a) throws Exception {
        Library lib = Library.parse(read(a[1]));
        boolean base = Arrays.asList(a).contains("--base");
        a = Arrays.stream(a).filter(x -> !x.equals("--base")).toArray(String[]::new);
        switch (a[0]) {
            case "plan": {
                DancePlanner.Options opt = new DancePlanner.Options();
                for (int i = 4; i < a.length; i++) {
                    if (a[i].equals("--no-moves")) {
                        opt.useMoves = false;
                    } else if (a[i].equals("--mirror")) {
                        opt.mirror = true;
                    } else {
                        opt.rate = Float.parseFloat(a[i]);
                    }
                }
                PoseFile in = PoseFile.parse(withScores(read(a[2])));
                long t0 = System.nanoTime();
                DancePlanner.Result r = new DancePlanner(lib).plan(in.frames, in.faces, opt);
                BaseTimeline wheels = base ? new BasePlanner(new BaseSpec())
                        .fromDance(in.frames, r.timeline.durationMs, r.timeline.rate, opt.mirror) : null;
                write(a[3], r, (System.nanoTime() - t0) / 1e6, wheels);
                break;
            }
            case "live":
                live(lib, read(a[2]), a[3], a.length > 4 ? Integer.parseInt(a[4]) : 80, base);
                break;
            case "music": {
                BeatTracker.Result m = beats(new File(a[2]));
                if (m == null) {
                    throw new IllegalStateException("找不到穩定節拍");
                }
                System.out.printf(Locale.US, "bpm=%.1f beats=%d first=%d ms%n", m.bpm, m.beats.length, m.beats[0]);
                Choreographer.Dance d = new Choreographer(lib, a.length > 4 ? Long.parseLong(a[4]) : 1).compose(m);
                DancePlanner.Result r = new DancePlanner(lib).fromTrack(d.track, d.actions, d.faces);
                write(a[3], r, 0, base ? new BasePlanner(new BaseSpec()).fromBeats(m, r.timeline.durationMs) : null);
                break;
            }
            case "showcase":
                show(lib, Choreographer.showcase(lib, a.length > 3 ? Float.parseFloat(a[3]) : 110f), a[2]);
                break;
            case "fk":
                fk(lib, new JSONArray(read(a[2])), a[3]);
                break;
            case "faces":
                faces(new File(a[2]));
                break;
            default:
                throw new IllegalArgumentException(a[0]);
        }
    }

    /** extract_pose.py 存的是原始 blendshape（faces[].b），在這裡用和 APK 相同的程式換成表情分數。 */
    private static String withScores(String json) {
        JSONObject o = new JSONObject(json);
        JSONArray f = o.optJSONArray("faces");
        for (int i = 0; f != null && i < f.length(); i++) {
            JSONObject b = f.getJSONObject(i).optJSONObject("b");
            if (b != null) {
                f.getJSONObject(i).put("s", scores(b));
            }
        }
        return o.toString();
    }

    private static float[] scores(JSONObject b) {
        Map<String, Float> m = new HashMap<>();
        for (String k : b.keySet()) {
            m.put(k, (float) b.getDouble(k));
        }
        return FaceTrack.scores(m);
    }

    /** 逐行補上 s、label；有 taken 的（鏡頭測試）再補 stable，和 APK 寫的 events.jsonl 格式相同。 */
    private static void faces(File file) throws Exception {
        FaceTrack.Switcher switcher = new FaceTrack.Switcher();
        String stable = FaceTrack.NAMES[0];
        StringBuilder out = new StringBuilder();
        for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
            JSONObject o = new JSONObject(line);
            JSONObject b = o.optJSONObject("b");
            float[] s = b == null ? null : scores(b);
            if (s != null) {
                o.put("s", s).put("label", FaceTrack.NAMES[FaceTrack.best(s)]);
            }
            if (o.getString("type").equals("face")) {
                String change = switcher.next(new FaceTrack.Sample(o.getLong("taken"), s));
                stable = change == null ? stable : change;
                o.put("stable", stable);
            }
            out.append(o).append('\n');
        }
        Files.write(file.toPath(), out.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void show(Library lib, Choreographer.Dance d, String out) throws Exception {
        write(out, new DancePlanner(lib).fromTrack(d.track, d.actions, d.faces), 0, null);
    }

    private static void write(String path, DancePlanner.Result r, double planMs, BaseTimeline wheels) throws Exception {
        JSONObject o = new JSONObject(r.timeline.toJson());
        if (wheels != null) {
            o.put("base", wheels.toJsonObject());
            System.out.printf(Locale.US, "底盤：%d 個指令，最遠 %.2f m，最大偏 %.1f°，朝向誤差 %.1f°，被限速 %d 次，結束時離原點 %.3f m / %.1f°%n",
                    wheels.cmds.size(), wheels.maxDistance, wheels.maxHeading, wheels.headingErrorDeg, wheels.limited,
                    wheels.endDistance, wheels.endHeading);
        }
        o.put("target", track(r.target));
        o.put("stats", new JSONObject().put("errorDeg", r.errorDeg).put("lagMs", r.lagMs).put("shapeDeg", r.shapeDeg)
                .put("minClearanceMm", r.minClearanceMm).put("safetyFixes", r.safetyFixes)
                .put("armSeen", r.armSeen).put("planMs", planMs).put("cmds", r.timeline.cmds.size()));
        Files.write(new File(path).toPath(), o.toString().getBytes(StandardCharsets.UTF_8));
        System.out.printf(Locale.US, "%s: %.1f s rate=%.2f cmds=%d err=%.1f deg shape=%.1f deg lag=%d ms clearance=%.1f mm fixes=%d "
                        + "armSeen=%.0f%% moves=%d faces=%d plan=%.0f ms%n", path, r.timeline.durationMs / 1000f,
                r.timeline.rate, r.timeline.cmds.size(), r.errorDeg, r.shapeDeg, r.lagMs, r.minClearanceMm, r.safetyFixes,
                r.armSeen * 100, r.timeline.actions.size(), r.timeline.faces.size(), planMs);
    }

    private static JSONObject track(JointTrack t) {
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

    /** 模擬互動模式：每幀在「拍到之後 latency ms」才做決定。--base 時底盤也一起決定（假設鏡頭水平視角 60°）。 */
    private static void live(Library lib, String poses, String out, int latency, boolean base) throws Exception {
        List<PoseFrame> frames = PoseFile.parse(poses).frames;
        int width = new JSONObject(poses).optInt("width", 640);
        LivePlanner p = new LivePlanner(lib);
        LiveBase wheels = base ? new LiveBase(new BaseSpec(), 60f, false) : null;
        List<BaseTimeline.Cmd> wheelCmds = new ArrayList<>();
        List<Timeline.Cmd> cmds = new ArrayList<>();
        long[] cost = new long[frames.size()];
        float headYaw = 0f;
        for (int i = 0; i < frames.size(); i++) {
            long t0 = System.nanoTime(), now = frames.get(i).tMs + latency;
            List<Timeline.Cmd> c = p.next(frames.get(i), now);
            cmds.addAll(c);
            for (Timeline.Cmd x : c) {
                headYaw = x.motor == Motors.HEAD_YAW ? x.deg : headYaw;
            }
            float[] w = wheels == null ? null : wheels.next(frames.get(i), width, now, headYaw);
            if (w != null) {
                wheelCmds.add(new BaseTimeline.Cmd((int) now, w[0], w[1]));
            }
            cost[i] = System.nanoTime() - t0;
        }
        Arrays.sort(cost);
        Timeline t = new Timeline((int) frames.get(frames.size() - 1).tMs + 1000, 1f, Library.restPose(), cmds,
                new ArrayList<Timeline.Face>(), new ArrayList<Timeline.Action>());
        JSONObject o = new JSONObject(t.toJson());
        if (wheels != null) {
            wheelCmds.add(new BaseTimeline.Cmd(t.durationMs, 0f, 0f));
            BaseTimeline b = BasePlanner.replay(new BaseSpec(), t.durationMs, wheelCmds);
            o.put("base", b.toJsonObject());
            System.out.printf(Locale.US, "底盤：%d 個指令，最遠 %.2f m，最大偏 %.1f°%n", wheelCmds.size(), b.maxDistance, b.maxHeading);
        }
        Files.write(new File(out).toPath(), o.toString().getBytes(StandardCharsets.UTF_8));
        System.out.printf(Locale.US, "%s: frames=%d cmds=%d decide median=%.2f ms p95=%.2f ms%n", out, frames.size(),
                cmds.size(), cost[cost.length / 2] / 1e6, cost[cost.length * 95 / 100] / 1e6);
    }

    /** 每列 10 個馬達角度 → 間隙與左右手的手肘、手端位置。 */
    private static void fk(Library lib, JSONArray in, String out) throws Exception {
        JSONArray res = new JSONArray();
        com.taiwanet.kebbi.solo.Body.ArmPoints p = new com.taiwanet.kebbi.solo.Body.ArmPoints();
        for (int i = 0; i < in.length(); i++) {
            float[] q = new float[Motors.COUNT + 1];
            for (int m = 1; m <= Motors.COUNT; m++) {
                q[m] = (float) in.getJSONArray(i).getDouble(m - 1);
            }
            JSONArray row = new JSONArray().put(lib.body.clearance(q));
            for (int side = 0; side < 2; side++) {
                lib.body.solve(side, Motors.armOf(q, side), p);
                for (float[] v : new float[][]{p.elbow, p.hand}) {
                    row.put(v[0]).put(v[1]).put(v[2]);
                }
            }
            res.put(row);
        }
        Files.write(new File(out).toPath(), res.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** 讀 16-bit PCM WAV（只支援標準 44 位元組檔頭），混成單聲道。 */
    static BeatTracker.Result beats(File wav) throws Exception {
        try (DataInputStream in = new DataInputStream(new FileInputStream(wav))) {
            byte[] all = new byte[(int) wav.length()];
            in.readFully(all);
            java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(all).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            int channels = b.getShort(22), rate = b.getInt(24);
            float[] pcm = new float[(all.length - 44) / 2 / channels];
            b.position(44);
            for (int i = 0; i < pcm.length; i++) {
                for (int c = 0; c < channels; c++) {
                    pcm[i] += b.getShort() / 32768f / channels;
                }
            }
            BeatTracker t = new BeatTracker(rate);
            t.feed(pcm, pcm.length);
            return t.finish();
        }
    }

    private static String read(String path) throws Exception {
        return new String(Files.readAllBytes(new File(path).toPath()), StandardCharsets.UTF_8);
    }
}
