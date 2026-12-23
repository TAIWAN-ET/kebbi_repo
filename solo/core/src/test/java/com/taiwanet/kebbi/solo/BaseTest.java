package com.taiwanet.kebbi.solo;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/** 底盤：舞者轉向估計、規劃、安全關卡、回原點、互動模式。 */
public class BaseTest {

    // ------------------------------------------------------------------ 合成的 3D 舞者

    /** 身體座標（公尺）：左、上、前。 */
    private static final float[][] BODY = new float[PoseFrame.COUNT][];

    static {
        BODY[PoseFrame.NOSE] = new float[]{0f, 1.60f, 0.11f};
        BODY[PoseFrame.L_EYE] = new float[]{0.03f, 1.63f, 0.09f};
        BODY[PoseFrame.R_EYE] = new float[]{-0.03f, 1.63f, 0.09f};
        BODY[PoseFrame.L_EAR] = new float[]{0.075f, 1.61f, 0f};
        BODY[PoseFrame.R_EAR] = new float[]{-0.075f, 1.61f, 0f};
        BODY[PoseFrame.L_SHOULDER] = new float[]{0.18f, 1.45f, 0f};
        BODY[PoseFrame.R_SHOULDER] = new float[]{-0.18f, 1.45f, 0f};
        BODY[PoseFrame.L_ELBOW] = new float[]{0.22f, 1.18f, 0f};
        BODY[PoseFrame.R_ELBOW] = new float[]{-0.22f, 1.18f, 0f};
        BODY[PoseFrame.L_WRIST] = new float[]{0.24f, 0.95f, 0.05f};
        BODY[PoseFrame.R_WRIST] = new float[]{-0.24f, 0.95f, 0.05f};
        BODY[PoseFrame.L_HIP] = new float[]{0.14f, 0.95f, 0f};
        BODY[PoseFrame.R_HIP] = new float[]{-0.14f, 0.95f, 0f};
        BODY[13] = new float[]{0.14f, 0.5f, 0f};
        BODY[14] = new float[]{-0.14f, 0.5f, 0f};
        BODY[15] = new float[]{0.14f, 0.08f, 0f};
        BODY[16] = new float[]{-0.14f, 0.08f, 0f};
    }

    /**
     * 鏡頭在原點朝 +Z、高 1.2 m，640×480、水平視角 60°。舞者站在 depth 公尺遠，面向鏡頭，
     * yaw = 轉向舞者自己的左邊幾度。
     */
    static PoseFrame dancer(long t, float yawDeg, float depth, float noise, Random r) {
        double a = Math.toRadians(yawDeg);
        // 舞者的左、前方向（世界座標，鏡頭看出去 +Z）
        double lx = Math.cos(a), lz = Math.sin(a), fx = Math.sin(a), fz = -Math.cos(a);
        float focal = 320f / (float) Math.tan(Math.toRadians(30));
        PoseFrame f = new PoseFrame(t);
        for (int k = 0; k < PoseFrame.COUNT; k++) {
            float[] b = BODY[k];
            double x = b[0] * lx + b[2] * fx, z = depth + b[0] * lz + b[2] * fz, y = b[1] - 1.2;
            f.x[k] = (float) (320 + focal * x / z + r.nextGaussian() * noise);
            f.y[k] = (float) (240 - focal * y / z + r.nextGaussian() * noise);
            f.score[k] = 0.9f;
        }
        // 轉開的那一側耳朵被頭擋住
        if (Math.sin(a) > 0.3) {
            f.score[PoseFrame.L_EAR] = 0.1f;
        }
        if (Math.sin(a) < -0.3) {
            f.score[PoseFrame.R_EAR] = 0.1f;
        }
        if (Math.abs(yawDeg) > 100) {
            f.score[PoseFrame.NOSE] = f.score[PoseFrame.L_EYE] = f.score[PoseFrame.R_EYE] = 0.1f;
        }
        return f;
    }

    /** 正面 2 秒 → 慢慢轉到 yaw 並停 3 秒 → 轉回正面 2 秒。10 fps。 */
    static List<PoseFrame> turnAndBack(float yaw, float depth0, float depth1, float noise) {
        Random r = new Random(3);
        List<PoseFrame> out = new ArrayList<>();
        for (int t = 0; t <= 9000; t += 100) {
            float u = t < 2000 ? 0f : t < 3000 ? (t - 2000) / 1000f : t < 6000 ? 1f : t < 7000 ? 1f - (t - 6000) / 1000f : 0f;
            out.add(dancer(t, yaw * u, depth0 + (depth1 - depth0) * u, noise, r));
        }
        return out;
    }

