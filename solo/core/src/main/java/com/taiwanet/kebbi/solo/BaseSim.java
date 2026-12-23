package com.taiwanet.kebbi.solo;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 底盤的前向模型：指令 → 延遲 {@link BaseSpec#latencyMs} → 以有限加速度趨近指令速度 → 積分出位置與朝向。
 *
 * <p>規劃（預先試播）、安全檢查（煞車距離）、互動模式（推算鏡頭拍到之後自己轉了多少）都用它。
 * 輪子有沒有打滑、地板摩擦都不算；女媧 SDK 沒有里程計，實機上也只能靠這個推算位置。
 * solo/sim/play_base.py 另外寫了一份同樣規則的模型，用來交叉檢查。
 */
public final class BaseSim {

    /** 模擬步長（ms）。 */
    public static final int STEP_MS = 10;

    private static final class Pending {
        final float atMs, v, w;

        Pending(float atMs, float v, float w) {
            this.atMs = atMs;
            this.v = v;
            this.w = w;
        }
    }

    private final BaseSpec spec;
    /** 位置（m）、朝向（°）、實際速度、目前生效的指令速度。 */
    public float tMs, x, y, heading, v, w, cmdV, cmdW;
    private final Deque<Pending> pending = new ArrayDeque<>();

    public BaseSim(BaseSpec spec) {
        this.spec = spec;
    }

    public BaseSim copy() {
        BaseSim s = new BaseSim(spec);
        s.tMs = tMs;
        s.x = x;
        s.y = y;
        s.heading = heading;
        s.v = v;
        s.w = w;
        s.cmdV = cmdV;
        s.cmdW = cmdW;
        s.pending.addAll(pending);
        return s;
    }

    /** 在 atMs 送出指令（不得早於目前時間）。 */
    public void command(float atMs, float v, float w) {
        advance(atMs);
        pending.addLast(new Pending(atMs + spec.latencyMs, v, w));
    }

    /** 推進到 toMs。 */
    public void advance(float toMs) {
        while (tMs < toMs - 1e-3f) {
            float next = Math.min(toMs, tMs + STEP_MS);
            while (!pending.isEmpty() && pending.peekFirst().atMs <= next) {
                Pending p = pending.peekFirst();
                if (p.atMs > tMs) {
                    integrate(p.atMs - tMs);
                }
                pending.removeFirst();
                cmdV = p.v;
                cmdW = p.w;
            }
            integrate(next - tMs);
        }
    }

    private void integrate(float dtMs) {
        float dt = dtMs / 1000f;
        float v0 = v, w0 = w;
        v = approach(v, cmdV, spec.linearAccel * dt);
        w = approach(w, cmdW, spec.angularAccel * dt);
        float wm = (w0 + w) / 2f, vm = (v0 + v) / 2f;
        double mid = Math.toRadians(heading + wm * dt / 2f);
        x += (float) (vm * dt * Math.cos(mid));
        y += (float) (vm * dt * Math.sin(mid));
        heading += wm * dt;
        tMs += dtMs;
    }

    private static float approach(float from, float to, float step) {
        return from + Math.max(-step, Math.min(step, to - from));
    }

    public float distance() {
        return (float) Math.hypot(x, y);
    }

    /** 還沒生效或還在加減速。 */
    public boolean moving() {
        return !pending.isEmpty() || Math.abs(v) > 1e-4f || Math.abs(w) > 1e-3f || cmdV != 0f || cmdW != 0f;
    }

    /** 最後一個指令（含還沒生效的）。 */
    public float lastV() {
        return pending.isEmpty() ? cmdV : pending.peekLast().v;
    }

    public float lastW() {
        return pending.isEmpty() ? cmdW : pending.peekLast().w;
    }
}
