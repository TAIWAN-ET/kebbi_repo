package com.example.myapplication.ondevice;

import com.example.myapplication.model.RobotCommand;

import java.util.ArrayList;
import java.util.List;

/**
 * 互動模式：把這一次的配對結果立刻換成馬達指令（不排時間軸）。
 *
 * <ul>
 *   <li>角度差 &lt; {@link #MIN_DELTA_DEG} 不送（減少 AIDL 呼叫，也避免馬達微抖）。</li>
 *   <li>速度：希望在 horizonMs 內到位 → 需要的實際轉速反查指令速度，夾在 [失速下限, liveSpeedCap]。</li>
 *   <li>角度夾在 RobotMapper 硬限位（最後一道防線）。</li>
 *   <li>記錄每顆馬達預計何時到位，供配對判斷「馬達還在動」（起動延遲 35 ms vs 145~210 ms）。</li>
 * </ul>
 */
public final class LiveCommandPlanner {

    public static final float MIN_DELTA_DEG = 2f;

    private final float[] lastTarget = new float[KebbiHardware.MOTOR_COUNT + 1];
    private final long[] busyUntilMs = new long[KebbiHardware.MOTOR_COUNT + 1];

    public LiveCommandPlanner() {
        reset();
    }

    /** 假設機器人在休息姿勢（全 0）。 */
    public void reset() {
        java.util.Arrays.fill(lastTarget, 0f);
        java.util.Arrays.fill(busyUntilMs, 0L);
    }

    /** 是否有任何馬達預計還在動。 */
    public boolean anyMoving(long nowMs) {
        for (int m = 1; m <= KebbiHardware.MOTOR_COUNT; m++) {
            if (busyUntilMs[m] > nowMs) {
                return true;
            }
        }
        return false;
    }

    public List<RobotCommand> commandsFor(MotionMatcher.Result r, long nowMs, long horizonMs, float speedCap) {
        List<RobotCommand> out = new ArrayList<>();
        for (Limb l : Limb.values()) {
            KeyPose k = r.chosen[l.ordinal()];
            if (k == null) {
                continue;
            }
            for (int i = 0; i < l.motors.length; i++) {
                int m = l.motors[i];
                float target = KebbiHardware.clampHard(m, k.joints[i]);
                float delta = Math.abs(target - lastTarget[m]);
                if (delta < MIN_DELTA_DEG) {
                    continue;
                }
                boolean moving = busyUntilMs[m] > nowMs;
                float window = Math.max(0.05f, (horizonMs - KebbiHardware.delayMs(m, moving)) / 1000f);
                float speed = KebbiHardware.cmdSpeedFor(m, delta / window);
                speed = Math.max(KebbiHardware.minCmdSpeed(m), Math.min(Math.min(speedCap, KebbiHardware.maxCmdSpeed(m)), speed));
                out.add(new RobotCommand(m, target, speed));
                lastTarget[m] = target;
                busyUntilMs[m] = nowMs + KebbiHardware.delayMs(m, moving)
                        + (long) (delta / KebbiHardware.actualSpeed(m, speed) * 1000f);
            }
        }
        return out;
    }
}