    @Test
    public void yawEstimateFollowsDancer() {
        Random r = new Random(5);
        List<PoseFrame> frames = new ArrayList<>();
        float[] truth = new float[200];
        for (int i = 0; i < truth.length; i++) {
            truth[i] = 60f * (float) Math.sin(i / 15.0);        // 左右各 60°
            frames.add(dancer(i * 100L, truth[i], 3f, 1.5f, r));
        }
        DancerMotion.Track m = DancerMotion.estimate(frames);
        float[] err = new float[truth.length];
        int wrongSign = 0, missed = 0;
        for (int i = 0; i < truth.length; i++) {
            err[i] = Math.abs(m.yaw[i] - truth[i]);
            // 正面附近有雜訊底（約 15° 以內當成沒轉），所以只檢查方向有沒有反、30° 以上有沒有漏
            if (m.yaw[i] != 0f && Math.abs(truth[i]) > 15f && Math.signum(m.yaw[i]) != Math.signum(truth[i])) {
                wrongSign++;
            }
            if (m.yaw[i] == 0f && Math.abs(truth[i]) > 30f) {
                missed++;
            }
        }
        Arrays.sort(err);
        assertTrue("中位數誤差 " + err[err.length / 2], err[err.length / 2] < 8f);
        assertTrue("90 百分位誤差 " + err[err.length * 9 / 10], err[err.length * 9 / 10] < 20f);
        assertEquals("方向錯", 0, wrongSign);
        assertEquals("30° 以上漏掉", 0, missed);
    }

    @Test
    public void approachFromBodySize() {
        DancerMotion.Track m = DancerMotion.estimate(turnAndBack(0f, 3f, 2.5f, 1f));
        int mid = 45;      // 4.5 秒：走近之後
        assertEquals(0.2f, m.approach[mid], 0.05f);         // 3 / 2.5 = 1.2
        assertEquals(0f, m.approach[85], 0.05f);
    }

    @Test
    public void cameraCutIsNotMovement() {
        Random r = new Random(1);
        List<PoseFrame> frames = new ArrayList<>();
        for (int t = 0; t <= 6000; t += 100) {
            frames.add(dancer(t, 0f, t < 3000 ? 3f : 1.8f, 1f, r));        // 換成近景
        }
        DancerMotion.Track m = DancerMotion.estimate(frames);
        assertEquals(1, m.cuts);
        assertEquals(0f, m.approach[55], 0.05f);
    }

    // ------------------------------------------------------------------ 規劃

    @Test
    public void danceTurnIsHalfAndWithinLimits() {
        BaseSpec spec = new BaseSpec();
        BaseTimeline t = new BasePlanner(spec).fromDance(turnAndBack(40f, 3f, 3f, 1f), 9000, 1f, false);
        float peak = 0f;
        for (float[] p : t.path) {
            peak = Math.max(peak, p[2]);
        }
        assertEquals("舞者轉 40° → Kebbi 約 20°", 20f, peak, 4f);
        checkLimits(t);
        assertTrue("結束時回到正前方 " + t.endHeading, Math.abs(t.endHeading) < 3f);
        // 鏡像：方向相反
        BaseTimeline m = new BasePlanner(spec).fromDance(turnAndBack(40f, 3f, 3f, 1f), 9000, 1f, true);
        float low = 0f;
        for (float[] p : m.path) {
            low = Math.min(low, p[2]);
        }
        assertEquals(-20f, low, 4f);
    }

    @Test
    public void danceApproachMovesForwardAndBack() {
        BaseTimeline t = new BasePlanner(new BaseSpec()).fromDance(turnAndBack(0f, 3f, 2.5f, 1f), 9000, 1f, false);
        float far = 0f;
        for (float[] p : t.path) {
            far = Math.max(far, p[0]);
        }
        assertEquals("大 20% → 往前約 0.1 m", 0.1f, far, 0.03f);
        checkLimits(t);
        assertTrue(t.endDistance < 0.03f);
    }

    @Test
    public void standingStillDoesNotMove() {
        BaseTimeline t = new BasePlanner(new BaseSpec()).fromDance(turnAndBack(0f, 3f, 3f, 2f), 9000, 1f, false);
        assertTrue("原地跳舞不該動底盤 " + t.maxHeading + "° " + t.maxDistance + " m", t.maxHeading < 2f && t.maxDistance < 0.01f);
    }

