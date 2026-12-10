package com.example.myapplication.ondevice;

import com.example.myapplication.robot.RobotMotor;

/**
 * 三個獨立配對的肢體：頭、左臂、右臂。
 *
 * <p>動作庫分肢體建：頭 ~100 個姿勢、每隻手 ~數百個姿勢。若把 10 顆馬達一起建成整身姿勢，
 * 組合數是三者相乘（上千萬），在 Kebbi 的 CPU 上不可能遍歷；分肢體後遍歷量是三者相加。
 * 兩手之間只有「會不會互撞」這一個耦合，由 {@link CollisionGuard#pairSafe} 處理。
 */
public enum Limb {
    /** 頭：joints = {NECK_PITCH(M1), NECK_YAW(M2)}。 */
    HEAD(new int[]{RobotMotor.NECK_PITCH, RobotMotor.NECK_YAW}),
    /** 左臂：joints = {肩 Z, 肩 Y, 肩 X, 肘}。 */
    LEFT_ARM(new int[]{RobotMotor.LEFT_SHOULDER_Z, RobotMotor.LEFT_SHOULDER_Y,
            RobotMotor.LEFT_SHOULDER_X, RobotMotor.LEFT_ELBOW_Y}),
    /** 右臂：joints = {肩 Z, 肩 Y, 肩 X, 肘}。 */
    RIGHT_ARM(new int[]{RobotMotor.RIGHT_SHOULDER_Z, RobotMotor.RIGHT_SHOULDER_Y,
            RobotMotor.RIGHT_SHOULDER_X, RobotMotor.RIGHT_ELBOW_Y});

    /** 這個肢體的馬達 id，順序固定（KeyPose.joints 用同一順序）。 */
    public final int[] motors;

    Limb(int[] motors) {
        this.motors = motors;
    }

    /** 手臂關節在 joints 陣列中的位置。 */
    public static final int ARM_Z = 0, ARM_Y = 1, ARM_X = 2, ARM_ELBOW = 3;
    /** 頭關節在 joints 陣列中的位置。 */
    public static final int HEAD_PITCH = 0, HEAD_YAW = 1;
}
