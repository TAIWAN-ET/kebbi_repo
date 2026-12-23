package com.taiwanet.kebbi.solo;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.taiwanet.kebbi.solo.cli.SyntheticDancer;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/** 舞步辨識（子序列 DTW）。完整的 ROC 用 {@code ./gradlew :solo-core:moveBench}。 */
public class MoveRecognizerTest {

    /** 接近真人的合成舞者（雜訊、側身、幅度、偏差、忽快忽慢、手看不到），每支舞步各跳一次。 */
    @Test
    public void findsMovesInSyntheticDancers() throws Exception {
        Library lib = TestData.library();
        MoveRecognizer rec = new MoveRecognizer(lib);
        List<String> ids = new ArrayList<>();
        for (Library.Move m : lib.moves) {
            if (rec.recognizable(m)) {
                ids.add(m.id);
            }
        }
        assertTrue("可辨識的舞步只有 " + ids.size(), ids.size() >= 20);
        Random r = new Random(11);
        Collections.shuffle(ids, r);
        int detections = 0, correct = 0, found = 0;
        for (int i = 0; i < ids.size(); i += 4) {
            SyntheticDancer.Clip c = new SyntheticDancer(lib, SyntheticDancer.Style.realistic(), r.nextLong())
                    .clip(ids.subList(i, Math.min(ids.size(), i + 4)));
            List<MoveRecognizer.Hit> hits = rec.findHits(DancePlanner.observe(c.frames));
            for (SyntheticDancer.Label l : c.labels) {
                boolean hit = false;
                for (MoveRecognizer.Hit h : hits) {
                    hit |= l.moveId != null && l.moveId.equals(h.action.moveId) && overlaps(h.action, l);
                }
                found += hit ? 1 : 0;
            }
            for (MoveRecognizer.Hit h : hits) {
                detections++;
                for (SyntheticDancer.Label l : c.labels) {
                    if (h.action.moveId.equals(l.moveId) && overlaps(h.action, l)) {
                        correct++;
                        break;
                    }
                }
            }
        }
        float precision = correct / (float) detections, recall = found / (float) ids.size();
        assertTrue("精確率 " + precision, precision >= 0.9f);
        assertTrue("召回率 " + recall, recall >= 0.6f);
    }

    @Test
    public void improvisationIsRarelyAMove() throws Exception {
        Library lib = TestData.library();
        SyntheticDancer.Clip c = new SyntheticDancer(lib, SyntheticDancer.Style.realistic(), 5).improvisation(120000);
        List<MoveRecognizer.Hit> hits = new MoveRecognizer(lib).findHits(DancePlanner.observe(c.frames));
        assertTrue("2 分鐘即興誤判 " + hits.size() + " 次", hits.size() <= 2);
    }

    /** 速度在一次舞步裡忽快忽慢 ±15%：要認得出來，而且對出的拍子跟著人走。 */
    @Test
    public void followsTempoChanges() throws Exception {
        Library lib = TestData.library();
        Library.Move m = lib.move("side_open");
        float beatMs = 600f;
        Random r = new Random(3);
        List<PoseFrame> frames = new ArrayList<>();
        List<Float> truth = new ArrayList<>();
        float[] q = new float[Motors.COUNT + 1];
        float phase = 0f;
        for (int i = 0; i < 20; i++) {                       // 先站 2 秒
            frames.add(TestData.person(lib, Library.restPose(), i * 100L, 1.5f, r));
            truth.add(Float.NaN);
        }
        for (int i = 20; phase < m.beats * 3; i++) {
            m.sample(phase % m.beats, q);
            frames.add(TestData.person(lib, q, i * 100L, 1.5f, r));
            truth.add(phase % m.beats);
            float speed = 1f + 0.15f * (float) Math.sin(i * 100 / 1500f * 6.283f);
            phase += 100f / beatMs * speed;
        }
        List<MoveRecognizer.Hit> hits = new MoveRecognizer(lib).findHits(DancePlanner.observe(frames));
        assertTrue("沒有認出來", !hits.isEmpty());
        float worst = 0f;
        for (MoveRecognizer.Hit h : hits) {
            assertEquals("side_open", h.action.moveId);
            int from = h.action.fromMs / 100;
            for (int k = 0; k < h.beat.length; k++) {
                if (k > 0) {
                    assertTrue("拍子倒退", h.beat[k] >= h.beat[k - 1] - 1e-4f);
                }
                float t = truth.get(from + k);
                if (!Float.isNaN(t)) {
                    float d = Math.abs(h.beat[k] - t);
                    worst = Math.max(worst, Math.min(d, m.beats - d));
                }
            }
        }
        assertTrue("拍子最多差 " + worst + " 拍", worst <= 0.5f);
    }

    /** 只看得到一隻手：舞步主要在動的手看得到就要認得出來，看不到就不要亂猜。 */
    @Test
    public void usesTheVisibleArm() throws Exception {
        Library lib = TestData.library();
        MoveRecognizer rec = new MoveRecognizer(lib);
        for (int hidden = 0; hidden < 2; hidden++) {
            List<PoseFrame> f = TestData.dance(lib, "wave_hi_l", 100, 3, 1.5f);
            int wrist = hidden == Motors.LEFT ? PoseFrame.L_WRIST : PoseFrame.R_WRIST;
            int elbow = hidden == Motors.LEFT ? PoseFrame.L_ELBOW : PoseFrame.R_ELBOW;
            for (PoseFrame p : f) {
                p.score[wrist] = 0f;
                p.score[elbow] = 0f;
            }
            int found = 0;
            for (MoveRecognizer.Hit h : rec.findHits(DancePlanner.observe(f))) {
                found += h.action.moveId.equals("wave_hi_l") ? 1 : 0;
            }
            if (hidden == Motors.RIGHT) {
                assertTrue("揮的是左手，右手看不到也該認得", found > 0);
            } else {
                assertEquals("揮的左手看不到，不該認成 wave_hi_l", 0, found);
            }
        }
    }

    private static boolean overlaps(Timeline.Action h, SyntheticDancer.Label l) {
        return Math.min(h.toMs, l.toMs) - Math.max(h.fromMs, l.fromMs) >= 0.5f * (h.toMs - h.fromMs);
    }
}