    @Test
    public void commandsLeadTargetByLatency() {
        // 目標在 3 秒時開始轉；指令要提早送
        BaseSpec spec = new BaseSpec();
        float[] h = new float[81], f = new float[81];
        for (int i = 30; i < 70; i++) {
            h[i] = 20f;
        }
        BaseTimeline t = new BasePlanner(spec).plan(BasePlanner.gauss(h, 300f), f, 8000);
        int first = -1;
        for (BaseTimeline.Cmd c : t.cmds) {
            if (c.w != 0f) {
                first = c.tMs;
                break;
            }
        }
        assertTrue("第一個轉向指令 " + first + " ms", first > 1500 && first < 3000 - spec.latencyMs / 2);
        assertTrue("平均誤差 " + t.headingErrorDeg, t.headingErrorDeg < 3f);
    }

    @Test
    public void musicSwaysOnPhrases() {
        BeatTracker.Result m = new BeatTracker.Result();
        m.bpm = 120f;
        m.beats = new int[80];
        for (int i = 0; i < m.beats.length; i++) {
            m.beats[i] = 500 + i * 500;
        }
        BaseTimeline t = new BasePlanner(new BaseSpec()).fromBeats(m, 41000);
        assertTrue(t.moves());
        assertTrue(t.maxHeading > 10f && t.maxHeading < 17f);
        checkLimits(t);
    }

    private static void checkLimits(BaseTimeline t) {
        for (BaseTimeline.Cmd c : t.cmds) {
            assertTrue(Math.abs(c.v) <= t.spec.maxLinear + 1e-4f);
            assertTrue(Math.abs(c.w) <= t.spec.maxAngular + 1e-3f);
        }
        assertTrue(t.maxDistance <= t.spec.radius + 1e-3f);
        assertTrue(t.maxHeading <= t.spec.maxYaw + 0.1f);
        BaseTimeline.Cmd last = t.cmds.get(t.cmds.size() - 1);
        assertTrue(last.v == 0f && last.w == 0f);
    }

    // ------------------------------------------------------------------ 安全

    @Test
    public void guardKeepsInsideRadius() {
        BaseSpec spec = new BaseSpec();
        BaseGuard g = new BaseGuard(spec);
        BaseSim truth = new BaseSim(spec);
        float far = 0f;
        for (int t = 0; t < 15000; t += 100) {
            float[] ok = g.gate(t, 1f, t > 5000 ? 5f : 0f);        // 一直要求全速前進
            assertTrue(ok[0] <= spec.maxLinear + 1e-6f);
            truth.command(t, ok[0], ok[1]);
            truth.advance(t + 100);
            far = Math.max(far, truth.distance());
        }
        assertTrue("最遠 " + far, far <= spec.radius + 1e-3f);
        assertTrue(far > spec.radius * 0.6f);
        assertTrue(g.limited > 0);
    }

    @Test
    public void guardAllowsComingBack() {
        BaseSpec spec = new BaseSpec();
        BaseGuard g = new BaseGuard(spec);
        BaseSim s = new BaseSim(spec);
        s.x = spec.radius + 0.05f;            // 推算的位置已經在範圍外（例如被人推過去）
        g.resume(s);
        float[] out = g.gate(0, 0.05f, 0f);
        assertEquals(0f, out[0], 1e-6f);
        float[] back = g.gate(100, -0.05f, 0f);
        assertEquals(-0.05f, back[0], 1e-6f);
    }

    @Test
    public void trippedGuardOnlyStops() {
        BaseGuard g = new BaseGuard(new BaseSpec());
        g.trip("離地");
        float[] out = g.gate(0, 0.1f, 10f);
        assertEquals(0f, out[0], 0f);
        assertEquals(0f, out[1], 0f);
        assertEquals("離地", g.tripped());
    }

    @Test
    public void sdkLimitsCannotBeRaised() {
        BaseSpec s = new BaseSpec();
        s.maxLinear = 5f;
        s.maxAngular = 500f;
        s.sane();
        assertEquals(BaseSpec.SDK_MAX_LINEAR, s.maxLinear, 0f);
        assertEquals(BaseSpec.SDK_MAX_ANGULAR, s.maxAngular, 0f);
    }

    @Test
    public void homingReturnsToStart() {
        BaseSpec spec = new BaseSpec();
        float[][] starts = {{0.10f, 0.05f, 25f}, {-0.12f, 0f, -10f}, {0f, 0f, 30f}, {0.05f, -0.08f, 0f}};
        for (float[] p : starts) {
            BaseSim s = new BaseSim(spec);
            s.x = p[0];
            s.y = p[1];
            s.heading = p[2];
            BaseTimeline h = BasePlanner.home(s, spec);
            assertTrue(Arrays.toString(p) + " 剩 " + h.endDistance + " m", h.endDistance < 0.025f);
            assertTrue(Arrays.toString(p) + " 剩 " + h.endHeading + "°", Math.abs(h.endHeading) < 2.5f);
            assertTrue(h.durationMs < 20000);
            assertTrue(h.maxDistance <= Math.max(spec.radius, (float) Math.hypot(p[0], p[1])) + 0.01f);
        }
    }

