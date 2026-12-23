package com.taiwanet.kebbi.solo;

/**
 * 底盤指令的最後一道關卡（FR-15）：速度上限、移動範圍、隨時可停。
 *
 * <p>每個指令送出前先試算「照這個速度走到看門狗停車，再煞停」會停在哪裡；會超出範圍就降速，
 * 降到 0 還不行就只接受往回走的指令。規劃、互動模式、播放端都經過同一份檢查。
 *
 * <p>只能由同一條執行緒呼叫。
 */
public final class BaseGuard {

    private static final float[] SCALES = {1f, 0.75f, 0.5f, 0.3f, 0.15f, 0f};
    private static final int CHECK_MS = 50;

    public final BaseSpec spec;
    /** 依送出的指令推算的位置（實機沒有里程計）。 */
    private final BaseSim sim;
    private String tripped;
    /** 被降速或擋下的次數。 */
    public int limited;

    public BaseGuard(BaseSpec spec) {
        this.spec = spec;
        this.sim = new BaseSim(spec);
    }

    /** 緊急停止後就不再接受任何移動，直到新的一場。 */
    public void trip(String reason) {
        if (tripped == null) {
            tripped = reason;
        }
    }

    public String tripped() {
        return tripped;
    }

    /** 推算的現在位置（會先推進到 tMs）。 */
    public BaseSim at(float tMs) {
        sim.advance(Math.max(sim.tMs, tMs));
        return sim;
    }

    /** 從推算的狀態接著算（例如上一場結束的位置）。 */
    public void resume(BaseSim from) {
        sim.tMs = from.tMs;
        sim.x = from.x;
        sim.y = from.y;
        sim.heading = from.heading;
    }

    /**
     * 回傳可以送的速度 {v, w}，並記錄為已送出。
     *
     * @param v m/s，正 = 前進 @param w °/s，正 = 向左轉
     */
    public float[] gate(float tMs, float v, float w) {
        sim.advance(Math.max(sim.tMs, tMs));
        float t = sim.tMs;
        if (tripped != null) {
            v = 0f;
            w = 0f;
        }
        float cv = BaseSpec.clamp(v, -spec.maxLinear, spec.maxLinear);
        float cw = BaseSpec.clamp(w, -spec.maxAngular, spec.maxAngular);
        float[] out = pick(t, cv, cw);
        if (out[0] != v || out[1] != w) {
            limited += Math.abs(out[0] - v) > 1e-4f || Math.abs(out[1] - w) > 1e-3f ? 1 : 0;
        }
        sim.command(t, out[0], out[1]);
        return out;
    }

    private float[] pick(float t, float v, float w) {
        float allowed = violation(t, 0f, 0f);
        for (float sv : SCALES) {
            for (float sw : SCALES) {
                if (violation(t, v * sv, w * sw) <= allowed + 1e-4f) {
                    return new float[]{v * sv, w * sw};
                }
            }
        }
        return new float[]{0f, 0f};
    }

    /** 送出 (v, w)、照看門狗的時間跑完、再煞停，路上最糟超出範圍多少（0 = 都在範圍內）。 */
    float violation(float t, float v, float w) {
        BaseSim s = sim.copy();
        s.command(t, v, w);
        float worst = 0f, end = t + spec.watchdogMs;
        for (float u = t; u <= end; u += CHECK_MS) {
            s.advance(u);
            worst = Math.max(worst, outside(s));
        }
        s.command(end, 0f, 0f);
        for (float u = end; s.moving() && u < end + 5000; u += CHECK_MS) {
            s.advance(u);
            worst = Math.max(worst, outside(s));
        }
        return worst;
    }

    private float outside(BaseSim s) {
        float r = Math.max(0f, s.distance() - spec.radius) / Math.max(0.01f, spec.radius);
        float a = Math.max(0f, Math.abs(s.heading) - spec.maxYaw) / Math.max(1f, spec.maxYaw);
        return r + a;
    }
}
