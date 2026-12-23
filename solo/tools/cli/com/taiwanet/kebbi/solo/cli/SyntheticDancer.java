package com.taiwanet.kebbi.solo.cli;

import com.taiwanet.kebbi.solo.Body;
import com.taiwanet.kebbi.solo.Library;
import com.taiwanet.kebbi.solo.Motors;
import com.taiwanet.kebbi.solo.MoveRecognizer;
import com.taiwanet.kebbi.solo.PoseFrame;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * 合成的「人照著舞步跳」影片關鍵點，用來在還沒有真人訓練影片時調舞步辨識。
 *
 * <p>和真人的差別要模擬到：體型、鏡頭斜角、關鍵點雜訊、手腕或整隻手看不到、
 * 速度不固定、動作幅度大小不同、手舉得比 Kebbi 高或低一點。舞步之間塞即興動作當反例。
 *
 * <p>限制：人的手臂仍然是用 Kebbi 的手臂幾何算出來的，真人的關節活動和 Kebbi 不同，
 * 所以這裡的準確率只能當上限參考，真正的數字要等真人影片。
 */
public final class SyntheticDancer {

    /** 一段標註：這段時間在跳哪支舞步（id 為 null 表示即興）。 */
    public static final class Label {
        public final String moveId;
        public final int fromMs, toMs;

        Label(String moveId, int fromMs, int toMs) {
            this.moveId = moveId;
            this.fromMs = fromMs;
            this.toMs = toMs;
        }
    }

    public static final class Clip {
        public final List<PoseFrame> frames = new ArrayList<>();
        public final List<Label> labels = new ArrayList<>();
    }

    /** 難度。 */
    public static final class Style {
        /** 關鍵點雜訊（軀幹長的比例）上限、鏡頭斜角上限（度）、幅度變化、固定偏差上限（度）、局部速度變化。 */
        float noise, yawDeg, amplitude, offsetDeg, speedWobble;
        /** 每秒手腕消失、整隻手消失的機率。 */
        float wristDrop, armDrop;

        public static Style clean() {
            Style s = new Style();
            s.noise = 0.01f;
            return s;
        }

        public static Style realistic() {
            Style s = new Style();
            s.noise = 0.05f;
            s.yawDeg = 25f;
            s.amplitude = 0.25f;
            s.offsetDeg = 10f;
            s.speedWobble = 0.12f;
            s.wristDrop = 0.15f;
            s.armDrop = 0.05f;
            return s;
        }
    }

    private static final int FPS_MS = 100;
    private final Library lib;
    private final Random r;
    private final Style style;

    public SyntheticDancer(Library lib, Style style, long seed) {
        this.lib = lib;
        this.style = style;
        this.r = new Random(seed);
    }

    /** 即興 → 舞步 → 即興 → 舞步 …，每支舞步跳 2 到 4 次。 */
    public Clip clip(List<String> moveIds) {
        Clip c = new Clip();
        Person p = new Person();
        List<float[]> q = new ArrayList<>();
        improvise(q, c, 1500 + r.nextInt(2500));
        for (String id : moveIds) {
            perform(q, c, lib.move(id), 2 + r.nextInt(3));
            improvise(q, c, 1500 + r.nextInt(3000));
        }
        for (int i = 0; i < q.size(); i++) {
            c.frames.add(p.frame(q.get(i), (long) i * FPS_MS));
        }
        return c;
    }

    /** 只有即興，用來量「每分鐘誤判幾次」。 */
    public Clip improvisation(int ms) {
        Clip c = new Clip();
        Person p = new Person();
        List<float[]> q = new ArrayList<>();
        improvise(q, c, ms);
        for (int i = 0; i < q.size(); i++) {
            c.frames.add(p.frame(q.get(i), (long) i * FPS_MS));
        }
        return c;
    }

    private void perform(List<float[]> out, Clip c, Library.Move m, int loops) {
        float lo = Math.max(MoveRecognizer.MIN_BEAT_S, 60f / m.maxBpm), hi = 1.0f;
        float beat = lo + r.nextFloat() * (hi - lo);
        float amp = 1f + (r.nextFloat() * 2f - 1f) * style.amplitude;
        float[] offset = new float[Motors.COUNT + 1], mean = mean(m);
        for (int k = 3; k <= Motors.COUNT; k++) {
            offset[k] = (r.nextFloat() * 2f - 1f) * style.offsetDeg;
        }
        float wobblePeriod = 1.5f + r.nextFloat() * 2f, wobblePhase = r.nextFloat() * 6.28f;
        int from = out.size() * FPS_MS;
        float phase = 0f, total = m.beats * loops;
        float[] prev = out.isEmpty() ? Library.restPose() : out.get(out.size() - 1);
        // 先用 0.3 秒走到舞步的起始姿勢
        float[] first = new float[Motors.COUNT + 1];
        m.sample(0, first);
        shape(first, mean, amp, offset);
        for (int i = 1; i <= 3; i++) {
            out.add(mix(prev, first, i / 3f));
        }
        from = out.size() * FPS_MS;
        float t = 0f;
        while (phase < total) {
            float[] q = new float[Motors.COUNT + 1];
            m.sample(phase % m.beats, q);
            shape(q, mean, amp, offset);
            out.add(q);
            t += FPS_MS / 1000f;
            float speed = 1f + style.speedWobble * (float) Math.sin(6.283f * t / wobblePeriod + wobblePhase);
            phase += FPS_MS / 1000f / beat * speed;
        }
        c.labels.add(new Label(m.id, from, out.size() * FPS_MS - FPS_MS));
    }

