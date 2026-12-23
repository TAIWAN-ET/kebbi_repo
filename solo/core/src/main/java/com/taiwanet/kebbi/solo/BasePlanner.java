package com.taiwanet.kebbi.solo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 底盤規劃：目標（朝向、前後）→ 何時送什麼速度（FR-14）。
 *
 * <pre>舞者轉向／走近 → 縮小、限幅、去抖動 → 往前看 latency + 0.5 秒追目標 → 安全關卡 → 試播</pre>
 *
 * <p>Kebbi 的底盤很慢（文件上限 30°/s、0.2 m/s，這裡預設只用 20°/s、0.1 m/s），舞者的小晃動跟不上也沒必要跟，
 * 所以只跟「轉過去停一陣子」「往前走幾步」這種持續的變化。舞蹈模式知道未來，指令會提早 {@link BaseSpec#latencyMs} 送出。
 */
public final class BasePlanner {

    public static final int STEP_MS = 100;
    /** Kebbi 轉的角度 = 舞者 × 0.5；舞者大 20% → Kebbi 往前 0.1 m。 */
    public static final float YAW_GAIN = 0.5f, FORWARD_PER_SCALE = 0.5f;
    private static final float YAW_LIMIT = 30f, FORWARD_LIMIT = 0.15f;
    /** 目標變超過這麼多才跟，避免一直小幅來回。 */
    private static final float YAW_STEP = 6f, FORWARD_STEP = 0.03f;
    private static final int LOOK_MS = 500;
    private static final float YAW_DEADBAND = 3f, FORWARD_DEADBAND = 0.015f;
    /** 看不到人超過這麼久，目標慢慢回到原點。 */
    private static final long LOST_MS = 2000;

    private final BaseSpec spec;

    public BasePlanner(BaseSpec spec) {
        this.spec = spec;
    }

    /** 舞蹈模式。frames 的時間是影片時間；rate 是播放倍速（時間軸 = 影片時間 ÷ rate）。 */
    public BaseTimeline fromDance(List<PoseFrame> frames, int durationMs, float rate, boolean mirror) {
        DancerMotion.Track m = DancerMotion.estimate(frames);
        int n = durationMs / STEP_MS + 1;
        float[] yaw = resample(m.tMs, m.yaw, rate, n), approach = resample(m.tMs, m.approach, rate, n);
        float yawLimit = Math.min(YAW_LIMIT, spec.maxYaw - 8f), fwdLimit = Math.min(FORWARD_LIMIT, spec.radius - 0.04f);
        float[] heading = new float[n], forward = new float[n];
        for (int i = 0; i < n; i++) {
            heading[i] = BaseSpec.clamp((mirror ? -1 : 1) * YAW_GAIN * yaw[i], -yawLimit, yawLimit);
            forward[i] = BaseSpec.clamp(FORWARD_PER_SCALE * approach[i], -fwdLimit, fwdLimit);
        }
        return plan(shape(heading, YAW_STEP), shape(forward, FORWARD_STEP), durationMs);
    }

    /** 音樂編舞：每 8 拍換一個方向（左、正、右、正），換的時候用 2 拍轉過去。 */
    public BaseTimeline fromBeats(BeatTracker.Result music, int durationMs) {
        int n = durationMs / STEP_MS + 1;
        float[] heading = new float[n], forward = new float[n];
        float a = Math.min(15f, spec.maxYaw - 8f);
        float[] pattern = {a, 0f, -a, 0f};
        if (music != null && music.beats != null && music.beats.length >= 16) {
            float beat = 60000f / music.bpm;
            int phrase = 0;
            for (int b = 8; b < music.beats.length; b += 8, phrase++) {
                float from = music.beats[b], to = from + 2 * beat, goal = pattern[phrase % 4];
                float prev = phrase == 0 ? 0f : pattern[(phrase - 1) % 4];
                for (int i = Math.max(0, (int) (from / STEP_MS)); i < n; i++) {
                    float t = i * STEP_MS, u = Math.min(1f, (t - from) / (to - from));
                    heading[i] = prev + (goal - prev) * (0.5f - 0.5f * (float) Math.cos(Math.PI * u));
                }
            }
        }
        return plan(heading, forward, durationMs);
    }

    /**
     * 追目標。
     *
     * @param heading 每 {@link #STEP_MS} 一個目標朝向（°）
     * @param forward 每 {@link #STEP_MS} 一個目標前後位置（m，沿開演時的正前方）
     */
    public BaseTimeline plan(float[] heading, float[] forward, int durationMs) {
        int n = durationMs / STEP_MS + 1;
        float[] h = endsAtHome(fit(heading, n)), f = endsAtHome(fit(forward, n));
        BaseGuard guard = new BaseGuard(spec);
        List<BaseTimeline.Cmd> cmds = new ArrayList<>();
        float lastV = 0f, lastW = 0f;
        boolean turning = false, driving = false;
        for (int t = 0; t < durationMs; t += STEP_MS) {
            BaseSim s = guard.at(t).copy();
            s.advance(t + spec.latencyMs);
            float look = (t + spec.latencyMs + LOOK_MS) / (float) STEP_MS;
            float eh = sample(h, look) - s.heading;
            // 誤差大於死區才動，動了就追到很接近才停，避免一下動一下停
            turning = Math.abs(eh) > (turning ? YAW_DEADBAND / 4f : YAW_DEADBAND);
            float w = turning ? limit(eh / (LOOK_MS / 1000f), eh, spec.angularAccel) : 0f;
            double th = Math.toRadians(s.heading);
            float ex = sample(f, look) - s.x, ey = -s.y;
            float along = (float) (ex * Math.cos(th) + ey * Math.sin(th));
            driving = Math.abs(along) > (driving ? FORWARD_DEADBAND / 4f : FORWARD_DEADBAND);
            float v = driving ? limit(along / (LOOK_MS / 1000f), along, spec.linearAccel) : 0f;
            float[] ok = guard.gate(t, v, w);
            if (Math.abs(ok[0] - lastV) > 0.002f || Math.abs(ok[1] - lastW) > 0.3f || (ok[0] == 0f && ok[1] == 0f && (lastV != 0f || lastW != 0f))) {
                cmds.add(new BaseTimeline.Cmd(t, ok[0], ok[1]));
                lastV = ok[0];
                lastW = ok[1];
            }
        }
        guard.gate(durationMs, 0f, 0f);
        cmds.add(new BaseTimeline.Cmd(durationMs, 0f, 0f));
        float[][] target = new float[n][];
        for (int i = 0; i < n; i++) {
            target[i] = new float[]{f[i], h[i]};
        }
        BaseTimeline out = new BaseTimeline(spec, durationMs, cmds, target, new float[0][], STEP_MS);
        out.limited = guard.limited;
        return finish(out);
    }

    /** 從推算的位置回到原點、面向正前方：轉向原點 → 直走（前進或倒退，看哪個要轉比較少）→ 轉回 0°。 */
    public static BaseTimeline home(BaseSim from, BaseSpec spec) {
        BaseSpec relaxed = homeSpec(spec);
        BaseGuard guard = new BaseGuard(relaxed);
        BaseSim start = new BaseSim(relaxed);          // 只取位置與朝向，時間從 0 算
        start.x = from.x;
        start.y = from.y;
        start.heading = from.heading;
        guard.resume(start);
        List<BaseTimeline.Cmd> cmds = new ArrayList<>();
        int phase = 0, t = 0;
        float lastV = 0f, lastW = 0f;
        for (; t < 30_000 && phase < 3; t += STEP_MS) {
            BaseSim s = guard.at(t).copy();
            s.advance(t + spec.latencyMs);
            float d = s.distance(), v = 0f, w = 0f;
            float toHome = (float) Math.toDegrees(Math.atan2(-s.y, -s.x));
            boolean back = Math.abs(wrap(toHome - s.heading)) > 90f;
            float face = back ? wrap(toHome + 180f) : toHome;
            if (phase == 0 && d < 0.03f) {
                phase = 2;
            }
            if (phase == 0) {
                float e = wrap(face - s.heading);
                w = Math.abs(e) < 2f ? 0f : limit(e * 2f, e, relaxed.angularAccel);
                if (Math.abs(e) < 2f && !s.moving()) {
                    phase = 1;
                }
            } else if (phase == 1) {
                float along = d * (back ? -1f : 1f);
                v = d < 0.015f ? 0f : limit(along * 2f, along, relaxed.linearAccel);
                w = limit(wrap(face - s.heading) * 2f, wrap(face - s.heading), relaxed.angularAccel);
                if (d < 0.015f && Math.abs(s.v) < 1e-3f) {
                    phase = 2;
                }
            } else {
                float e = -wrap(s.heading);
                w = Math.abs(e) < 1.5f ? 0f : limit(e * 2f, e, relaxed.angularAccel);
                if (Math.abs(e) < 1.5f && !s.moving()) {
                    phase = 3;
                }
            }
            float[] ok = guard.gate(t, v, w);
            if (Math.abs(ok[0] - lastV) > 0.002f || Math.abs(ok[1] - lastW) > 0.3f) {
                cmds.add(new BaseTimeline.Cmd(t, ok[0], ok[1]));
                lastV = ok[0];
                lastW = ok[1];
            }
        }
        cmds.add(new BaseTimeline.Cmd(t, 0f, 0f));
        BaseTimeline out = new BaseTimeline(relaxed, t, cmds, new float[0][], new float[0][], STEP_MS);
        return finish(out, start);
    }

    /** 回原點用的限制：可以轉到任何方向（原地轉不會撞到東西），範圍照舊，速度更慢。 */
    public static BaseSpec homeSpec(BaseSpec spec) {
        BaseSpec relaxed = spec.copy();
        relaxed.maxYaw = 180f;
        relaxed.maxLinear = Math.min(spec.maxLinear, 0.06f);
        return relaxed;
    }

    /** 已經決定好的指令（例如互動模式的紀錄）→ 附上試播路徑與統計。 */
    public static BaseTimeline replay(BaseSpec spec, int durationMs, List<BaseTimeline.Cmd> cmds) {
        return finish(new BaseTimeline(spec, durationMs, cmds, new float[0][], new float[0][], STEP_MS));
    }

    /** 依模型試播，填入路徑與統計。 */
    static BaseTimeline finish(BaseTimeline t) {
        return finish(t, new BaseSim(t.spec));
    }

    private static BaseTimeline finish(BaseTimeline t, BaseSim start) {
        BaseSim s = start.copy();
        float t0 = s.tMs;
        int n = (t.durationMs + 2000) / t.stepMs + 1, c = 0;
        float[][] path = new float[n][];
        float err = 0f;
        int counted = 0;
        for (int i = 0; i < n; i++) {
            float now = t0 + i * t.stepMs;
            while (c < t.cmds.size() && t0 + t.cmds.get(c).tMs <= now) {
                BaseTimeline.Cmd x = t.cmds.get(c++);
                s.command(t0 + x.tMs, x.v, x.w);
            }
            s.advance(now);
            path[i] = new float[]{s.x, s.y, s.heading};
            t.maxDistance = Math.max(t.maxDistance, s.distance());
            t.maxHeading = Math.max(t.maxHeading, Math.abs(s.heading));
            if (i < t.target.length) {
                err += Math.abs(t.target[i][1] - s.heading);
                counted++;
            }
        }
        t.headingErrorDeg = counted == 0 ? 0f : err / counted;
        t.endDistance = s.distance();
        t.endHeading = s.heading;
        t.path = path;
        return t;
    }

    /** 加速度下能停得住的最大速度：v ≤ √(2·a·剩下的距離)。 */
    private static float limit(float want, float remaining, float accel) {
        float cap = (float) Math.sqrt(2f * accel * Math.abs(remaining));
        return BaseSpec.clamp(want, -cap, cap);
    }

    static float wrap(float deg) {
        float d = deg % 360f;
        return d > 180f ? d - 360f : d < -180f ? d + 360f : d;
    }

    /** 估計值（影片時間）→ 時間軸上每 STEP_MS 一個值；看不到的地方沿用前值，超過 2 秒慢慢回 0。 */
    static float[] resample(long[] tMs, float[] v, float rate, int n) {
        float[] out = new float[n];
        int j = 0;
        float last = 0f;
        long lastSeen = Long.MIN_VALUE / 2;
        for (int i = 0; i < n; i++) {
            float t = i * STEP_MS * rate;
            while (j < tMs.length && tMs[j] <= t) {
                if (!Float.isNaN(v[j])) {
                    last = v[j];
                    lastSeen = tMs[j];
                }
                j++;
            }
            float gone = t - lastSeen - LOST_MS;
            out[i] = gone > 0 ? last * Math.max(0f, 1f - gone / 1500f) : last;
        }
        return median(out, 2);
    }

    /** 去抖動：先平滑；離目前值超過 step 才開始跟，跟到對方停下或回頭為止；再修成平順的斜坡。 */
    static float[] shape(float[] v, float step) {
        float[] s = gauss(v, 250f), hold = new float[v.length];
        float h = 0f, dir = 0f;
        for (int i = 0; i < v.length; i++) {
            if (dir == 0f && Math.abs(s[i] - h) > step) {
                dir = Math.signum(s[i] - h);
            }
            if (dir != 0f) {
                if ((s[i] - h) * dir > 0f) {
                    h = s[i];
                } else {
                    dir = 0f;
                }
            }
            hold[i] = h;
        }
        return gauss(hold, 300f);
    }

    /** 開頭 0.5 秒從 0 開始、最後 1.5 秒回到 0。 */
    private static float[] endsAtHome(float[] v) {
        float[] out = v.clone();
        int in = 500 / STEP_MS, tail = 1500 / STEP_MS;
        for (int i = 0; i < out.length; i++) {
            float a = Math.min(1f, i / (float) in), b = Math.min(1f, (out.length - 1 - i) / (float) tail);
            float k = Math.min(a, b);
            out[i] *= 0.5f - 0.5f * (float) Math.cos(Math.PI * k);
        }
        return out;
    }

    private static float[] fit(float[] v, int n) {
        float[] out = new float[n];
        for (int i = 0; i < n; i++) {
            out[i] = v.length == 0 ? 0f : v[Math.min(i, v.length - 1)];
        }
        return out;
    }

    private static float sample(float[] v, float idx) {
        if (idx <= 0) {
            return v[0];
        }
        int i = (int) idx;
        if (i >= v.length - 1) {
            return v[v.length - 1];
        }
        return v[i] + (v[i + 1] - v[i]) * (idx - i);
    }

    private static float[] median(float[] v, int r) {
        float[] out = new float[v.length], w = new float[2 * r + 1];
        for (int i = 0; i < v.length; i++) {
            for (int k = -r; k <= r; k++) {
                w[k + r] = v[Math.max(0, Math.min(v.length - 1, i + k))];
            }
            float[] c = w.clone();
            Arrays.sort(c);
            out[i] = c[r];
        }
        return out;
    }

    static float[] gauss(float[] v, float sigmaMs) {
        int r = Math.max(1, Math.round(2.5f * sigmaMs / STEP_MS));
        float[] out = new float[v.length];
        for (int i = 0; i < v.length; i++) {
            float sum = 0f, w = 0f;
            for (int k = -r; k <= r; k++) {
                float d = k * STEP_MS / sigmaMs, g = (float) Math.exp(-0.5f * d * d);
                sum += g * v[Math.max(0, Math.min(v.length - 1, i + k))];
                w += g;
            }
            out[i] = sum / w;
        }
        return out;
    }
}
