package com.taiwanet.kebbi.solo;

/** 等間隔取樣的 10 顆馬達目標角度：分析端與排時端之間的共同格式。 */
public final class JointTrack {

    public final int stepMs;
    /** [取樣][馬達 1~10]。 */
    public final float[][] q;

    public JointTrack(int stepMs, int samples) {
        this.stepMs = stepMs;
        this.q = new float[samples][Motors.COUNT + 1];
    }

    public long durationMs() {
        return (long) (q.length - 1) * stepMs;
    }

    public float at(int motor, float tMs) {
        float f = Math.max(0f, Math.min(q.length - 1, tMs / stepMs));
        int i = Math.min((int) f, q.length - 2);
        if (i < 0) {
            return q[0][motor];
        }
        return q[i][motor] + (q[i + 1][motor] - q[i][motor]) * (f - i);
    }

    public void pose(float tMs, float[] out) {
        for (int m = 1; m <= Motors.COUNT; m++) {
            out[m] = at(m, tMs);
        }
    }

    /** 對時間做高斯平滑（零相位）。 */
    void smooth(float sigmaMs) {
        smooth(sigmaMs, 1, Motors.COUNT);
    }

    /** 只平滑編號 first 到 last 的馬達。 */
    void smooth(float sigmaMs, int first, int last) {
        int r = Math.max(1, Math.round(2.5f * sigmaMs / stepMs));
        float[][] src = new float[q.length][];
        for (int i = 0; i < q.length; i++) {
            src[i] = q[i].clone();
        }
        for (int i = 0; i < q.length; i++) {
            float w = 0f;
            float[] sum = new float[Motors.COUNT + 1];
            for (int k = -r; k <= r; k++) {
                int j = Math.max(0, Math.min(q.length - 1, i + k));
                float d = k * stepMs / sigmaMs, g = (float) Math.exp(-0.5f * d * d);
                w += g;
                for (int m = first; m <= last; m++) {
                    sum[m] += g * src[j][m];
                }
            }
            for (int m = first; m <= last; m++) {
                q[i][m] = sum[m] / w;
            }
        }
    }
}
