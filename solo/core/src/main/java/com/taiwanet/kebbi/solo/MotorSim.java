package com.taiwanet.kebbi.solo;

import java.util.List;

/**
 * 單顆馬達的前向模擬：指令送出 → 延遲 → 以實測轉速等速轉到目標。
 *
 * <p>排時器用它「先試播一次」再決定何時送、送多快；和 solo/sim/play_timeline.py 是同一個模型。
 */
final class MotorSim {

    /** 馬達的狀態：在 tMs 時位於 pos，正以 speed（°/s）轉向 goal。 */
    static final class State {
        float tMs, pos, goal, speed;
        float lastSentMs = Float.NEGATIVE_INFINITY;

        State(float pos) {
            this.pos = pos;
            this.goal = pos;
        }

        State copy() {
            State s = new State(pos);
            s.tMs = tMs;
            s.goal = goal;
            s.speed = speed;
            s.lastSentMs = lastSentMs;
            return s;
        }

        void advance(float to) {
            float dt = to - tMs;
            if (dt <= 0f) {
                return;
            }
            float step = speed * dt / 1000f, d = goal - pos;
            pos += Math.max(-step, Math.min(step, d));
            tMs = to;
        }
    }

    private MotorSim() {
    }

    /** 指令生效的時刻。 */
    static float effective(Motors.Spec m, State s, Timeline.Cmd c) {
        boolean moving = c.tMs - s.lastSentMs < Motors.MOVING_WINDOW_MS;
        return Math.max(s.tMs, c.tMs + m.delay(moving));
    }

    /** 用一連串同馬達的指令產生等間隔的實際角度。 */
    static float[] run(Motors.Spec m, float start, List<Timeline.Cmd> cmds, int stepMs, int samples) {
        float[] out = new float[samples];
        State s = new State(start);
        int next = 0;
        float eff = cmds.isEmpty() ? 0f : effective(m, s, cmds.get(0));
        for (int i = 0; i < samples; i++) {
            float t = i * stepMs;
            while (next < cmds.size() && eff <= t) {
                Timeline.Cmd c = cmds.get(next++);
                s.advance(eff);
                s.goal = c.deg;
                s.speed = m.actual(c.speed);
                s.lastSentMs = c.tMs;
                if (next < cmds.size()) {
                    eff = effective(m, s, cmds.get(next));
                }
            }
            s.advance(t);
            out[i] = s.pos;
        }
        return out;
    }
}
