package com.example.myapplication.ondevice;

import com.example.myapplication.model.DanceScript;
import com.example.myapplication.model.RobotCommand;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 舞蹈模式：把「每個取樣點選到的動作庫姿勢」排成帶時間的馬達腳本（FR-16），
 * 和 {@code pc/retime.py} 同一套規則，但在 Kebbi 上用 Java 做：
 * <ol>
 *   <li>每顆馬達只在角度真的改變（≥ {@link #DEAD_BAND_DEG}）時才送指令。</li>
 *   <li>讓機器人和舞者在<b>同一個時間窗</b>內轉：送出時間 = 舞者開始動的時間 − 這顆馬達的起動延遲
 *       （靜止 143~208 ms；已在動 35 ms），指令速度由「需要的實際轉速」反查實測轉速表。</li>
 *   <li>最快也來不及時，把動作置中在舞者的時間窗上（早一點開始、晚一點結束），而不是整段晚到。</li>
 *   <li>影片放慢 rate 倍時，所有時間除以 rate。</li>
 * </ol>
 * 輸出仍是既有的 {@link DanceScript}，由既有的 {@code DanceScriptPlayer} 播放（夾位、停止、歸位都沿用）。
 */
public final class DanceTimelinePlanner {

    public static final float DEAD_BAND_DEG = 1f;
    /** 同一顆馬達兩個指令至少間隔（ms）。 */
    private static final long MIN_GAP_MS = 20;
    /** 送出時間差在這之內的指令合成同一步。 */
    private static final long STEP_MERGE_MS = 15;
    /** 播完最後一個動作後多等多久（ms）。 */
    private static final long TAIL_MS = 600;

    /** 一個取樣點：影片時間 + 各馬達目標（索引＝馬達 id；NaN＝不變）。 */
    public static final class Frame {
        public final long videoMs;
        public final float[] target = new float[KebbiHardware.MOTOR_COUNT + 1];

        public Frame(long videoMs) {
            this.videoMs = videoMs;
            java.util.Arrays.fill(target, Float.NaN);
        }

        /** 把配對結果寫進目標。 */
        public void apply(MotionMatcher.Result r) {
            for (Limb l : Limb.values()) {
                KeyPose k = r.chosen[l.ordinal()];
                if (k == null) {
                    continue;
                }
                for (int i = 0; i < l.motors.length; i++) {
                    target[l.motors[i]] = k.joints[i];
                }
            }
        }
    }

    /** 規劃結果。 */
    public static final class Plan {
        public DanceScript script;
        /** 影片 t=0 對應腳本時間軸的哪一刻（ms）；腳本最早的指令可能要在影片開始前送。 */
        public long videoStartOffsetMs;
        public float rate;
        public int segments;
        /** 馬達最快也跟不上、只能置中縮時的段數。 */
        public int lateSegments;

        public float lateFraction() {
            return segments == 0 ? 0f : (float) lateSegments / segments;
        }

        public String describe() {
            return String.format(Locale.US, "rate=%.2f segments=%d late=%d (%.0f%%) videoOffset=%dms %s",
                    rate, segments, lateSegments, lateFraction() * 100f, videoStartOffsetMs,
                    script == null ? "" : script.describe());
        }
    }

    private DanceTimelinePlanner() {
    }

    private static final class Cmd implements Comparable<Cmd> {
        final long t;
        final RobotCommand c;

        Cmd(long t, RobotCommand c) {
            this.t = t;
            this.c = c;
        }

        @Override
        public int compareTo(Cmd o) {
            return Long.compare(t, o.t);
        }
    }

    /**
     * @param frames 依時間排序的取樣點
     * @param rate   播放倍率（≤ 1 表示放慢）
     * @param name   腳本名稱
     */
    public static Plan plan(List<Frame> frames, float rate, String name, long frameIntervalMs) {
        Plan p = new Plan();
        p.rate = rate;
        List<Cmd> cmds = new ArrayList<>();
        long lastKeyMs = 0;
        for (int m = 1; m <= KebbiHardware.MOTOR_COUNT; m++) {
            float cur = 0f;              // 開始前在休息姿勢
            long curT = Long.MIN_VALUE;  // 上一個關鍵點時間（機器人時間軸）
            long busyUntil = Long.MIN_VALUE;
            long lastSend = Long.MIN_VALUE;
            float maxActual = KebbiHardware.maxActualSpeed(m);
            for (Frame f : frames) {
                float a = f.target[m];
                long t = Math.round(f.videoMs / rate);
                if (Float.isNaN(a) || Math.abs(a - cur) < DEAD_BAND_DEG) {
                    continue;
                }
                long t0 = curT == Long.MIN_VALUE ? t - Math.round(frameIntervalMs / rate) : curT;
                float delta = Math.abs(a - cur);
                long window = Math.max(1, t - t0);
                float needed = delta / (window / 1000f);
                long moveStart = t0;
                long dur = window;
                p.segments++;
                if (needed > maxActual) {
                    p.lateSegments++;
                    dur = (long) Math.ceil(delta / maxActual * 1000f);
                    moveStart = (t0 + t) / 2 - dur / 2;
                    needed = maxActual;
                }
                boolean moving = busyUntil != Long.MIN_VALUE && busyUntil > moveStart - 30;
                long send = moveStart - KebbiHardware.delayMs(m, moving);
                if (lastSend != Long.MIN_VALUE && send < lastSend + MIN_GAP_MS) {
                    send = lastSend + MIN_GAP_MS;
                }
                float speed = KebbiHardware.cmdSpeedFor(m, needed);
                cmds.add(new Cmd(send, new RobotCommand(m, KebbiHardware.clampHard(m, a), speed)));
                lastSend = send;
                busyUntil = send + KebbiHardware.delayMs(m, moving) + dur;
                cur = a;
                curT = t;
                lastKeyMs = Math.max(lastKeyMs, t);
            }
        }
        Collections.sort(cmds);

        long offset = cmds.isEmpty() ? 0 : Math.max(0, -cmds.get(0).t);
        DanceScript s = new DanceScript(name, Math.round(frameIntervalMs / rate));
        DanceScript.Step step = null;
        for (Cmd c : cmds) {
            long t = c.t + offset;
            if (step == null || t - step.timeMs > STEP_MERGE_MS) {
                step = new DanceScript.Step(t, "keypose", new ArrayList<RobotCommand>());
                s.steps.add(step);
            }
            step.commands.add(c.c);
        }
        if (s.steps.isEmpty()) {
            // 沒有任何動作：放一個「保持休息姿勢」步驟，播放器才有東西可播
            List<RobotCommand> rest = new ArrayList<>();
            for (int m = 1; m <= KebbiHardware.MOTOR_COUNT; m++) {
                rest.add(new RobotCommand(m, 0f, 45f));
            }
            s.steps.add(new DanceScript.Step(0, "rest", rest));
        }
        long lastVideo = frames.isEmpty() ? 0 : Math.round(frames.get(frames.size() - 1).videoMs / rate);
        s.durationMs = Math.max(lastKeyMs, lastVideo) + offset + TAIL_MS;
        s.sourceFrameCount = frames.size();
        p.script = s;
        p.videoStartOffsetMs = offset;
        return p;
    }

    /**
     * 選播放倍率（FR-13）：先依 BPM 決定，再檢查「馬達跟不上的段數」；超過 maxLateFraction 就再放慢，
     * 直到 minRate。回傳的 Plan 已用選定的倍率排好。
     */
    public static Plan planWithRate(List<Frame> frames, float bpmRate, float minRate, float maxLateFraction,
                                    String name, long frameIntervalMs) {
        float r = Math.max(minRate, Math.min(1f, bpmRate));
        Plan p = plan(frames, r, name, frameIntervalMs);
        while (p.lateFraction() > maxLateFraction && r - 0.05f >= minRate - 1e-4f) {
            r -= 0.05f;
            p = plan(frames, r, name, frameIntervalMs);
        }
        return p;
    }
}