    /** 隨機手臂姿勢之間平滑移動；一半用動作庫裡的關鍵姿勢亂排（比較像舞步的反例）。 */
    private void improvise(List<float[]> out, Clip c, int ms) {
        int from = out.size() * FPS_MS;
        float[] a = out.isEmpty() ? Library.restPose() : out.get(out.size() - 1);
        int end = out.size() + ms / FPS_MS;
        while (out.size() < end) {
            float[] b = r.nextBoolean() ? randomPose() : libraryPose();
            int steps = 3 + r.nextInt(8);
            for (int i = 1; i <= steps && out.size() < end; i++) {
                float x = i / (float) steps, e = x * x * (3f - 2f * x);
                out.add(mix(a, b, e));
            }
            a = b;
        }
        c.labels.add(new Label(null, from, out.size() * FPS_MS));
    }

    private float[] randomPose() {
        float[] q = Library.restPose();
        for (int k = 3; k <= Motors.COUNT; k++) {
            Motors.Spec s = lib.motors.get(k);
            q[k] = s.min + r.nextFloat() * (s.max - s.min);
        }
        return q;
    }

    private float[] libraryPose() {
        Library.Move m = lib.moves.get(r.nextInt(lib.moves.size()));
        return m.keys.get(r.nextInt(m.keys.size())).q.clone();
    }

    private static float[] mean(Library.Move m) {
        float[] q = new float[Motors.COUNT + 1], s = new float[Motors.COUNT + 1];
        int n = 16;
        for (int i = 0; i < n; i++) {
            m.sample(m.beats * i / n, s);
            for (int k = 1; k <= Motors.COUNT; k++) {
                q[k] += s[k] / n;
            }
        }
        return q;
    }

    private static void shape(float[] q, float[] mean, float amp, float[] offset) {
        for (int k = 3; k <= Motors.COUNT; k++) {
            q[k] = mean[k] + (q[k] - mean[k]) * amp + offset[k];
        }
    }

    private static float[] mix(float[] a, float[] b, float w) {
        float[] q = new float[a.length];
        for (int k = 0; k < a.length; k++) {
            q[k] = a[k] + (b[k] - a[k]) * w;
        }
        return q;
    }

    /** 一個人：體型、站的位置、鏡頭斜角，以及正在消失的關鍵點。 */
    private final class Person {
        final float torso = 70f + r.nextFloat() * 90f;
        final float upper = 0.58f * (0.9f + 0.2f * r.nextFloat()), fore = 0.50f * (0.9f + 0.2f * r.nextFloat());
        final float yaw = (float) Math.toRadians((r.nextFloat() * 2f - 1f) * style.yawDeg);
        final float noise = style.noise * (0.4f + 0.6f * r.nextFloat()) * torso;
        final float cx = 300f + (r.nextFloat() - 0.5f) * 100f, cy = 200f;
        final int[] wristGone = new int[2], armGone = new int[2];
        final float[] d = new float[6];
        final Body.ArmPoints tmp = new Body.ArmPoints();

        PoseFrame frame(float[] q, long t) {
            PoseFrame f = new PoseFrame(t);
            float c = (float) Math.cos(yaw), s = (float) Math.sin(yaw);
            float sh = 0.36f * torso;
            put(f, PoseFrame.NOSE, cx + 30f * s * torso / 100f, cy - 0.35f * torso);
            put(f, PoseFrame.L_EYE, cx + 0.06f * torso * c, cy - 0.42f * torso);
            put(f, PoseFrame.R_EYE, cx - 0.06f * torso * c, cy - 0.42f * torso);
            put(f, PoseFrame.L_EAR, cx + 0.15f * torso * c, cy - 0.40f * torso);
            put(f, PoseFrame.R_EAR, cx - 0.15f * torso * c, cy - 0.40f * torso);
            put(f, PoseFrame.L_HIP, cx + 0.2f * torso * c, cy + torso);
            put(f, PoseFrame.R_HIP, cx - 0.2f * torso * c, cy + torso);
            for (int side = 0; side < 2; side++) {
                float sign = side == Motors.LEFT ? 1 : -1;
                lib.body.directions(side, Motors.armOf(q, side), tmp, d);
                float x = cx + sign * sh * c, y = cy;
                put(f, PoseFrame.L_SHOULDER + side, x, y);
                // 身體座標 (外, 上, 前) → 畫面：繞垂直軸轉 yaw
                float ux = sign * d[0] * c + d[2] * s, fx = sign * d[3] * c + d[5] * s;
                x += ux * upper * torso;
                y -= d[1] * upper * torso;
                put(f, PoseFrame.L_ELBOW + side, x, y);
                put(f, PoseFrame.L_WRIST + side, x + fx * fore * torso, y - d[4] * fore * torso);
                // 看不到：手腕或整隻手消失一段時間
                if (wristGone[side] == 0 && r.nextFloat() < style.wristDrop * FPS_MS / 1000f) {
                    wristGone[side] = 3 + r.nextInt(15);
                }
                if (armGone[side] == 0 && r.nextFloat() < style.armDrop * FPS_MS / 1000f) {
                    armGone[side] = 3 + r.nextInt(20);
                }
                if (wristGone[side] > 0) {
                    wristGone[side]--;
                    f.score[PoseFrame.L_WRIST + side] = 0.05f;
                }
                if (armGone[side] > 0) {
                    armGone[side]--;
                    f.score[PoseFrame.L_WRIST + side] = 0.05f;
                    f.score[PoseFrame.L_ELBOW + side] = 0.05f;
                }
            }
            for (int k = 0; k < PoseFrame.COUNT; k++) {
                f.x[k] += (float) r.nextGaussian() * noise;
                f.y[k] += (float) r.nextGaussian() * noise;
            }
            return f;
        }

        private void put(PoseFrame f, int k, float x, float y) {
            f.x[k] = x;
            f.y[k] = y;
            f.score[k] = 0.9f;
        }
    }
}
