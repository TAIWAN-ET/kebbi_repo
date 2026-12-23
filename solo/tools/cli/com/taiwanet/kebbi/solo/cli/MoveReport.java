package com.taiwanet.kebbi.solo.cli;

import com.taiwanet.kebbi.solo.Body;
import com.taiwanet.kebbi.solo.DancePlanner;
import com.taiwanet.kebbi.solo.Library;
import com.taiwanet.kebbi.solo.Motors;
import com.taiwanet.kebbi.solo.MoveRecognizer;
import com.taiwanet.kebbi.solo.Observation;
import com.taiwanet.kebbi.solo.PoseFile;
import com.taiwanet.kebbi.solo.Timeline;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 舞步辨識的分數表：每支舞步在每支影片裡「最像的那一段」有幾分。
 * 用來判斷沒認出來是差一點（調門檻）還是完全不像（換演算法）。
 *
 * <pre>
 *   java -cp ... com.taiwanet.kebbi.solo.cli.MoveReport library.json pose1.json [pose2.json ...] [--md out.md]
 * </pre>
 *
 * <p>每格是「舊版／新版」的最高分：
 * <ul>
 *   <li>舊版 = 2026-12 以前的 {@code MoveRecognizer}（等速硬套、門檻 0.6），但拿掉早退與「看不到超過 1/4 就放棄」，
 *       才看得出差多少。看不到的取樣照舊扣分。</li>
 *   <li>新版 = 目前的 {@link MoveRecognizer}（子序列 DTW），不管門檻與看得到的比例，取最高分。</li>
 * </ul>
 */
public final class MoveReport {

