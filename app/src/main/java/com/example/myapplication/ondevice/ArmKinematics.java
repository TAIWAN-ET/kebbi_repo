package com.example.myapplication.ondevice;

/**
 * Kebbi 手臂正向運動學（只算上臂方向），與 {@link com.example.myapplication.robot.RobotMapper#map} 的反解一致。
 *
 * <p>座標＝人/機器人自己的身體座標 (前, 外, 上)，手臂自然下垂為 (0, 0, -1)。
 * 肩的順序是「肩 Z（水平轉動）→ 肩 Y（往前上舉）→ 肩 X（側向外展）」：
 * <pre>dir = Rz(z) · Ry(y) · Rx(x) · (0, 0, -1)</pre>
 * 代入 z=0 得 (-cos x·sin y, sin x, -cos x·cos y)；代入 x=0 得 (-sin y·cos z, -sin y·sin z, -cos y)，
 * 兩者都和 RobotMapper.addArm3d 的反解公式相同（單元測試 {@code ArmKinematicsTest} 驗證）。
 * 左右手共用同一公式（右手軸向相反由 SDK / RobotMapper 一致處理，見 CALIBRATION.md 方向檢查）。
 */
public final class ArmKinematics {

    private ArmKinematics() {
    }

    /**
     * @param zDeg 肩 Z
     * @param yDeg 肩 Y
     * @param xDeg 肩 X
     * @param out  長度 3 的輸出 (前, 外, 上)
     */
    public static void upperArmDir(float zDeg, float yDeg, float xDeg, float[] out) {
        double z = Math.toRadians(zDeg), y = Math.toRadians(yDeg), x = Math.toRadians(xDeg);
        // Rx(x)·(0,0,-1) = (0, sin x, -cos x)
        double ax = 0, ay = Math.sin(x), az = -Math.cos(x);
        // Ry(y)：前' = 前·cos y + 上·sin y；上' = -前·sin y + 上·cos y
        double bx = ax * Math.cos(y) + az * Math.sin(y);
        double bz = -ax * Math.sin(y) + az * Math.cos(y);
        double by = ay;
        // Rz(z)：前'' = 前·cos z - 外·sin z；外'' = 前·sin z + 外·cos z
        out[0] = (float) (bx * Math.cos(z) - by * Math.sin(z));
        out[1] = (float) (bx * Math.sin(z) + by * Math.cos(z));
        out[2] = (float) bz;
    }

    /** 兩個單位向量夾角（度）。 */
    public static float angleDeg(float[] a, float[] b) {
        float d = a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
        d = Math.max(-1f, Math.min(1f, d));
        return (float) Math.toDegrees(Math.acos(d));
    }

    /** 正規化成單位向量；長度太小回傳 false。 */
    public static boolean normalize(float[] v) {
        float n = (float) Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        if (n < 1e-6f) {
            return false;
        }
        v[0] /= n;
        v[1] /= n;
        v[2] /= n;
        return true;
    }
}
