package com.taiwanet.kebbi.solo;

import java.util.ArrayList;
import java.util.List;

/**
 * 互動模式：每來一幀就決定要不要送指令。沒有未來資訊，所以往前預測來抵銷延遲。
 *
 * <p>只能由同一條執行緒呼叫。
 */
public final class LivePlanner {

    /** 互動時的轉速上限：人就在旁邊，比舞蹈模式保守。 */
    public static final float SPEED_CAP = 120f;
    private static final float DEADBAND_DEG = 5f;
    private static final int MIN_GAP_MS = 60;
    private static final long LOST_MS = 1500;
    private static final float MAX_PREDICT_S = 0.35f;
    /** 除了影像年齡，再多往前推：指令延遲 35 ms + 馬達走到定位的時間。 */
    private static final float EXTRA_AHEAD_S = 0.12f;
    /** 送出前往後試播這麼久，確認路上不會撞。 */
    private static final int LOOK_AHEAD_MS = 600;

    private final Library lib;
    private final PoseMatcher matcher;
    private final Safety safety;
    private final LiveFilter filter = new LiveFilter();
    private Observation.Builder builder = new Observation.Builder();
    private final float[] goal = Library.restPose(), sent = Library.restPose(), smooth = Library.restPose();
    private final float[] velocity = new float[Motors.COUNT + 1];
    private final long[] sentAt = new long[Motors.COUNT + 1];
    /** 依實測模型推估每顆馬達現在轉到哪（不回讀角度，省 AIDL 來回）。 */
    private final MotorSim.State[] motor = new MotorSim.State[Motors.COUNT + 1];
    private long lastMs = -1, seenMs = Long.MIN_VALUE / 2;

    public LivePlanner(Library lib) {
        this.lib = lib;
        this.matcher = new PoseMatcher(lib);
        this.safety = new Safety(lib);
        for (int m = 1; m <= Motors.COUNT; m++) {
            motor[m] = new MotorSim.State(sent[m]);
        }
    }

    /**
     * @param frame tMs 為「拍到影像」的時間
     * @param nowMs 現在（同一個時鐘）；指令會在這個時間送出
     */
    public List<Timeline.Cmd> next(PoseFrame frame, long nowMs) {
        float dt = lastMs < 0 ? 0.1f : Math.max(0.02f, Math.min(0.5f, (frame.tMs - lastMs) / 1000f));
        lastMs = frame.tMs;
        Observation o = builder.next(filter.apply(frame)).mirrored();
        if (o.armOk[0] || o.armOk[1] || o.headOk) {
            seenMs = frame.tMs;
        }
        float[] raw = smooth.clone();
        if (frame.tMs - seenMs > LOST_MS) {
            System.arraycopy(Library.restPose(), 0, raw, 0, raw.length);     // 人離開 → 回休息姿勢
        } else {
            for (int side = 0; side < 2; side++) {
                if (o.armOk[side]) {
                    Motors.setArm(raw, side, matcher.nearest(o, side, Motors.armOf(smooth, side)));
                }
            }
            if (o.headOk) {
                raw[Motors.HEAD_PITCH] = o.headPitch;
                raw[Motors.HEAD_YAW] = o.headYaw;
            }
        }
        // alpha-beta 濾波，再往前推「影像已經過了多久 + 指令生效延遲」
        float ahead = Math.min(MAX_PREDICT_S, (nowMs - frame.tMs) / 1000f + EXTRA_AHEAD_S);
        for (int m = 1; m <= Motors.COUNT; m++) {
            float predicted = smooth[m] + velocity[m] * dt, err = raw[m] - predicted;
            smooth[m] = predicted + 0.75f * err;
            float top = lib.motors.get(m).maxActual();
            velocity[m] = Math.max(-top, Math.min(top, velocity[m] + 0.3f * err / dt));
            goal[m] = smooth[m] + velocity[m] * ahead;
        }
        safety.resolve(goal, Safety.MARGIN);
        return commands(nowMs, dt);
    }

    private List<Timeline.Cmd> commands(long nowMs, float dt) {
        boolean[] want = new boolean[Motors.COUNT + 1];
        for (int m = 1; m <= Motors.COUNT; m++) {
            want[m] = Math.abs(goal[m] - sent[m]) >= DEADBAND_DEG && nowMs - sentAt[m] >= MIN_GAP_MS;
        }
        List<Timeline.Cmd> out = build(want, goal, nowMs, dt);
        // 各馬達快慢不同，路上可能擦撞：依序放棄左手、右手，都不行就這一幀不動
        for (int side = 0; side < 2 && !pathSafe(out, nowMs); side++) {
            boolean[] less = want.clone();
            for (int m : Motors.ARM[side]) {
                less[m] = false;
            }
            out = build(less, goal, nowMs, dt);
        }
        if (!pathSafe(out, nowMs)) {
            // 連原本的動作都會撞 → 兩手停在現在的位置
            boolean[] arms = new boolean[Motors.COUNT + 1];
            float[] here = sent.clone();
            for (int m = 3; m <= Motors.COUNT; m++) {
                arms[m] = true;
                here[m] = position(m, nowMs);
            }
            out = build(arms, here, nowMs, dt);
        }
        for (Timeline.Cmd c : out) {
            apply(motor[c.motor], c);
            sent[c.motor] = c.deg;
            sentAt[c.motor] = nowMs;
        }
        return out;
    }

    private List<Timeline.Cmd> build(boolean[] want, float[] to, long nowMs, float dt) {
        List<Timeline.Cmd> out = new ArrayList<>();
        for (int m = 1; m <= Motors.COUNT; m++) {
            if (want[m]) {
                Motors.Spec s = lib.motors.get(m);
                float speed = s.command(Math.abs(to[m] - position(m, nowMs)) / Math.max(0.08f, dt));
                out.add(new Timeline.Cmd((int) nowMs, m, to[m], Math.min(s.maxCmd, Math.max(50f, Math.min(SPEED_CAP, speed)))));
            }
        }
        return out;
    }

    private float position(int m, long nowMs) {
        MotorSim.State s = motor[m].copy();
        s.advance(nowMs);
        return s.pos;
    }

    private void apply(MotorSim.State s, Timeline.Cmd c) {
        Motors.Spec spec = lib.motors.get(c.motor);
        s.advance(MotorSim.effective(spec, s, c));
        s.goal = c.deg;
        s.speed = spec.actual(c.speed);
        s.lastSentMs = c.tMs;
    }

    /** 送出 cmds 後，接下來 {@link #LOOK_AHEAD_MS} 內是否都不會撞。 */
    private boolean pathSafe(List<Timeline.Cmd> cmds, long nowMs) {
        MotorSim.State[] s = new MotorSim.State[Motors.COUNT + 1];
        for (int m = 1; m <= Motors.COUNT; m++) {
            s[m] = motor[m].copy();
        }
        for (Timeline.Cmd c : cmds) {
            apply(s[c.motor], c);
        }
        float[] q = new float[Motors.COUNT + 1];
        for (int t = 0; t <= LOOK_AHEAD_MS; t += 50) {
            for (int m = 1; m <= Motors.COUNT; m++) {
                s[m].advance(nowMs + t);
                q[m] = s[m].pos;
            }
            if (lib.body.clearance(q) < 0.001f) {
                return false;
            }
        }
        return true;
    }
}
