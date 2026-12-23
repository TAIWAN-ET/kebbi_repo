package com.taiwanet.kebbi.solo;

import java.util.List;

/**
 * 單顆馬達的前向模擬：指令送出 → 延遲 → 以實測轉速等速轉向目標 → 最後幾度指數趨近。
 *
 * <p>排時器用它「先試播一次」再決定何時送、送多快；和 solo/sim/play_timeline.py、
 * solo/library/fit_motors.py 是同一個模型。
 */
final class MotorSim {

    /** 馬達的狀態：在 tMs 時位於 pos，正以 speed（°/s）轉向 goal。 */
    static final class State {
        float tMs, pos, goal, speed;
        /** 趨近時間常數（秒）。 */
        float tau;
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
            s.tau = tau;
            s.lastSentMs = lastSentMs;
            return s;
        }

        void advance(float to) {
            float dt = (to - tMs) / 1000f;
            if (dt <= 0f) {
                return;
            }
            tMs = to;
            float d = goal - pos, left = Math.abs(d);
            if (speed <= 0f || left == 0f) {
                return;
            }
            float sign = Math.signum(d);
            float knee = speed * tau;
            if (left > knee) {
                float cruise = (left - knee) / speed;
                if (dt <= cruise || tau <= 0f) {
                    pos += sign * Math.min(left, speed * dt);
                    return;
                }
                dt -= cruise;
                left = knee;
            }
            pos = goal - sign * left * (float) Math.exp(-dt / tau);
        }

        /** 這個指令生效（模型推進到生效那一刻，換目標與轉速）。 */
        void command(Motors.Spec m, Timeline.Cmd c) {
            advance(effective(m, this, c));
            goal = c.deg;
            speed = m.actual(c.speed);
            tau = m.tauMs / 1000f;
            lastSentMs = c.tMs;
        }
    }

    private MotorSim() {
    }

    /** 指令生效的時刻。 */
    static float effective(Motors.Spec m, State s, Timeline.Cmd c) {
        boolean moving = c.tMs - s.lastSentMs < Motors.MOVING_WINDOW_MS;
        return Math.max(s.tMs, c.tMs + m.delay(moving));
    }

    /** 用一連串同馬達的指令產生等間隔的實際角度（第一個樣本在時間 0；指令可以早於 0）。 */
    static float[] run(Motors.Spec m, float start, List<Timeline.Cmd> cmds, int stepMs, int samples) {
        float[] out = new float[samples];
        State s = new State(start);
        s.tMs = cmds.isEmpty() ? 0f : Math.min(0f, cmds.get(0).tMs);
        int next = 0;
        for (int i = 0; i < samples; i++) {
            float t = i * stepMs;
            while (next < cmds.size() && effective(m, s, cmds.get(next)) <= t) {
                s.command(m, cmds.get(next++));
            }
            s.advance(t);
            out[i] = s.pos;
        }
        return out;
    }
}
