package com.example.myapplication.ondevice;

import com.example.myapplication.robot.RobotMapper;
import com.example.myapplication.robot.RobotMotor;

/**
 * Kebbi Air S 實測硬體模型（純 Java，沒有 Android / SDK 依賴）。
 *
 * <p>所有數字都來自先前的實機量測，出處：
 * <ul>
 *   <li>起動延遲、指令速度 → 實際轉速：{@code pc/sim/motor_response.json}（{@code motor_bench.py}，規格書 v0.7 表 B-1）</li>
 *   <li>連續下指令時的延遲約 35 ms、10 顆同時起動約 140 ms：{@code measure_latency.py}、{@code bench_summary.md}</li>
 *   <li>限位：{@link RobotMapper}（官方值與實測取小，表 B-2）</li>
 *   <li>模擬碰撞：{@code bench_summary.md}（M1 -20、M3/M7 -85 會碰到底座）、{@code motion_summary.md}（ArmSSquare 左右下臂相交）</li>
 *   <li>肩 X（M5、M9）指令低於約 31°/s 會失速（{@code stallBelow}）</li>
 * </ul>
 *
 * <p>馬達 id 1~10，與 {@link RobotMotor} 一致。陣列索引 = id（索引 0 不用）。
 */
public final class KebbiHardware {

    private KebbiHardware() {
    }

    /** 馬達數量（1~10）。 */
    public static final int MOTOR_COUNT = 10;

    /** 靜止起動延遲（ms），motor_response.json delayMs。 */
    private static final int[] IDLE_DELAY_MS = {0, 179, 208, 145, 193, 143, 156, 207, 178, 170, 157};

    /** 馬達已經在動時再下指令，到開始改變方向/速度的延遲（ms），measure_latency 連續指令量測。 */
    public static final int CONTINUOUS_DELAY_MS = 35;

    /** 10 顆同時下指令的起動延遲（ms），bench_summary「10 顆同時動」。 */
    public static final int ALL_MOTORS_START_MS = 140;

    /** 指令速度表（°/s），每列 {指令速度, 實測實際平均轉速}。 */
    private static final float[][][] SPEED_TABLE = {
            null,
            {{30, 38.2f}, {60, 46.9f}, {120, 68.6f}, {200, 68.6f}},      // M1 頭上下（飽和）
            {{30, 35.7f}, {60, 53.3f}, {120, 166.1f}, {200, 166.1f}},    // M2 頭左右（120 以上飽和）
            {{30, 36.4f}, {60, 58.7f}, {120, 142.8f}, {200, 212.6f}},    // M3 右肩 Z
            {{30, 34.3f}, {60, 59.2f}, {120, 115.4f}, {200, 177.9f}},    // M4 右肩 Y
            {{60, 57.3f}, {120, 102.0f}, {200, 184.7f}},                 // M5 右肩 X（<31 失速）
            {{30, 35.2f}, {60, 62.4f}, {120, 130.2f}, {200, 212.4f}},    // M6 右肘
            {{30, 36.2f}, {60, 62.6f}, {120, 148.4f}, {200, 148.4f}},    // M7 左肩 Z（120 以上飽和）
            {{30, 35.3f}, {60, 60.0f}, {120, 122.1f}, {200, 168.2f}},    // M8 左肩 Y
            {{60, 52.6f}, {120, 123.1f}, {200, 123.1f}},                 // M9 左肩 X（<31 失速，120 以上飽和）
            {{30, 34.6f}, {60, 59.0f}, {120, 130.0f}, {200, 197.9f}},    // M10 左肘
    };

    /** 這些馬達低於約 31°/s 不會動，指令速度下限拉到 35。 */
    private static final float STALL_SAFE_MIN_CMD = 35f;
    /** 一般馬達的指令速度下限。 */
    private static final float MIN_CMD = 10f;

    /** 單顆手動指令的速度上限（NFR-10，與 ScriptServer /motor 相同）。 */
    public static final float MANUAL_SPEED_CAP = 60f;

    // -----------------------------------------------------------------
    // 動作庫用的「安全」限位：在 RobotMapper 限位內再退一點，避開模擬碰撞（【建議】，待實機確認）
    // -----------------------------------------------------------------

    /** 頭上下：RobotMapper -20，但 -20 在模擬中頭碰到底座（6.9 mm），動作庫只用到 -16。 */
    public static final float LIB_NECK_PITCH_MIN = -16f;
    /** 肩 Z：-85 在模擬中下臂碰底座（4.8 mm），動作庫只用到 -75。 */
    public static final float LIB_SHOULDER_Z_MIN = -75f;
    /** 肩 X：官方 -3，實機最低停在 2.8~5.1（送負值只是頂住機構）；動作庫最低用 0＝歸位姿勢。 */
    public static final float LIB_SHOULDER_X_MIN = 0f;

