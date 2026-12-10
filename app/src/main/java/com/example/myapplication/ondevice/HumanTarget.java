package com.example.myapplication.ondevice;

import com.example.myapplication.model.PoseFeature;

/**
 * 一個時間點的人體目標，已換成「跟動作庫描述子同一個空間」：
 * 頭＝機器人角度（和 RobotMapper 同樣的倍率），手臂＝上臂單位向量 + 彎肘度數。
 *
 * <p>把轉換集中在這裡，攔截（{@link PlausibilityGate}）、預測（{@link MotionPredictor}）、
 * 配對（{@link MotionMatcher}）都只看這幾個數字，不必知道 MediaPipe 或 PoseFeature 的 30 個欄位。
 */
public final class HumanTarget {

    /** 和 RobotMapper 相同的頭部倍率。 */
    public static final float HEAD_YAW_SCALE = 1.35f, HEAD_PITCH_SCALE = 1.4f;
    /** 和 RobotMapper 相同的休息角。 */
    public static final float ARM_REST_DEG = 20f, ELBOW_REST_DEG = 175f;

    public long timeMs;

    public boolean headValid;
    /** 機器人頭的目標（度）：pitch（M1，正＝低頭）、yaw（M2，正＝往機器人自己的左邊）。 */
    public float headPitch, headYaw;

    public boolean leftValid, rightValid;
    /** 上臂單位向量 (前, 外, 上)。 */
    public final float[] leftDir = new float[3], rightDir = new float[3];
    /** 彎肘度數（0＝打直，正＝彎）。 */
    public float leftBend, rightBend;

    public HumanTarget() {
    }

    public HumanTarget copy() {
        HumanTarget t = new HumanTarget();
        t.timeMs = timeMs;
        t.headValid = headValid;
        t.headPitch = headPitch;
        t.headYaw = headYaw;
        t.leftValid = leftValid;
        t.rightValid = rightValid;
        System.arraycopy(leftDir, 0, t.leftDir, 0, 3);
        System.arraycopy(rightDir, 0, t.rightDir, 0, 3);
        t.leftBend = leftBend;
        t.rightBend = rightBend;
        return t;
    }

    public boolean valid(Limb limb) {
        switch (limb) {
            case HEAD:
                return headValid;
            case LEFT_ARM:
                return leftValid;
            default:
                return rightValid;
        }
    }

    public void setValid(Limb limb, boolean v) {
        switch (limb) {
            case HEAD:
                headValid = v;
                break;
            case LEFT_ARM:
                leftValid = v;
                break;
            default:
                rightValid = v;
        }
    }

    public float[] dir(Limb limb) {
        return limb == Limb.LEFT_ARM ? leftDir : rightDir;
    }

    public float bend(Limb limb) {
        return limb == Limb.LEFT_ARM ? leftBend : rightBend;
    }

    /**
     * 由 PoseFeature 建立。
     *
     * @param mirror 互動模式面對面時建議 true：人的左手 → 機器人右手、頭左右反向（像照鏡子）。
     *               舞蹈影片沿用 RobotMapper 的不鏡像。
     */
    public static HumanTarget from(PoseFeature f, long timeMs, boolean mirror) {
        HumanTarget t = new HumanTarget();
        t.timeMs = timeMs;
        if (f == null) {
            return t;
        }
        t.headValid = f.headConfident;
        t.headYaw = f.headYaw * HEAD_YAW_SCALE * (mirror ? -1f : 1f);
        t.headPitch = -f.headPitch * HEAD_PITCH_SCALE;

        boolean lv = f.leftArmConfident, rv = f.rightArmConfident;
        float[] ld = armDir(f, true), rd = armDir(f, false);
        float lb = bend(f.leftElbowAngle), rb = bend(f.rightElbowAngle);
        if (mirror) {
            t.leftValid = rv;
            t.rightValid = lv;
            copy3(rd, t.leftDir);
            copy3(ld, t.rightDir);
            t.leftBend = rb;
            t.rightBend = lb;
        } else {
            t.leftValid = lv;
            t.rightValid = rv;
            copy3(ld, t.leftDir);
            copy3(rd, t.rightDir);
            t.leftBend = lb;
            t.rightBend = rb;
        }
        return t;
    }

    private static float bend(float elbowAngle) {
        return Math.max(0f, Math.min(180f, ELBOW_REST_DEG - elbowAngle));
    }

    /** 有深度用 3D 方向；沒有就用抬升角在正面平面上近似（和 RobotMapper 2D 退路同一個假設：正面拍、往側邊抬）。 */
    private static float[] armDir(PoseFeature f, boolean left) {
        float[] d = new float[3];
        if (f.hasArmDirection) {
            d[0] = left ? f.leftArmForward : f.rightArmForward;
            d[1] = left ? f.leftArmOut : f.rightArmOut;
            d[2] = left ? f.leftArmUp : f.rightArmUp;
            if (ArmKinematics.normalize(d)) {
                return d;
            }
        }
        float lift = Math.max(0f, Math.min(180f, (left ? f.leftArmAngle : f.rightArmAngle) - ARM_REST_DEG));
        double r = Math.toRadians(lift);
        d[0] = 0f;
        d[1] = (float) Math.sin(r);
        d[2] = (float) -Math.cos(r);
        return d;
    }

    private static void copy3(float[] a, float[] b) {
        b[0] = a[0];
        b[1] = a[1];
        b[2] = a[2];
    }
}
