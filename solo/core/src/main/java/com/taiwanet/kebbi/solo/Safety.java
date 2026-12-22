package com.taiwanet.kebbi.solo;

/** 送指令前的安全修正：角度夾在限位內，會碰撞的姿勢推開到留有間隙為止。 */
public final class Safety {

    /** 膠囊模型的最小間隙（公尺）。膠囊本身已比零件外形略大。 */
    public static final float MARGIN = 0.004f;

    private final Library lib;

    public Safety(Library lib) {
        this.lib = lib;
    }

    /**
     * 把 q 修成安全姿勢（就地修改）。
     *
     * <p>做法：對每顆馬達試 ±4°，挑「間隙增加最多」的一步走，直到間隙足夠；
     * 走 40 步還不行就整個往休息姿勢收。
     *
     * @return 原本就安全則為 true
     */
    public boolean resolve(float[] q, float margin) {
        lib.motors.clamp(q);
        float d = lib.body.clearance(q);
        if (d >= margin) {
            return true;
        }
        for (int step = 0; step < 40 && d < margin; step++) {
            int bestMotor = 0;
            float bestAngle = 0f, bestD = d;
            for (int m = 1; m <= Motors.COUNT; m++) {
                float keep = q[m];
                for (int s = -1; s <= 1; s += 2) {
                    q[m] = lib.motors.get(m).clamp(keep + s * 4f);
                    float c = lib.body.clearance(q);
                    if (c > bestD + 1e-5f) {
                        bestD = c;
                        bestMotor = m;
                        bestAngle = q[m];
                    }
                }
                q[m] = keep;
            }
            if (bestMotor == 0) {
                break;
            }
            q[bestMotor] = bestAngle;
            d = bestD;
        }
        float[] rest = Library.restPose();
        for (int i = 0; i < 10 && d < margin; i++) {
            for (int m = 1; m <= Motors.COUNT; m++) {
                q[m] += (rest[m] - q[m]) * 0.3f;
            }
            d = lib.body.clearance(q);
        }
        return false;
    }

    /** 修正整條軌跡，再輕微平滑，避免修正造成的折角。 @return 修正過的取樣數 */
    public int resolve(JointTrack track, float margin) {
        int fixed = 0;
        for (int round = 0; round < 3; round++) {
            int now = 0;
            for (float[] q : track.q) {
                if (!resolve(q, margin)) {
                    now++;
                }
            }
            if (round == 0) {
                fixed = now;
            }
            if (now == 0 || round == 2) {
                break;              // 最後一輪停在「修正後」，不再平滑
            }
            track.smooth(track.stepMs * 0.8f);
        }
        return fixed;
    }
}