    /** 靜止起動延遲（ms）。 */
    public static int idleDelayMs(int motor) {
        return IDLE_DELAY_MS[motor];
    }

    /**
     * 下指令到開始動的延遲。
     *
     * @param moving 這顆馬達是否正在動（上一個指令還沒到位）
     */
    public static int delayMs(int motor, boolean moving) {
        return moving ? CONTINUOUS_DELAY_MS : IDLE_DELAY_MS[motor];
    }

    /** 指令速度上限：飽和的馬達再快也沒用，取開始飽和的那一格；其餘 200（頭上下 120，NFR-10）。 */
    public static float maxCmdSpeed(int motor) {
        float[][] t = SPEED_TABLE[motor];
        float cap = RobotMapper.maxSpeedFor(motor);
        // 從頭找第一個「再往上實際轉速不變」的指令值
        for (int i = 0; i + 1 < t.length; i++) {
            if (t[i + 1][1] <= t[i][1] + 0.5f) {
                return Math.min(cap, t[i][0]);
            }
        }
        return cap;
    }

    /** 指令速度下限（肩 X 有失速問題）。 */
    public static float minCmdSpeed(int motor) {
        return motor == RobotMotor.RIGHT_SHOULDER_X || motor == RobotMotor.LEFT_SHOULDER_X
                ? STALL_SAFE_MIN_CMD : MIN_CMD;
    }

    /** 實際最快轉速（°/s）＝ 指令上限對應的實測轉速。 */
    public static float maxActualSpeed(int motor) {
        return actualSpeed(motor, maxCmdSpeed(motor));
    }

    /** 指令速度 → 實測實際轉速（分段線性內插；低於表的第一格按比例縮）。 */
    public static float actualSpeed(int motor, float cmd) {
        float[][] t = SPEED_TABLE[motor];
        if (cmd <= t[0][0]) {
            return cmd * t[0][1] / t[0][0];
        }
        for (int i = 0; i + 1 < t.length; i++) {
            if (cmd <= t[i + 1][0]) {
                float f = (cmd - t[i][0]) / (t[i + 1][0] - t[i][0]);
                return t[i][1] + f * (t[i + 1][1] - t[i][1]);
            }
        }
        return t[t.length - 1][1];
    }

    /**
     * 想要的實際轉速 → 要下的指令速度（{@link #actualSpeed} 的反函數），夾在 [min, max] 指令速度。
     * 實際轉速要求超過能力時回傳上限（呼叫端應自行把動作時間拉長，見 {@link DanceTimelinePlanner}）。
     */
    public static float cmdSpeedFor(int motor, float wantedActual) {
        float lo = minCmdSpeed(motor);
        float hi = maxCmdSpeed(motor);
        if (wantedActual >= actualSpeed(motor, hi)) {
            return hi;
        }
        // 單調遞增，二分搜尋
        float a = 0f, b = hi;
        for (int i = 0; i < 30; i++) {
            float m = (a + b) * 0.5f;
            if (actualSpeed(motor, m) < wantedActual) {
                a = m;
            } else {
                b = m;
            }
        }
        return Math.max(lo, Math.min(hi, b));
    }

    /** 以最快速度從 from 轉到 to 需要的時間（ms，含靜止起動延遲）。 */
    public static float fastestTravelMs(int motor, float fromDeg, float toDeg, boolean moving) {
        return delayMs(motor, moving) + Math.abs(toDeg - fromDeg) / maxActualSpeed(motor) * 1000f;
    }

    /** 動作庫用的最小角度（RobotMapper 限位再加上避碰退讓）。 */
    public static float libMinDeg(int motor) {
        float m = RobotMapper.minDegFor(motor);
        switch (motor) {
            case RobotMotor.NECK_PITCH:
                return Math.max(m, LIB_NECK_PITCH_MIN);
            case RobotMotor.LEFT_SHOULDER_Z:
            case RobotMotor.RIGHT_SHOULDER_Z:
                return Math.max(m, LIB_SHOULDER_Z_MIN);
            case RobotMotor.LEFT_SHOULDER_X:
            case RobotMotor.RIGHT_SHOULDER_X:
                return Math.max(m, LIB_SHOULDER_X_MIN);
            default:
                return m;
        }
    }

    /** 動作庫用的最大角度。 */
    public static float libMaxDeg(int motor) {
        return RobotMapper.maxDegFor(motor);
    }

    /** 夾在 RobotMapper（硬限位）範圍內；送 SDK 前最後一道防線。 */
    public static float clampHard(int motor, float deg) {
        return Math.max(RobotMapper.minDegFor(motor), Math.min(RobotMapper.maxDegFor(motor), deg));
    }
}
