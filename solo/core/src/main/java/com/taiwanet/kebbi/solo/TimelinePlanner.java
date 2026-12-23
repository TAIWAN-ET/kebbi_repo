package com.taiwanet.kebbi.solo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 把目標軌跡變成馬達指令：每顆馬達各自決定何時送、轉到哪、多快，讓「實際動作」貼著目標。
 *
 * <ol>
 *   <li>把軌跡化簡成幾個轉折點（誤差 3° 內），一段折線 = 一個指令，指令越少越不塞 SDK。</li>
 *   <li>初值：送出時間 = 這段開始 − 起動延遲，速度由實測轉速表反查。</li>
 *   <li>逐指令微調送出時間、幅度、速度：用 {@link MotorSim} 試播，選和目標誤差最小的。
 *       馬達來不及時，會自動變成「早點出發」或「幅度小一點」，而不是越拖越晚。</li>
 * </ol>
 */
public final class TimelinePlanner {

    private static final int STEP_MS = 20;
    private static final float SIMPLIFY_DEG = 3f;
    /** 同一顆馬達兩個指令至少隔這麼久。 */
    private static final int MIN_GAP_MS = 80;
    private static final int[] SHIFTS = {-120, -60, -30, 0, 30, 60};
    private static final float[] AMPLITUDES = {1f, 0.85f, 0.7f};
    private static final float[] FULL = {1f};
    private static final float[] SPEEDS = {0.75f, 1f, 1.35f, 10f};

    private final Library lib;

    public TimelinePlanner(Library lib) {
        this.lib = lib;
    }

    public List<Timeline.Cmd> plan(JointTrack track) {
        List<Timeline.Cmd> all = new ArrayList<>();
        for (int m = 1; m <= Motors.COUNT; m++) {
            all.addAll(planMotor(m, track));
        }
        Collections.sort(all, new Comparator<Timeline.Cmd>() {
            @Override
            public int compare(Timeline.Cmd a, Timeline.Cmd b) {
                return a.tMs != b.tMs ? Integer.compare(a.tMs, b.tMs) : Integer.compare(a.motor, b.motor);
            }
        });
        return all;
    }

    /** 依指令模擬出 10 顆馬達的實際軌跡（和真機的差別只有沒量到的部分，例如負載）。 */
    public JointTrack simulate(float[] start, List<Timeline.Cmd> cmds, int stepMs, int samples) {
        JointTrack out = new JointTrack(stepMs, samples);
        for (int m = 1; m <= Motors.COUNT; m++) {
            List<Timeline.Cmd> mine = new ArrayList<>();
            for (Timeline.Cmd c : cmds) {
                if (c.motor == m) {
                    mine.add(c);
                }
            }
            float[] a = MotorSim.run(lib.motors.get(m), start[m], mine, stepMs, samples);
            for (int i = 0; i < samples; i++) {
                out.q[i][m] = a[i];
            }
        }
        return out;
    }

    private List<Timeline.Cmd> planMotor(int motor, JointTrack track) {
        Motors.Spec spec = lib.motors.get(motor);
        int n = (int) (track.durationMs() / STEP_MS) + 1;
        float[] ref = new float[n];
        for (int i = 0; i < n; i++) {
            ref[i] = track.at(motor, i * STEP_MS);
        }
        List<Timeline.Cmd> cmds = initial(motor, spec, ref);
        for (int pass = 0; pass < 2; pass++) {
            improve(motor, spec, ref, cmds);
        }
        return cmds;
    }

    private static List<Timeline.Cmd> initial(int motor, Motors.Spec spec, float[] ref) {
        List<Integer> knots = simplify(ref);
        List<Timeline.Cmd> out = new ArrayList<>();
        float pos = ref[0];
        int lastSent = Integer.MIN_VALUE / 2;
        for (int k = 1; k < knots.size(); k++) {
            int a = knots.get(k - 1), b = knots.get(k);
            float target = spec.clamp(ref[b]);
            if (Math.abs(target - pos) < 1.5f) {
                continue;
            }
            float seconds = (b - a) * STEP_MS / 1000f;
            float need = Math.abs(target - pos) / spec.maxActual();
            // 來不及就把這段動作置中：提早出發一半、晚到一半
            float begin = a * STEP_MS - Math.max(0f, need - seconds) * 500f;
            boolean moving = begin - spec.movingDelayMs - lastSent < Motors.MOVING_WINDOW_MS;
            int send = Math.max(Math.max(0, lastSent + MIN_GAP_MS), Math.round(begin - spec.delay(moving)));
            out.add(new Timeline.Cmd(send, motor, target, spec.command(Math.abs(target - pos) / Math.max(seconds, need))));
            pos = target;
            lastSent = send;
        }
        return out;
    }

