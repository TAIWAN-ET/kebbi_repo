package com.taiwanet.kebbi.solo;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

public class CoreTest {

    private static final List<FaceTrack.Sample> NO_FACE = Collections.emptyList();

    @Test
    public void motorSpeedTableInverts() throws Exception {
        Library lib = TestData.library();
        for (int m = 1; m <= Motors.COUNT; m++) {
            Motors.Spec s = lib.motors.get(m);
            for (float v = s.actual(s.minCmd); v < s.maxActual(); v += 7f) {
                assertEquals(s.name, v, s.actual(s.command(v)), 0.5f);
            }
            assertEquals(s.maxCmd, s.command(999f), 0f);
        }
    }

    @Test
    public void matchingRecoversArmDirection() throws Exception {
        Library lib = TestData.library();
        PoseMatcher matcher = new PoseMatcher(lib);
        Random r = new Random(1);
        float[] d = new float[6], e = new float[6];
        for (int i = 0; i < 200; i++) {
            float[] j = lib.armPoses.get(r.nextInt(lib.armPoses.size())).joints;
            float[] q = Library.restPose();
            Motors.setArm(q, Motors.LEFT, j);
            lib.body.directions(Motors.LEFT, j, new Body.ArmPoints(), d);
            Observation o = new Observation(0);
            o.arm[0] = new float[]{d[0], d[1], d[3], d[4]};
            o.armOk[0] = o.foreOk[0] = true;
            lib.body.directions(Motors.LEFT, matcher.nearest(o, Motors.LEFT, j), new Body.ArmPoints(), e);
            assertEquals(d[0], e[0], 0.12f);
            assertEquals(d[1], e[1], 0.12f);
            assertEquals(d[3], e[3], 0.12f);
            assertEquals(d[4], e[4], 0.12f);
        }
    }

    @Test
    public void recognizesLibraryMoves() throws Exception {
        Library lib = TestData.library();
        for (String id : new String[]{"wave_both", "side_open", "disco_l", "disco_r", "pump_up", "robot"}) {
            List<PoseFrame> f = TestData.dance(lib, id, 100, 2, 1.5f);
            DancePlanner.Result r = new DancePlanner(lib).plan(f, NO_FACE, new DancePlanner.Options());
            int inside = 0;
            for (Timeline.Action a : r.timeline.actions) {
                assertEquals(id, a.moveId);
                inside += a.toMs - a.fromMs;
            }
            float length = lib.move(id).beats * 600f * 2;
            assertTrue(id + " 只認出 " + inside + " / " + length + " ms", inside > 0.45f * length);
        }
    }

    @Test
    public void standingStillIsNotADance() throws Exception {
        Library lib = TestData.library();
        Random r = new Random(3);
        List<PoseFrame> f = new ArrayList<>();
        for (int t = 0; t < 10000; t += 100) {
            f.add(TestData.person(lib, Library.restPose(), t, 1.5f, r));
        }
        DancePlanner.Result p = new DancePlanner(lib).plan(f, NO_FACE, new DancePlanner.Options());
        assertEquals(0, p.timeline.actions.size());
        assertTrue("站著不動卻送了 " + p.timeline.cmds.size() + " 個指令", p.timeline.cmds.size() < 25);
    }

    @Test
    public void planStaysInLimitsAndClear() throws Exception {
        Library lib = TestData.library();
        for (String id : new String[]{"clap_front", "twist", "punch_alt", "cheer"}) {
            DancePlanner.Result r = new DancePlanner(lib).plan(
                    TestData.dance(lib, id, 140, 4, 2f), NO_FACE, new DancePlanner.Options());
            assertTrue(id + " 間隙 " + r.minClearanceMm, r.minClearanceMm >= 0f);
            assertTrue(id + " 落後 " + r.lagMs, Math.abs(r.lagMs) <= 60);
            int last = -Timeline.LEAD_MS;      // 開頭的指令可以比 0 早送
            for (Timeline.Cmd c : r.timeline.cmds) {
                Motors.Spec s = lib.motors.get(c.motor);
                assertTrue(c.deg >= s.min && c.deg <= s.max);
                assertTrue(c.speed >= s.minCmd && c.speed <= s.maxCmd);
                assertTrue(c.tMs >= last);
                last = c.tMs;
            }
        }
    }

