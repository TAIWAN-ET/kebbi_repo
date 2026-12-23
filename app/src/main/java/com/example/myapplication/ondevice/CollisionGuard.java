package com.example.myapplication.ondevice;

/**
 * 碰撞排除規則（NFR-11）。動作庫建庫時排除單臂危險姿勢，配對後再檢查兩手是否互撞。
 *
 * <p>規則來源是 PyBullet 模擬（{@code bench_summary.md}、{@code motion_summary.md}），門檻是【建議】值，
 * 要用 {@code pc/sim/pybullet_sim.py} 或實機慢速驗證後再調：
 * <ul>
 *   <li>單臂：手臂接近下垂（肩 Y &gt; -40）又大幅內收（肩 Z &lt; -50）→ 下臂掃到底座/身體
 *       （模擬：M3/M7 = -85 時 lower_arm × footprint 4.8 mm）。</li>
 *   <li>單臂：手臂往後上方（肩 Y &gt; 10）同時內收（肩 Z &lt; -20）→ 機構上不合理，直接排除。</li>
 *   <li>雙臂：兩手都往前舉（-150 &lt; 肩 Y &lt; -40）且都內收（肩 Z &lt; -35）且都彎肘（&lt; -30）→
 *       兩隻下臂在胸前交叉（模擬：內建 ArmSSquare 左右下臂相交 36.6 mm）。</li>
 * </ul>
 */
public final class CollisionGuard {

    private CollisionGuard() {
    }

    /** 單臂姿勢是否安全。joints 順序見 {@link Limb}（z, y, x, elbow）。 */
    public static boolean armSafe(float[] j) {
        float z = j[Limb.ARM_Z], y = j[Limb.ARM_Y];
        if (y > -40f && z < -50f) {
            return false;
        }
        if (y > 10f && z < -20f) {
            return false;
        }
        return true;
    }

    /** 兩臂組合是否安全；任一為 null（保持不動）時只能保守地用目前姿勢判斷，由呼叫端傳入。 */
    public static boolean pairSafe(float[] left, float[] right) {
        if (left == null || right == null) {
            return true;
        }
        return !(foldedForward(left) && foldedForward(right));
    }

    private static boolean foldedForward(float[] j) {
        float y = j[Limb.ARM_Y];
        return y < -40f && y > -150f && j[Limb.ARM_Z] < -35f && j[Limb.ARM_ELBOW] < -30f;
    }
}
