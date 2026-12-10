package com.example.myapplication.ondevice;

import java.util.Locale;

/**
 * 動作庫的一個條目（規格書的 Token／Primitive）：一個肢體的一組馬達目標角度。
 *
 * <p>規格書 FR-3 要求每個動作含「各馬達目標角度、時長與速度」。這裡把它拆成兩半：
 * <ul>
 *   <li>目標角度（本類別，離線建好、存在動作庫）；</li>
 *   <li>時長與速度（跟「從哪個姿勢出發」有關，由 {@link KebbiHardware} 的實測模型在執行時算：
 *       {@link #transitionMs}），起訖姿態就是前後兩個 KeyPose（FR-5）。</li>
 * </ul>
 * 這樣動作庫只要 O(N) 個條目，不必存 O(N²) 個「從 A 到 B」的動作。
 */
public final class KeyPose {

    /** 在所屬肢體動作庫中的索引。 */
    public final int index;
    public final Limb limb;
    /** 馬達角度，順序同 {@link Limb#motors}。 */
    public final float[] joints;
    /**
     * 配對用的描述子：
     * 手臂 = {前, 外, 上, 肘彎曲度(0~80)}（上臂單位向量 + 彎肘）；頭 = {pitch, yaw}（機器人角度）。
     */
    public final float[] descriptor;

    public KeyPose(int index, Limb limb, float[] joints, float[] descriptor) {
        this.index = index;
        this.limb = limb;
        this.joints = joints;
        this.descriptor = descriptor;
    }

    /**
     * 從 from 姿勢以實測最快速度轉到這個姿勢要多久（ms），取最慢的那顆馬達。
     *
     * @param from   起點角度（同順序）；null 視為已在此姿勢
     * @param moving 馬達是否已在動（決定起動延遲是 35 ms 還是 145~210 ms）
     */
    public float transitionMs(float[] from, boolean moving) {
        if (from == null) {
            return 0f;
        }
        float worst = 0f;
        for (int i = 0; i < joints.length; i++) {
            if (Math.abs(joints[i] - from[i]) < 1f) {
                continue;
            }
            worst = Math.max(worst, KebbiHardware.fastestTravelMs(limb.motors[i], from[i], joints[i], moving));
        }
        return worst;
    }

    public String id() {
        StringBuilder sb = new StringBuilder(limb.name()).append('#').append(index).append('[');
        for (int i = 0; i < joints.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(String.format(Locale.US, "%.0f", joints[i]));
        }
        return sb.append(']').toString();
    }
}