    private static void improve(int motor, Motors.Spec spec, float[] ref, List<Timeline.Cmd> cmds) {
        MotorSim.State state = new MotorSim.State(ref[0]);
        for (int i = 0; i < cmds.size(); i++) {
            Timeline.Cmd base = cmds.get(i);
            int earliest = i == 0 ? 0 : cmds.get(i - 1).tMs + MIN_GAP_MS;
            int latest = i + 1 < cmds.size() ? cmds.get(i + 1).tMs - MIN_GAP_MS : Integer.MAX_VALUE;
            Timeline.Cmd best = base;
            float bestCost = cost(spec, ref, state, cmds, i, base);
            for (int shift : SHIFTS) {
                int t = base.tMs + shift;
                if (t < earliest || t > latest) {
                    continue;
                }
                // 最後一個指令之後不再有修正，一定要走到定位，不能縮幅度
                for (float amp : i + 1 < cmds.size() ? AMPLITUDES : FULL) {
                    float deg = spec.clamp(state.pos + (base.deg - state.pos) * amp);
                    for (float sp : SPEEDS) {
                        Timeline.Cmd c = new Timeline.Cmd(t, motor, deg,
                                Math.max(spec.minCmd, Math.min(spec.maxCmd, base.speed * sp)));
                        float v = cost(spec, ref, state, cmds, i, c);
                        if (v < bestCost - 1e-3f) {
                            bestCost = v;
                            best = c;
                        }
                    }
                }
            }
            cmds.set(i, best);
            apply(spec, state, best);
        }
    }

    private static void apply(Motors.Spec spec, MotorSim.State s, Timeline.Cmd c) {
        s.advance(MotorSim.effective(spec, s, c));
        s.goal = c.deg;
        s.speed = spec.actual(c.speed);
        s.lastSentMs = c.tMs;
    }

    /** 換成 candidate 後，從現在到「下兩個指令」生效為止的平方誤差總和。 */
    private static float cost(Motors.Spec spec, float[] ref, MotorSim.State from, List<Timeline.Cmd> cmds, int i,
                              Timeline.Cmd candidate) {
        MotorSim.State s = from.copy();
        int end = i + 3 < cmds.size() ? cmds.get(i + 3).tMs : cmds.get(cmds.size() - 1).tMs + 1500;
        end = Math.min(end, (ref.length - 1) * STEP_MS);
        int g = (int) Math.ceil(s.tMs / STEP_MS);
        float sum = 0f;
        for (int k = i; k <= Math.min(i + 2, cmds.size() - 1); k++) {
            Timeline.Cmd c = k == i ? candidate : cmds.get(k);
            float eff = MotorSim.effective(spec, s, c);
            for (; g * STEP_MS < Math.min(eff, end); g++) {
                s.advance(g * STEP_MS);
                sum += (s.pos - ref[g]) * (s.pos - ref[g]);
            }
            apply(spec, s, c);
        }
        for (; g * STEP_MS <= end; g++) {
            s.advance(g * STEP_MS);
            sum += (s.pos - ref[g]) * (s.pos - ref[g]);
        }
        return sum;
    }

    /** Douglas-Peucker：保留最少的轉折點，折線與原曲線誤差 ≤ {@link #SIMPLIFY_DEG}。 */
    static List<Integer> simplify(float[] v) {
        boolean[] keep = new boolean[v.length];
        keep[0] = keep[v.length - 1] = true;
        split(v, 0, v.length - 1, keep);
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < v.length; i++) {
            if (keep[i]) {
                out.add(i);
            }
        }
        return out;
    }

    private static void split(float[] v, int a, int b, boolean[] keep) {
        float worst = SIMPLIFY_DEG;
        int at = -1;
        for (int i = a + 1; i < b; i++) {
            float d = Math.abs(v[i] - (v[a] + (v[b] - v[a]) * (i - a) / (b - a)));
            if (d > worst) {
                worst = d;
                at = i;
            }
        }
        if (at >= 0) {
            keep[at] = true;
            split(v, a, at, keep);
            split(v, at, b, keep);
        }
    }
}
