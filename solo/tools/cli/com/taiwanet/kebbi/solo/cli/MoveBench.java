package com.taiwanet.kebbi.solo.cli;

import com.taiwanet.kebbi.solo.DancePlanner;
import com.taiwanet.kebbi.solo.Library;
import com.taiwanet.kebbi.solo.MoveRecognizer;
import com.taiwanet.kebbi.solo.Observation;
import com.taiwanet.kebbi.solo.PoseFile;
import com.taiwanet.kebbi.solo.Timeline;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * 舞步辨識的 ROC：用合成資料決定門檻，再用另一批合成資料（不同亂數種子）驗收。
 *
 * <pre>
 *   java -cp ... com.taiwanet.kebbi.solo.cli.MoveBench library.json [--rounds 6] [--real pose.json ...] [--md out.md]
 * </pre>
 *
 * <p>指標：
 * <ul>
 *   <li>精確率 = 認出來的段落裡，舞步和時間都對的比例（和標註重疊超過一半才算時間對）。</li>
 *   <li>召回率 = 每一次「照著舞步跳 2 到 4 次」裡，至少認出一次的比例。</li>
 *   <li>誤判／分鐘 = 只有即興動作的片段裡，每分鐘認出幾次舞步（全部都是誤判）。</li>
 * </ul>
 * 驗收目標（計畫第 11 項）：精確率 ≥ 90% 時召回率 ≥ 70%，即興每分鐘誤判 ≤ 1 次。
 */
public final class MoveBench {

    private static final float LOWEST = 0.3f;

    /** 一批資料：每個片段的候選與標註。 */
    private static final class Set {
        final List<List<MoveRecognizer.Hit>> candidates = new ArrayList<>();
        final List<List<SyntheticDancer.Label>> labels = new ArrayList<>();
        final List<List<Timeline.Action>> legacy = new ArrayList<>();
        float improvMinutes;
        final List<List<MoveRecognizer.Hit>> improv = new ArrayList<>();
        final List<List<Timeline.Action>> legacyImprov = new ArrayList<>();
    }

    private static final class Score {
        int detections, correct, performances, found;
        float falseAlarmsPerMin;
        final Map<String, Integer> confusions = new TreeMap<>();

        float precision() {
            return detections == 0 ? 1f : correct / (float) detections;
        }

        float recall() {
            return performances == 0 ? 0f : found / (float) performances;
        }
    }

