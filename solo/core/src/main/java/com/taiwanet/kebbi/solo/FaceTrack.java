package com.taiwanet.kebbi.solo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 臉部表情：blendshape 分數 → 五種表情 → 不會閃爍的換臉事件。 */
public final class FaceTrack {

    public static final String[] NAMES = {"neutral", "happy", "surprised", "angry", "sad"};
    /** 換臉指令提早送的時間：補臉部服務與動畫過場。【估計值，待實機錄影校正】 */
    static final int LEAD_MS = 200;
    /** 新表情要持續這麼久才換；換了之後至少維持 HOLD_MS。 */
    static final int STABLE_MS = 500, HOLD_MS = 1200, LOST_MS = 3000;
    private static final float MIN_SCORE = 0.3f;

    /** 一次臉部取樣；scores 為 null 表示沒看到臉。順序同 {@link #NAMES}（neutral 固定 0）。 */
    public static final class Sample {
        public final long tMs;
        public final float[] scores;

        public Sample(long tMs, float[] scores) {
            this.tMs = tMs;
            this.scores = scores;
        }
    }

    private FaceTrack() {
    }

    /**
     * MediaPipe blendshape → 表情分數。門檻沿用先前用 1163 張標註照片調出的值
     * （整體準確率約 47%，拿不準時多半落在 neutral）。
     */
    public static float[] scores(Map<String, Float> b) {
        float smile = avg(b, "mouthSmileLeft", "mouthSmileRight");
        float frown = avg(b, "mouthFrownLeft", "mouthFrownRight");
        float inner = get(b, "browInnerUp");
        float up = (inner + avg(b, "browOuterUpLeft", "browOuterUpRight")) / 2f;
        float down = avg(b, "browDownLeft", "browDownRight");
        float jaw = get(b, "jawOpen"), stretch = avg(b, "mouthStretchLeft", "mouthStretchRight");
        float happy = ramp(smile, 0.05f, 0.6f), raised = ramp(up, 0.02f, 0.2f), open = ramp(jaw, 0.05f, 0.2f);
        float scowl = Math.max(ramp(down, 0.6f, 0.9f),
                ramp(down, 0.05f, 0.25f) * (0.15f + 0.85f * ramp(jaw + stretch, 0.15f, 0.3f)));
        float calm = 1f - happy;
        return new float[]{0f, happy, raised * open * calm, scowl * calm * (1f - raised),
                (0.85f * ramp(frown, 0.02f, 0.12f) + 0.15f * ramp(inner, 0.1f, 0.2f)) * calm * (1f - open)};
    }

    /** 分數最高且夠高的表情索引，否則 0（neutral）。 */
    public static int best(float[] s) {
        int best = 0;
        for (int i = 1; i < s.length; i++) {
            if (s[i] >= MIN_SCORE && s[i] > (best == 0 ? 0f : s[best])) {
                best = i;
            }
        }
        return best;
    }

    /** 逐次餵入取樣，決定何時換臉。互動模式直接用；舞蹈模式由 {@link #events} 包起來用。 */
    public static final class Switcher {
        private final float[] smooth = new float[NAMES.length];
        private int current = 0, pending = 0;
        private long pendingSince = 0, changedAt = Long.MIN_VALUE / 2, lastSeen = Long.MIN_VALUE / 2;

        /** @return 要換成的表情；不用換則為 null */
        public String next(Sample s) {
            int now;
            if (s.scores == null) {
                now = s.tMs - lastSeen > LOST_MS ? 0 : current;
            } else {
                lastSeen = s.tMs;
                for (int i = 0; i < smooth.length; i++) {
                    smooth[i] += 0.5f * (s.scores[i] - smooth[i]);
                }
                now = best(smooth);
            }
            if (now != pending) {
                pending = now;
                pendingSince = s.tMs;
            }
            if (pending == current || s.tMs - pendingSince < STABLE_MS || s.tMs - changedAt < HOLD_MS) {
                return null;
            }
            current = pending;
            changedAt = s.tMs;
            return NAMES[current];
        }
    }

    /** 整段取樣 → 換臉事件（時間已提前 {@link #LEAD_MS}）。 */
    public static List<Timeline.Face> events(List<Sample> samples) {
        List<Timeline.Face> out = new ArrayList<>();
        Switcher switcher = new Switcher();
        for (Sample s : samples) {
            String face = switcher.next(s);
            if (face != null) {
                // 離線知道表情從何時開始，換臉對齊「開始」而不是「確認」的時刻
                int earliest = out.isEmpty() ? 0 : out.get(out.size() - 1).tMs + HOLD_MS;
                out.add(new Timeline.Face((int) Math.max(earliest, switcher.pendingSince - LEAD_MS), face));
            }
        }
        return out;
    }

    private static float get(Map<String, Float> b, String k) {
        Float v = b.get(k);
        return v == null ? 0f : v;
    }

    private static float avg(Map<String, Float> b, String l, String r) {
        return (get(b, l) + get(b, r)) / 2f;
    }

    private static float ramp(float v, float lo, float hi) {
        return Math.max(0f, Math.min(1f, (v - lo) / (hi - lo)));
    }
}