    @Test
    public void followsFastDancerAndSlowRateStretchesEverything() throws Exception {
        Library lib = TestData.library();
        DancePlanner p = new DancePlanner(lib);
        List<PoseFrame> f = TestData.dance(lib, "arm_wave", 160, 10, 1f);
        DancePlanner.Options opt = new DancePlanner.Options();
        DancePlanner.Result normal = p.plan(f, NO_FACE, opt);
        assertEquals(1f, normal.timeline.rate, 0f);
        assertTrue("差 " + normal.shapeDeg, normal.shapeDeg < 12f);
        opt.rate = 0.8f;
        DancePlanner.Result slow = p.plan(f, NO_FACE, opt);
        assertEquals(normal.timeline.durationMs / 0.8f, slow.timeline.durationMs, 100f);
        assertTrue("差 " + slow.shapeDeg, slow.shapeDeg < 12f);
    }

    @Test
    public void safetyPushesCollidingPoseApart() throws Exception {
        Library lib = TestData.library();
        float[] q = Library.restPose();
        Motors.setArm(q, Motors.LEFT, new float[]{-75, -70, 3, -30});
        Motors.setArm(q, Motors.RIGHT, new float[]{-75, -70, 3, -30});
        assertTrue(lib.body.clearance(q) < 0f);
        new Safety(lib).resolve(q, Safety.MARGIN);
        assertTrue(lib.body.clearance(q) >= Safety.MARGIN);
    }

    @Test
    public void timelineRoundTrips() throws Exception {
        Library lib = TestData.library();
        Choreographer.Dance d = Choreographer.showcase(lib, 100);
        Timeline a = new DancePlanner(lib).fromTrack(d.track, d.actions,
                Collections.singletonList(new Timeline.Face(500, "happy"))).timeline;
        Timeline b = Timeline.parse(a.toJson());
        assertEquals(a.cmds.size(), b.cmds.size());
        assertEquals(a.toJson(), b.toJson());
        assertEquals(lib.moves.size(), b.actions.size());
    }

    @Test
    public void findsBeats() {
        for (float bpm : new float[]{84, 100, 128, 150}) {
            int rate = 22050;
            float[] pcm = new float[rate * 20];
            Random r = new Random(5);
            float period = 60f / bpm * rate;
            for (int i = 0; i < pcm.length; i++) {
                float since = i % period, beat = (float) Math.floor(i / period);
                float kick = (float) (Math.exp(-since / 1500) * Math.sin(2 * Math.PI * 60 * since / rate));
                float hat = (float) (Math.exp(-((i + period / 2) % period) / 300) * r.nextGaussian() * 0.15);
                pcm[i] = kick * (beat % 4 == 0 ? 0.9f : 0.6f) + hat + (float) r.nextGaussian() * 0.02f;
            }
            BeatTracker t = new BeatTracker(rate);
            t.feed(pcm, pcm.length);
            BeatTracker.Result b = t.finish();
            assertNotNull(b);
            assertEquals(bpm, b.bpm, bpm * 0.02f);
            float off = b.beats[10] % (60000f / bpm);
            off = Math.min(off, 60000f / bpm - off);
            assertTrue(bpm + " BPM 拍點偏 " + off + " ms", off < 40);
        }
    }

    @Test
    public void silenceHasNoBeat() {
        BeatTracker t = new BeatTracker(22050);
        t.feed(new float[22050 * 10], 22050 * 10);
        assertNull(t.finish());
    }

    @Test
    public void choreographyFollowsTempoAndEndsWithBow() throws Exception {
        Library lib = TestData.library();
        BeatTracker.Result m = new BeatTracker.Result();
        m.bpm = 170;
        m.beats = new int[100];
        m.energy = new float[100];
        for (int i = 0; i < 100; i++) {
            m.beats[i] = 300 + Math.round(i * 60000f / 170);
            m.energy[i] = i < 50 ? 0.3f : 0.9f;
        }
        Choreographer.Dance d = new Choreographer(lib, 1).compose(m);
        assertEquals("bow", d.actions.get(d.actions.size() - 1).moveId);
        for (int i = 1; i < d.actions.size(); i++) {
            assertTrue(!d.actions.get(i).moveId.equals(d.actions.get(i - 1).moveId));
        }
        DancePlanner.Result r = new DancePlanner(lib).fromTrack(d.track, d.actions, d.faces);
        assertTrue("落後 " + r.lagMs, Math.abs(r.lagMs) <= 60);
        assertTrue(r.minClearanceMm >= 0f);
    }