    @Test
    public void jsonRoundTrip() throws Exception {
        BaseTimeline t = new BasePlanner(new BaseSpec()).fromDance(turnAndBack(40f, 3f, 2.6f, 1f), 9000, 1f, false);
        JSONObject o = t.toJsonObject();
        BaseTimeline u = BaseTimeline.from(new JSONObject(o.toString()));
        assertEquals(t.cmds.size(), u.cmds.size());
        assertEquals(t.cmds.get(3).w, u.cmds.get(3).w, 0.05f);
        assertEquals(t.spec.latencyMs, u.spec.latencyMs);
        assertEquals(t.path.length, u.path.length);
    }

    // ------------------------------------------------------------------ 互動模式

    @Test
    public void liveTurnsTowardPersonAndKeepsDistance() {
        BaseSpec spec = new BaseSpec();
        LiveBase live = new LiveBase(spec, 60f, false);
        Random r = new Random(2);
        // 人在畫面右邊（Kebbi 的右邊），約 1.4 m
        float[] cmd = null;
        for (int t = 0; t <= 600; t += 100) {
            cmd = live.next(shift(dancer(t, 0f, 1.4f, 0.5f, r), 200f), 640, t + 80, 0f);
        }
        assertNotNull(cmd);
        assertTrue("應該向右轉 " + cmd[1], cmd[1] < -1f);
        assertEquals(0f, cmd[0], 1e-6f);
        assertTrue(live.lastBearing < -10f);

        // 太近：只會後退
        LiveBase near = new LiveBase(spec, 60f, false);
        for (int t = 0; t <= 600; t += 100) {
            cmd = near.next(dancer(t, 0f, 0.7f, 0.5f, r), 640, t + 80, 0f);
        }
        assertTrue("太近要後退 " + cmd[0], cmd[0] < 0f);

        // 遠：往前
        LiveBase far = new LiveBase(spec, 60f, false);
        for (int t = 0; t <= 600; t += 100) {
            cmd = far.next(dancer(t, 0f, 2.6f, 0.5f, r), 640, t + 80, 0f);
        }
        assertTrue("遠要往前 " + cmd[0], cmd[0] > 0f && cmd[0] <= 0.08f + 1e-6f);

        // 人不見了：停
        assertNull("短暫看不到：維持", far.next(new PoseFrame(700), 640, 780, 0f));
        float[] stop = far.next(new PoseFrame(3000), 640, 3080, 0f);
        assertEquals(0f, stop[0], 0f);
        assertEquals(0f, stop[1], 0f);
    }

    @Test
    public void liveDoesNotOvershootWithImageDelay() {
        // 人固定在 Kebbi 右邊 30°；影像延遲 300 ms。轉過頭會變成在左邊。
        BaseSpec spec = new BaseSpec();
        LiveBase live = new LiveBase(spec, 60f, false);
        BaseSim robot = new BaseSim(spec);
        float person = -30f, focal = 320f / (float) Math.tan(Math.toRadians(30));
        Random r = new Random(4);
        float minHeading = 0f;
        java.util.ArrayDeque<float[]> seen = new java.util.ArrayDeque<>();
        for (int t = 0; t <= 8000; t += 100) {
            robot.advance(t);
            seen.addLast(new float[]{t, robot.heading});
            while (seen.peekFirst()[0] < t - 300) {
                seen.removeFirst();
            }
            float headingThen = seen.peekFirst()[1];
            float rel = person - headingThen;
            PoseFrame f = shift(dancer(t - 300, 0f, 1.5f, 0.5f, r), -focal * (float) Math.tan(Math.toRadians(rel)));
            float[] cmd = live.next(f, 640, t, 0f);
            if (cmd != null) {
                robot.command(t, cmd[0], cmd[1]);
            }
            minHeading = Math.min(minHeading, robot.heading);
        }
        assertEquals("最後面向人", person, robot.heading, 5f);
        assertTrue("沒有轉過頭太多 " + minHeading, minHeading > person - 6f);
    }

    private static PoseFrame shift(PoseFrame f, float dx) {
        PoseFrame g = f.copy();
        for (int k = 0; k < PoseFrame.COUNT; k++) {
            g.x[k] += dx;
        }
        return g;
    }
}