    public static void main(String[] a) throws Exception {
        Library lib = Library.parse(read(a[0]));
        List<String> names = new ArrayList<>();
        List<List<Observation>> videos = new ArrayList<>();
        String md = null;
        for (int i = 1; i < a.length; i++) {
            if (a[i].equals("--md")) {
                md = a[++i];
                continue;
            }
            names.add(new File(a[i]).getName().replaceAll("\\.json$", ""));
            videos.add(DancePlanner.observe(PoseFile.parse(read(a[i])).frames));
        }
        StringBuilder out = new StringBuilder();
        out.append(String.format(Locale.US, "舊版門檻 %.2f，新版門檻 %.2f。格內：舊版最高分 / 新版最高分（新版括號內是看得到手臂的比例）%n%n",
                Legacy.MIN_SCORE, MoveRecognizer.MIN_SCORE));
        out.append("| 舞步 |");
        for (String n : names) {
            out.append(' ').append(n).append(" |");
        }
        out.append("\n|---|");
        for (int i = 0; i < names.size(); i++) {
            out.append("---|");
        }
        out.append('\n');
        List<Map<String, MoveRecognizer.Hit>> fresh = new ArrayList<>();
        for (List<Observation> obs : videos) {
            fresh.add(new MoveRecognizer(lib).best(obs));
        }
        Legacy legacy = new Legacy(lib);
        for (Library.Move m : lib.moves) {
            out.append("| ").append(m.id).append(" |");
            for (int v = 0; v < videos.size(); v++) {
                float old = legacy.best(m, videos.get(v));
                MoveRecognizer.Hit h = fresh.get(v).get(m.id);
                String o = Float.isNaN(old) ? "–" : String.format(Locale.US, "%.2f", old);
                String n = h == null ? "–" : String.format(Locale.US, "%.2f (%.0f%%)", h.action.score, h.coverage * 100f);
                out.append(' ').append(o).append(" / ").append(n).append(" |");
            }
            out.append('\n');
        }
        out.append("\n| 影片 | 長度 | 看得到上臂 | 看得到前臂 | 舊版命中 | 新版命中 |\n|---|---|---|---|---|---|\n");
        for (int v = 0; v < videos.size(); v++) {
            List<Observation> obs = videos.get(v);
            int arm = 0, fore = 0;
            for (Observation o : obs) {
                for (int s = 0; s < 2; s++) {
                    arm += o.armOk[s] ? 1 : 0;
                    fore += o.armOk[s] && o.foreOk[s] ? 1 : 0;
                }
            }
            int oldHits = 0;
            for (Library.Move m : lib.moves) {
                oldHits += legacy.best(m, obs) >= Legacy.MIN_SCORE && legacy.passes(m, obs) ? 1 : 0;
            }
            List<MoveRecognizer.Hit> hits = new MoveRecognizer(lib).findHits(obs);
            StringBuilder hs = new StringBuilder();
            for (MoveRecognizer.Hit h : hits) {
                hs.append(String.format(Locale.US, "%s %.1f–%.1fs %.2f; ", h.action.moveId,
                        h.action.fromMs / 1000f, h.action.toMs / 1000f, h.action.score));
            }
            out.append(String.format(Locale.US, "| %s | %.1f s | %.0f%% | %.0f%% | %d | %d %s|%n", names.get(v),
                    obs.size() * DancePlanner.STEP_MS / 1000f, 50f * arm / obs.size(), 50f * fore / obs.size(),
                    oldHits, hits.size(), hits.isEmpty() ? "" : "（" + hs.toString().trim() + "）"));
        }
        System.out.print(out);
        if (md != null) {
            Files.write(new File(md).toPath(), out.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    static String read(String path) throws Exception {
        return new String(Files.readAllBytes(new File(path).toPath()), StandardCharsets.UTF_8);
    }

    /** 舊版演算法（commit 50701e2 的 MoveRecognizer），只留計分，給分數表對照用。 */
    static final class Legacy {
        static final float MIN_SCORE = 0.6f;
        private static final int STEP_MS = 100;
        private static final float MIN_BEAT_S = 0.35f, MAX_BEAT_S = 1.05f, TEMPO_RATIO = 1.12f;
        private static final float MIN_VARIANCE = 0.045f;
        private final Library lib;

        Legacy(Library lib) {
            this.lib = lib;
        }

        /** 不早退、不因看不到而放棄的最高分；舞步太小（不辨識）時回傳 NaN。 */
        float best(Library.Move move, List<Observation> obs) {
            return scan(move, obs, false);
        }

        /** 舊版實際上會不會命中（含早退與看不到 1/4 就放棄）。 */
        boolean passes(Library.Move move, List<Observation> obs) {
            return scan(move, obs, true) >= MIN_SCORE;
        }

        /** 舊版的辨識結果（含早退、看不到就放棄、門檻 0.6），不重疊、依時間排序。 */
        List<Timeline.Action> find(List<Observation> obs) {
            List<Timeline.Action> hits = new ArrayList<>();
            for (Library.Move move : lib.moves) {
                for (float beat = MIN_BEAT_S; beat <= MAX_BEAT_S; beat *= TEMPO_RATIO) {
                    int n = Math.round(move.beats * beat * 1000f / STEP_MS) + 1;
                    if (n < 8 || n > obs.size() || 60f / beat > move.maxBpm * 1.3f) {
                        continue;
                    }
                    float[][] p = pattern(move, n);
                    float var = variance(p);
                    if (var < MIN_VARIANCE) {
                        continue;
                    }
                    for (int at = 0; at + n <= obs.size(); at++) {
                        float s = score(p, var, obs, at, true);
                        if (s >= MIN_SCORE) {
                            hits.add(new Timeline.Action(at * STEP_MS, (at + n - 1) * STEP_MS, move.id, s));
                        }
                    }
                }
            }
            Collections.sort(hits, new Comparator<Timeline.Action>() {
                @Override
                public int compare(Timeline.Action a, Timeline.Action b) {
                    return Float.compare(b.score * (float) Math.sqrt(b.toMs - b.fromMs),
                            a.score * (float) Math.sqrt(a.toMs - a.fromMs));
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
            return out;
        }

        private float scan(Library.Move move, List<Observation> obs, boolean strict) {
            float best = Float.NaN;
            for (float beat = MIN_BEAT_S; beat <= MAX_BEAT_S; beat *= TEMPO_RATIO) {
                int n = Math.round(move.beats * beat * 1000f / STEP_MS) + 1;
                if (n < 8 || n > obs.size() || 60f / beat > move.maxBpm * 1.3f) {
                    continue;
                }
                float[][] p = pattern(move, n);
                float var = variance(p);
                if (var < MIN_VARIANCE) {
                    continue;
                }
                for (int at = 0; at + n <= obs.size(); at++) {
                    float s = score(p, var, obs, at, strict);
                    best = Float.isNaN(best) ? s : Math.max(best, s);
                }
            }
            return best;
        }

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

        private static float score(float[][] p, float variance, List<Observation> obs, int at, boolean strict) {
            float err = 0f, limit = (1f - MIN_SCORE) * variance * p.length;
            int missing = 0;
            for (int i = 0; i < p.length; i++) {
                Observation o = obs.get(at + i);
                for (int side = 0; side < 2; side++) {
                    if (!o.armOk[side] || !o.foreOk[side]) {
                        missing++;
                        err += variance / 2f;
                        continue;
                    }
                    for (int k = 0; k < 4; k++) {
                        float d = p[i][side * 4 + k] - o.arm[side][k];
                        err += d * d;
                    }
                }
                if (strict && (err > limit || missing > p.length / 4)) {
                    return 0f;
                }
            }
            return 1f - err / (variance * p.length);
        }
    }
}