    @Test
    public void faceDoesNotFlicker() {
        List<FaceTrack.Sample> s = new ArrayList<>();
        for (int t = 0; t < 10000; t += 200) {
            boolean smile = t >= 3000 && t < 7000 && t != 5000 || t == 1000;
            s.add(new FaceTrack.Sample(t, new float[]{0, smile ? 0.9f : 0f, 0, 0, 0}));
        }
        List<Timeline.Face> f = FaceTrack.events(s);
        assertEquals(2, f.size());
        assertEquals("happy", f.get(0).expression);
        assertEquals(3000, f.get(0).tMs, 400);
        assertEquals("neutral", f.get(1).expression);
    }

    @Test
    public void liveModeFollowsAndStaysClear() throws Exception {
        Library lib = TestData.library();
        LivePlanner live = new LivePlanner(lib);
        List<Timeline.Cmd> all = new ArrayList<>();
        for (PoseFrame f : TestData.dance(lib, "clap_front", 60, 6, 2f)) {
            all.addAll(live.next(f, f.tMs + 80));
        }
        assertTrue(all.size() > 20);
        JointTrack t = new TimelinePlanner(lib).simulate(Library.restPose(), all, 20, 800);
        float worst = 1f;
        for (float[] q : t.q) {
            worst = Math.min(worst, lib.body.clearance(q));
        }
        assertTrue("間隙 " + worst * 1000 + " mm", worst >= 0f);
        for (Timeline.Cmd c : all) {
            assertTrue(c.speed <= LivePlanner.SPEED_CAP);
        }
    }

    @Test
    public void motorModelApproachesTargetSlowlyAtTheEnd() throws Exception {
        Motors.Spec m = TestData.library().motors.get(6);
        // 從 0 轉到 -60：起動延遲後等速，最後幾度指數趨近，要比等速模型晚到
        java.util.List<Timeline.Cmd> one = new ArrayList<>();
        one.add(new Timeline.Cmd(0, 6, -60f, 200f));
        float[] a = MotorSim.run(m, 0f, one, 10, 200);
        assertEquals(0f, a[m.delayMs / 10 - 1], 0.01f);
        int t90 = 0, t99 = 0;
        while (a[t90] > -54f) {
            t90++;
        }
        while (a[t99] > -59.4f) {
            t99++;
        }
        float cruise = 60f / m.actual(200f) * 1000f;
        assertEquals("90% 在 " + t90 * 10 + " ms", m.delayMs + cruise, t90 * 10, 60f);
        assertTrue("99% 在 " + t99 * 10 + " ms", t99 * 10 > m.delayMs + cruise + 150);
        // 指令可以早於 0：時間 0 時已經在動了
        one.set(0, new Timeline.Cmd(-Timeline.LEAD_MS, 6, -60f, 200f));
        float[] early = MotorSim.run(m, 0f, one, 10, 10);
        assertTrue("時間 0 時 " + early[0], early[0] < -5f);
    }

    @Test
    public void liveModeKeepsResendingWhilePersonIsThere() throws Exception {
        Library lib = TestData.library();
        float[] up = Library.restPose();
        Motors.setArm(up, Motors.LEFT, new float[]{0, -90, 60, -60});
        int[] counts = new int[2];
        for (int k = 0; k < 2; k++) {
            LivePlanner.Options opt = new LivePlanner.Options();
            opt.keepAliveMs = k == 0 ? 0 : 300;
            LivePlanner live = new LivePlanner(lib, opt);
            for (int t = 0; t < 3000; t += 50) {
                counts[k] += live.next(TestData.person(lib, up, t, 1f, new Random(t)), t + 70).size();
            }
        }
        // 站著不動時：重送的指令比較多（關鍵點雜訊本身也會觸發一些指令）
        assertTrue(counts[0] + " / " + counts[1], counts[1] > counts[0] + 20);
    }

    @Test
    public void liveModeReturnsToRestWhenPersonLeaves() throws Exception {
        Library lib = TestData.library();
        LivePlanner live = new LivePlanner(lib);
        float[] up = Library.restPose(), last = Library.restPose();
        Motors.setArm(up, Motors.LEFT, new float[]{0, -90, 60, -60});
        for (int t = 0; t < 6000; t += 100) {
            PoseFrame f = t < 2000 ? TestData.person(lib, up, t, 1f, new Random(t)) : new PoseFrame(t);
            for (Timeline.Cmd c : live.next(f, t + 60)) {
                last[c.motor] = c.deg;
            }
            if (t == 1900) {
                assertTrue("右手應該跟著舉起（鏡像）", last[5] > 40f);
            }
        }
        assertEquals(Library.restPose()[5], last[5], 6f);
    }

