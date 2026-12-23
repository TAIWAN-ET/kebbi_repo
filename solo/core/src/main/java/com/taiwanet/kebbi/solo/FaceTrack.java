package com.taiwanet.kebbi.solo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 臉部表情：blendshape 分數 → 五種表情 → 不會閃爍的換臉事件。 */
public final class FaceTrack {

    /** 參數都在 {@link FaceRules}，電腦連線版也讀同一份。 */
    public static final String[] NAMES = FaceRules.NAMES;
    static final int LEAD_MS = FaceRules.LEAD_MS;
    static final int STABLE_MS = FaceRules.STABLE_MS, HOLD_MS = FaceRules.HOLD_MS, LOST_MS = FaceRules.LOST_MS;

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

    /** MediaPipe blendshape → 表情分數，見 {@link FaceRules#scores}。 */
    public static float[] scores(Map<String, Float> b) {
        return FaceRules.scores(b);
    }

    /** 分數最高且夠高的表情索引，否則 0（neutral），見 {@link FaceRules#best}。 */
    public static int best(float[] s) {
        return FaceRules.best(s);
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
}
