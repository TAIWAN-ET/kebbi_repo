package com.example.myapplication.ondevice;

/**
 * 輸入攔截（FR-8，規格書 v0.6 FR-6）：單位時間內的變化超過人體物理上限時，判定為姿態模型的錯誤
 * （左右手對調、短暫遮擋、偵測到背景的人），這個肢體保持前一個可信值。
 *
 * <p>為了不誤殺真正的快動作（NFR-8）：被攔下的新值如果<b>連續 {@link #confirmFrames} 幀彼此一致</b>
 * （彼此之間的變化在上限內），就承認它是真的，接受新位置。代價是真正的極快動作會晚 1 個取樣點。
 *
 * <p>門檻是【建議】值（附錄 F #3 待決：建議以影片資料的角速度 P99 統計）。數字的來源：
 * 舞蹈中上臂方向角速度峰值大約數百 °/s，手肘更快；頭部轉動較慢。門檻刻意放寬到峰值以上，
 * 只攔明顯不可能的跳變（例如 200 ms 內上臂翻 180°＝900°/s 的左右對調）。
 */
public final class PlausibilityGate {

    /** 上臂方向最大角速度（°/s）。 */
    public float maxArmDirSpeed = 720f;
    /** 彎肘最大角速度（°/s）。 */
    public float maxBendSpeed = 900f;
    /** 頭（機器人角度空間，已乘倍率）最大角速度（°/s）。 */
    public float maxHeadSpeed = 500f;
    /** 連續幾幀一致才承認被攔下的新值。 */
    public int confirmFrames = 2;
    /** 相鄰兩幀時間差下限（避免 dt≈0 時除出無限大）。 */
    private static final float MIN_DT_S = 0.03f;

    private final HumanTarget[] accepted = new HumanTarget[3];
    private final HumanTarget[] pending = new HumanTarget[3];
    private final int[] pendingCount = new int[3];

    public int rejectedCount;
    public int recoveredCount;
    public int invalidCount;

    /** 重設（換影片 / 重新開始互動）。 */
    public void reset() {
        for (int i = 0; i < 3; i++) {
            accepted[i] = null;
            pending[i] = null;
            pendingCount[i] = 0;
        }
        rejectedCount = recoveredCount = invalidCount = 0;
    }

    /**
     * 檢查一個輸入；回傳攔截後的目標（同一個物件會被修改：被攔下的肢體換回上一個可信值，
     * 沒有可信值時標成 invalid）。
     */
    public HumanTarget check(HumanTarget in) {
        for (Limb limb : Limb.values()) {
            int i = limb.ordinal();
            if (!in.valid(limb)) {
                invalidCount++;
                restore(in, limb, accepted[i]);
                continue;
            }
            HumanTarget prev = accepted[i];
            if (prev == null || plausible(prev, in, limb)) {
                accepted[i] = in.copy();
                pending[i] = null;
                pendingCount[i] = 0;
                continue;
            }
            // 跳變：看它是不是和上一個被攔下的值一致（連續出現＝真的動了）
            rejectedCount++;
            if (pending[i] != null && plausible(pending[i], in, limb)) {
                pendingCount[i]++;
            } else {
                pendingCount[i] = 1;
            }
            pending[i] = in.copy();
            if (pendingCount[i] >= confirmFrames) {
                recoveredCount++;
                accepted[i] = in.copy();
                pending[i] = null;
                pendingCount[i] = 0;
                continue;
            }
            restore(in, limb, prev);
        }
        return in;
    }

    private boolean plausible(HumanTarget a, HumanTarget b, Limb limb) {
        float dt = Math.max(MIN_DT_S, Math.abs(b.timeMs - a.timeMs) / 1000f);
        if (limb == Limb.HEAD) {
            float d = Math.max(Math.abs(a.headPitch - b.headPitch), Math.abs(a.headYaw - b.headYaw));
            return d / dt <= maxHeadSpeed;
        }
        float dirDeg = ArmKinematics.angleDeg(a.dir(limb), b.dir(limb));
        float bendDeg = Math.abs(a.bend(limb) - b.bend(limb));
        return dirDeg / dt <= maxArmDirSpeed && bendDeg / dt <= maxBendSpeed;
    }

    /** 把 in 的這個肢體換成 src 的值；src 為 null 時標成無效。 */
    private static void restore(HumanTarget in, Limb limb, HumanTarget src) {
        if (src == null) {
            in.setValid(limb, false);
            return;
        }
        in.setValid(limb, true);
        switch (limb) {
            case HEAD:
                in.headPitch = src.headPitch;
                in.headYaw = src.headYaw;
                break;
            case LEFT_ARM:
                System.arraycopy(src.leftDir, 0, in.leftDir, 0, 3);
                in.leftBend = src.leftBend;
                break;
            default:
                System.arraycopy(src.rightDir, 0, in.rightDir, 0, 3);
                in.rightBend = src.rightBend;
        }
    }
}