    public static void main(String[] a) throws Exception {
        Library lib = Library.parse(MoveReport.read(a[0]));
        int rounds = 6;
        List<String> real = new ArrayList<>();
        String md = null;
        for (int i = 1; i < a.length; i++) {
            if (a[i].equals("--rounds")) {
                rounds = Integer.parseInt(a[++i]);
            } else if (a[i].equals("--md")) {
                md = a[++i];
            } else if (a[i].equals("--real")) {
                while (i + 1 < a.length && !a[i + 1].startsWith("--")) {
                    real.add(a[++i]);
                }
            }
        }
        MoveRecognizer rec = new MoveRecognizer(lib);
        List<String> ids = new ArrayList<>();
        for (Library.Move m : lib.moves) {
            if (rec.recognizable(m)) {
                ids.add(m.id);
            }
        }
        StringBuilder out = new StringBuilder();
        out.append(String.format(Locale.US, "辨識的舞步：%d 支（%s）%n%n", ids.size(), String.join(", ", ids)));
        MoveReport.Legacy legacy = new MoveReport.Legacy(lib);

        for (String styleName : new String[]{"realistic", "clean"}) {
            SyntheticDancer.Style style = styleName.equals("clean")
                    ? SyntheticDancer.Style.clean() : SyntheticDancer.Style.realistic();
            Set tune = build(lib, rec, legacy, style, ids, rounds, 1);
            Set test = build(lib, rec, legacy, style, ids, rounds, 1001);
            out.append(String.format(Locale.US, "## 合成資料：%s%n%n", styleName.equals("clean") ? "乾淨（幾乎沒雜訊）" : "接近真人"));
            out.append(String.format(Locale.US, "調門檻用 %d 段舞步、即興 %.0f 分鐘；驗收用另一批同樣多的資料。%n%n",
                    count(tune), tune.improvMinutes));
            if (styleName.equals("realistic")) {
                out.append("| 門檻 | 精確率 | 召回率 | 即興誤判／分 |\n|---|---|---|---|\n");
                float pick = Float.NaN;
                for (float th = 0.30f; th <= 0.901f; th += 0.02f) {
                    Score s = evaluate(tune, th);
                    out.append(String.format(Locale.US, "| %.2f | %.1f%% | %.1f%% | %.2f |%n", th,
                            100f * s.precision(), 100f * s.recall(), s.falseAlarmsPerMin));
                    if (Float.isNaN(pick) && s.precision() >= 0.9f && s.falseAlarmsPerMin <= 1f) {
                        pick = th;
                    }
                }
                out.append(String.format(Locale.US, "%n滿足「精確率 ≥ 90%%、誤判 ≤ 1 次／分」的最低門檻：%s（程式目前用 %.2f）%n%n",
                        Float.isNaN(pick) ? "沒有" : String.format(Locale.US, "%.2f", pick), MoveRecognizer.MIN_SCORE));
            }
            Score s = evaluate(test, MoveRecognizer.MIN_SCORE);
            Score old = evaluateLegacy(test);
            out.append(String.format(Locale.US, "驗收資料，門檻 %.2f：%n%n| | 精確率 | 召回率 | 即興誤判／分 |%n|---|---|---|---|%n",
                    MoveRecognizer.MIN_SCORE));
            out.append(String.format(Locale.US, "| 新版（DTW） | %.1f%% | %.1f%% | %.2f |%n", 100f * s.precision(), 100f * s.recall(),
                    s.falseAlarmsPerMin));
            out.append(String.format(Locale.US, "| 舊版（等速） | %.1f%% | %.1f%% | %.2f |%n%n", 100f * old.precision(),
                    100f * old.recall(), old.falseAlarmsPerMin));
            if (!s.confusions.isEmpty()) {
                out.append("新版認錯的舞步（標註 → 認成，次數）：");
                for (Map.Entry<String, Integer> e : s.confusions.entrySet()) {
                    out.append(e.getKey()).append(' ').append(e.getValue()).append("；");
                }
                out.append("\n\n");
            }
        }
        if (!real.isEmpty()) {
            out.append(String.format(Locale.US, "## 真實影片（即興舞，沒有標註）%n%n門檻 %.2f%n%n| 影片 | 長度 | 新版命中 | 舊版命中 |%n|---|---|---|---|%n",
                    MoveRecognizer.MIN_SCORE));
            for (String path : real) {
                List<Observation> obs = DancePlanner.observe(PoseFile.parse(MoveReport.read(path)).frames);
                List<MoveRecognizer.Hit> hits = rec.findHits(obs);
                StringBuilder hs = new StringBuilder();
                for (MoveRecognizer.Hit h : hits) {
                    hs.append(String.format(Locale.US, "%s %.1f–%.1f s（%.2f）；", h.action.moveId,
                            h.action.fromMs / 1000f, h.action.toMs / 1000f, h.action.score));
                }
                out.append(String.format(Locale.US, "| %s | %.1f s | %d %s | %d |%n",
                        new File(path).getName().replace(".json", ""), obs.size() * DancePlanner.STEP_MS / 1000f,
                        hits.size(), hs, legacy.find(obs).size()));
            }
        }
        System.out.print(out);
        if (md != null) {
            Files.write(new File(md).toPath(), out.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    private static int count(Set s) {
        int n = 0;
        for (List<SyntheticDancer.Label> l : s.labels) {
            for (SyntheticDancer.Label x : l) {
                n += x.moveId != null ? 1 : 0;
            }
        }
        return n;
    }

    /** 每一輪把所有舞步洗牌後每 4 支排成一段；另加 10 段 1 分鐘的即興。 */
    private static Set build(Library lib, MoveRecognizer rec, MoveReport.Legacy legacy, SyntheticDancer.Style style,
                             List<String> ids, int rounds, long seed) {
        Set s = new Set();
        Random r = new Random(seed);
        for (int round = 0; round < rounds; round++) {
            List<String> order = new ArrayList<>(ids);
            Collections.shuffle(order, r);
            for (int i = 0; i < order.size(); i += 4) {
                SyntheticDancer.Clip c = new SyntheticDancer(lib, style, r.nextLong())
                        .clip(order.subList(i, Math.min(order.size(), i + 4)));
                List<Observation> obs = DancePlanner.observe(c.frames);
                s.candidates.add(rec.candidates(obs, LOWEST));
                s.legacy.add(legacy.find(obs));
                s.labels.add(c.labels);
            }
        }
        for (int i = 0; i < 10; i++) {
            SyntheticDancer.Clip c = new SyntheticDancer(lib, style, r.nextLong()).improvisation(60000);
            List<Observation> obs = DancePlanner.observe(c.frames);
            s.improv.add(rec.candidates(obs, LOWEST));
            s.legacyImprov.add(legacy.find(obs));
            s.improvMinutes += obs.size() * DancePlanner.STEP_MS / 60000f;
        }
        return s;
    }

    private static Score evaluate(Set set, float threshold) {
        List<List<Timeline.Action>> hits = new ArrayList<>(), improv = new ArrayList<>();
        for (List<MoveRecognizer.Hit> c : set.candidates) {
            hits.add(actions(MoveRecognizer.select(c, threshold)));
        }
        for (List<MoveRecognizer.Hit> c : set.improv) {
            improv.add(actions(MoveRecognizer.select(c, threshold)));
        }
        return score(set, hits, improv);
    }

    private static Score evaluateLegacy(Set set) {
        return score(set, set.legacy, set.legacyImprov);
    }

    private static List<Timeline.Action> actions(List<MoveRecognizer.Hit> hits) {
        List<Timeline.Action> out = new ArrayList<>();
        for (MoveRecognizer.Hit h : hits) {
            out.add(h.action);
        }
        return out;
    }

    private static Score score(Set set, List<List<Timeline.Action>> hits, List<List<Timeline.Action>> improv) {
        Score s = new Score();
        for (int c = 0; c < hits.size(); c++) {
            List<SyntheticDancer.Label> labels = set.labels.get(c);
            boolean[] found = new boolean[labels.size()];
            for (Timeline.Action h : hits.get(c)) {
                s.detections++;
                boolean ok = false;
                String overlapped = null;
                for (int k = 0; k < labels.size(); k++) {
                    SyntheticDancer.Label l = labels.get(k);
                    int overlap = Math.min(h.toMs, l.toMs) - Math.max(h.fromMs, l.fromMs);
                    if (l.moveId == null || overlap < 0.5f * (h.toMs - h.fromMs)) {
                        continue;
                    }
                    if (l.moveId.equals(h.moveId)) {
                        ok = true;
                        found[k] = true;
                    } else {
                        overlapped = l.moveId;
                    }
                }
                s.correct += ok ? 1 : 0;
                if (!ok && overlapped != null) {
                    s.confusions.merge(overlapped + "→" + h.moveId, 1, Integer::sum);
                }
            }
            for (int k = 0; k < labels.size(); k++) {
                if (labels.get(k).moveId != null) {
                    s.performances++;
                    s.found += found[k] ? 1 : 0;
                }
            }
        }
        int fa = 0;
        for (List<Timeline.Action> h : improv) {
            fa += h.size();
        }
        s.falseAlarmsPerMin = fa / set.improvMinutes;
        return s;
    }
}
