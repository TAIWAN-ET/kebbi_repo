package com.taiwanet.kebbi.solo;

import java.util.ArrayList;
import java.util.List;

/**
 * 離線姿態清理（舞蹈模式）：去掉單幀跳點、補短暫遮擋、零相位平滑。
 *
 * <p>離線才看得到「之後」的幀，所以平滑不會造成延遲；互動模式用 {@link LiveFilter}。
 */
public final class PoseCleaner {

    /** 低於這個分數的關鍵點當作沒看到。 */
    public static final float MIN_SCORE = 0.25f;
    /** 這麼短的缺口用前後幀補起來。 */
    static final long MAX_GAP_MS = 400;
    private static final float SMOOTH_SIGMA_MS = 50f;

    private PoseCleaner() {
    }

    public static List<PoseFrame> clean(List<PoseFrame> in) {
        List<PoseFrame> out = new ArrayList<>();
        for (PoseFrame f : in) {
            out.add(f.copy());
        }
        for (int k = 0; k < PoseFrame.COUNT; k++) {
            dropSpikes(out, k);
            fillGaps(out, k);
            smooth(out, k);
        }
        return out;
    }

    /** 和前後兩幀都差很遠、但前後兩幀彼此接近 → 這一幀是誤判。 */
    private static void dropSpikes(List<PoseFrame> f, int k) {
        for (int i = 1; i + 1 < f.size(); i++) {
            PoseFrame a = f.get(i - 1), b = f.get(i), c = f.get(i + 1);
            if (a.score[k] < MIN_SCORE || b.score[k] < MIN_SCORE || c.score[k] < MIN_SCORE) {
                continue;
            }
            float ab = dist(a, b, k), bc = dist(b, c, k), ac = dist(a, c, k);
            float size = bodySize(b);
            if (Math.min(ab, bc) > 0.35f * size && ac < 0.4f * Math.min(ab, bc)) {
                b.score[k] = 0f;
            }
        }
    }

    private static void fillGaps(List<PoseFrame> f, int k) {
        int last = -1;
        for (int i = 0; i < f.size(); i++) {
            if (f.get(i).score[k] < MIN_SCORE) {
                continue;
            }
            if (last >= 0 && i - last > 1 && f.get(i).tMs - f.get(last).tMs <= MAX_GAP_MS) {
                PoseFrame a = f.get(last), b = f.get(i);
                for (int j = last + 1; j < i; j++) {
                    PoseFrame c = f.get(j);
                    float r = (c.tMs - a.tMs) / (float) (b.tMs - a.tMs);
                    c.x[k] = a.x[k] + (b.x[k] - a.x[k]) * r;
                    c.y[k] = a.y[k] + (b.y[k] - a.y[k]) * r;
                    c.score[k] = Math.min(a.score[k], b.score[k]);
                }
            }
            last = i;
        }
    }

    private static void smooth(List<PoseFrame> f, int k) {
        int n = f.size();
        float[] sx = new float[n], sy = new float[n];
        for (int i = 0; i < n; i++) {
            PoseFrame c = f.get(i);
            if (c.score[k] < MIN_SCORE) {
                continue;
            }
            float w = 0, x = 0, y = 0;
            for (int j = Math.max(0, i - 3); j <= Math.min(n - 1, i + 3); j++) {
                PoseFrame o = f.get(j);
                if (o.score[k] < MIN_SCORE) {
                    continue;
                }
                float d = (o.tMs - c.tMs) / SMOOTH_SIGMA_MS;
                float g = (float) Math.exp(-0.5f * d * d) * o.score[k];
                w += g;
                x += g * o.x[k];
                y += g * o.y[k];
            }
            sx[i] = x / w;
            sy[i] = y / w;
        }
        for (int i = 0; i < n; i++) {
            if (f.get(i).score[k] >= MIN_SCORE) {
                f.get(i).x[k] = sx[i];
                f.get(i).y[k] = sy[i];
            }
        }
    }

    private static float dist(PoseFrame a, PoseFrame b, int k) {
        return (float) Math.hypot(a.x[k] - b.x[k], a.y[k] - b.y[k]);
    }

    /** 粗略的身體大小：所有看得到的上半身關鍵點的外框對角線一半。 */
    private static float bodySize(PoseFrame f) {
        float x0 = Float.MAX_VALUE, x1 = -Float.MAX_VALUE, y0 = Float.MAX_VALUE, y1 = -Float.MAX_VALUE;
        for (int k = 0; k <= PoseFrame.R_HIP; k++) {
            if (f.score[k] >= MIN_SCORE) {
                x0 = Math.min(x0, f.x[k]);
                x1 = Math.max(x1, f.x[k]);
                y0 = Math.min(y0, f.y[k]);
                y1 = Math.max(y1, f.y[k]);
            }
        }
        return x1 > x0 ? (float) Math.hypot(x1 - x0, y1 - y0) / 2f : 1f;
    }
}