    @Test
    public void transitionBetweenAnyPosesNeverCollides() throws Exception {
        Library lib = TestData.library();
        DancePlanner p = new DancePlanner(lib);
        for (int i = 0; i + 1 < lib.moves.size(); i++) {
            float[] a = lib.moves.get(i).keys.get(0).q, b = lib.moves.get(i + 1).keys.get(1).q;
            Timeline t = p.transition(a, b);
            JointTrack run = new TimelinePlanner(lib).simulate(t.start, t.cmds, 20, t.durationMs / 20 + 25);
            for (float[] q : run.q) {
                assertTrue(lib.body.clearance(q) >= 0f);
            }
            for (int m = 1; m <= Motors.COUNT; m++) {
                assertEquals("馬達 " + m, b[m], run.q[run.q.length - 1][m], 4f);
            }
        }
    }

    @Test
    public void poseFileRoundTrip() throws Exception {
        PoseFile a = new PoseFile("test");
        a.frames.addAll(TestData.dance(TestData.library(), "cheer", 110, 1, 1f));
        a.faces.add(new FaceTrack.Sample(0, new float[]{0f, 0.5f, 0f, 0f, 0f}));
        a.faces.add(new FaceTrack.Sample(300, null));
        PoseFile b = PoseFile.parse(a.toJson());
        assertEquals(a.frames.size(), b.frames.size());
        assertEquals(a.frames.get(3).x[9], b.frames.get(3).x[9], 0.06f);
        assertEquals(0.5f, b.faces.get(0).scores[1], 0.001f);
        assertTrue(b.faces.get(1).scores == null);
    }

    /** 4×2 的畫面，左半紅、右半藍；順時針轉 90 度後紅色在上面。 */
    @Test
    public void yuvSamplingHandlesColorAndRotation() {
        java.nio.ByteBuffer y = java.nio.ByteBuffer.allocate(8), u = java.nio.ByteBuffer.allocate(2),
                v = java.nio.ByteBuffer.allocate(2);
        for (int i = 0; i < 8; i++) {
            y.put(i, (byte) (i % 4 < 2 ? 82 : 41));
        }
        u.put(0, (byte) 90).put(1, (byte) 240);
        v.put(0, (byte) 240).put(1, (byte) 110);
        int[] px = new int[16];
        new YuvFrame(y, 4, 1, u, v, 2, 1, 0, 0, 4, 2, 0).sample(2f, 1f, 4f, 4, px);
        assertEquals(0xFF000000, px[0]);
        assertColor(255, 0, 0, px[4]);
        assertColor(0, 0, 255, px[7]);
        new YuvFrame(y, 4, 1, u, v, 2, 1, 0, 0, 4, 2, 90).sample(1f, 2f, 4f, 4, px);
        assertColor(255, 0, 0, px[1]);
        assertColor(0, 0, 255, px[13]);
    }

    @Test
    public void rgbSamplingAveragesAndPads() {
        int red = 0xFFFF0000, blue = 0xFF0000FF;
        int[] src = {red, red, blue, blue, red, red, blue, blue}, px = new int[4];
        new RgbFrame(src, 4, 2).sample(2f, 1f, 4f, 2, px);      // 上下各補一列黑
        assertColor(127, 0, 0, px[0]);
        assertColor(0, 0, 127, px[3]);
        new RgbFrame(src, 4, 2).sample(3f, 1f, 2f, 2, px);
        assertColor(0, 0, 255, px[0]);
    }

    private static void assertColor(int r, int g, int b, int argb) {
        assertEquals(r, argb >> 16 & 255, 4);
        assertEquals(g, argb >> 8 & 255, 4);
        assertEquals(b, argb & 255, 4);
    }

    @Test
    public void cropFollowsPersonAndResetsWhenLost() throws Exception {
        CropTracker c = new CropTracker(1280, 720);
        assertEquals(1280f, c.side, 0f);
        PoseFrame f = TestData.dance(TestData.library(), "cheer", 110, 1, 1f).get(0);
        c.update(f);
        assertTrue(c.side < 1280f);
        for (int k = 0; k < PoseFrame.COUNT; k++) {
            f.score[k] = 0f;
        }
        c.update(f);
        assertEquals(1280f, c.side, 0f);
    }
}
