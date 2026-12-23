package com.taiwanet.kebbi.solo;

import java.util.ArrayList;
import java.util.List;

/**
 * 互動模式：每來一幀就決定要不要送指令。沒有未來資訊，所以往前預測來抵銷延遲。
 *
 * <p>延遲從哪裡來、各段多少，用 SoloCli 的 {@code live} 模擬拆解（solo/docs/latency.md）。降延遲的做法：
 * <ul>
 *   <li>每顆馬達依「現在是靜止還是轉動中」算各自的提前量：影像年齡 + 起動延遲 + 趨近時間常數。</li>
 *   <li>人在畫面時，每顆馬達至少每 {@link Options#keepAliveMs} 重送一次目標，讓馬達一直處在「轉動中」，
 *       下一個動作不用再等靜止起動的延遲（實機效果待第一次上機確認）。</li>
 *   <li>平滑只做一層：關鍵點只擋單幀跳點，平滑與速度估計都在關節角度的 α-β 濾波。</li>
 * </ul>
 *
 * <p>只能由同一條執行緒呼叫。
 */
public final class LivePlanner {

    /** 互動時的轉速上限：人就在旁邊，比舞蹈模式保守。要放寬先確認安全距離。 */
    public static final float SPEED_CAP = 120f;
    private static final int MIN_GAP_MS = 60;
    private static final long LOST_MS = 1500;
    private static final float MAX_PREDICT_S = 0.35f;
    /** 送出前往後試播這麼久，確認路上不會撞。 */
    private static final int LOOK_AHEAD_MS = 600;

    /** 可調的做法，模擬時用來比較；App 用預設值。 */
    public static final class Options {
        public float speedCap = SPEED_CAP;
        /** 人在畫面時，每顆馬達最久隔多久重送一次；0 = 不重送。 */
        public int keepAliveMs = 300;
        /** true：提前量依每顆馬達的狀態算；false：舊做法，固定多推 {@link #fixedAheadS}。 */
        public boolean motorLead = true;
        public float fixedAheadS = 0.12f;
        /** true：關鍵點再做一層 One Euro 平滑（舊做法，兩層平滑）。 */
        public boolean keypointSmoothing = false;
        /** α-β 濾波的兩個增益：α 越大越跟手、β 越大速度估得越快（預測越積極，也越抖）。 */
        public float alpha = 0.75f, beta = 0.3f;
        /** 目標和上次送的差不到這麼多就不送。 */
        public float deadbandDeg = 5f;

        /** 改版前的做法（給比較用）。 */
        public static Options legacy() {
            Options o = new Options();
            o.keepAliveMs = 0;
            o.motorLead = false;
            o.keypointSmoothing = true;
            return o;
        }
    }

    /** 每一幀的中間結果，模擬拆解延遲用。陣列在回呼之後會被改寫，要留就複製。 */
    public interface Trace {
        /**
         * @param raw    這一幀配對出來的關節角度
         * @param smooth α-β 濾波後
         * @param goal   往前預測後、要送的目標
         */
        void frame(long takenMs, long nowMs, float[] raw, float[] smooth, float[] goal);
    }

    private final Library lib;
    private final Options opt;
    private final PoseMatcher matcher;
    private final Safety safety;
    private final LiveFilter filter;
    private final Observation.Builder builder = new Observation.Builder();
    private final float[] goal = Library.restPose(), sent = Library.restPose(), smooth = Library.restPose();
    private final float[] velocity = new float[Motors.COUNT + 1];
    private final long[] sentAt = new long[Motors.COUNT + 1];
    /** 依實測模型推估每顆馬達現在轉到哪（不回讀角度，省 AIDL 來回）。 */
    private final MotorSim.State[] motor = new MotorSim.State[Motors.COUNT + 1];
    private long lastMs = -1, seenMs = Long.MIN_VALUE / 2;
    private Trace trace;

    public LivePlanner(Library lib) {
        this(lib, new Options());
    }

    public LivePlanner(Library lib, Options opt) {
        this.lib = lib;
        this.opt = opt;
        this.matcher = new PoseMatcher(lib);
        this.safety = new Safety(lib);
        this.filter = new LiveFilter(opt.keypointSmoothing);
        for (int m = 1; m <= Motors.COUNT; m++) {
            motor[m] = new MotorSim.State(sent[m]);
            sentAt[m] = Long.MIN_VALUE / 2;
        }
    }

    public void trace(Trace t) {
        this.trace = t;
    }

    /**
     * 一幀觀察 → 關節目標（手臂鏡像配對，頭照抄）；沒看到的部分沿用 previous。
     * SoloCli 也用它從未濾波的關鍵點算「人真正的動作」當比較基準。
     */
    public static void target(Observation o, PoseMatcher matcher, float[] previous, float[] out) {
        System.arraycopy(previous, 0, out, 0, out.length);
        for (int side = 0; side < 2; side++) {
            if (o.armOk[side]) {
                Motors.setArm(out, side, matcher.nearest(o, side, Motors.armOf(previous, side)));
            }
        }
        if (o.headOk) {
            out[Motors.HEAD_PITCH] = o.headPitch;
            out[Motors.HEAD_YAW] = o.headYaw;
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
        boolean seen = o.armOk[0] || o.armOk[1] || o.headOk;
        if (seen) {
            seenMs = frame.tMs;
        }
        float[] raw = new float[Motors.COUNT + 1];
        boolean present = frame.tMs - seenMs <= LOST_MS;
        if (present) {
            target(o, matcher, smooth, raw);
        } else {
            System.arraycopy(Library.restPose(), 0, raw, 0, raw.length);     // 人離開 → 回休息姿勢
        }
        float age = (nowMs - frame.tMs) / 1000f;
        for (int m = 1; m <= Motors.COUNT; m++) {
            // α-β 濾波：唯一的一層平滑，同時估速度
            float predicted = smooth[m] + velocity[m] * dt, err = raw[m] - predicted;
            smooth[m] = predicted + opt.alpha * err;
            Motors.Spec s = lib.motors.get(m);
            float top = s.maxActual();
            velocity[m] = Math.max(-top, Math.min(top, velocity[m] + opt.beta * err / dt));
            goal[m] = smooth[m] + velocity[m] * Math.min(MAX_PREDICT_S, age + lead(m, s, nowMs));
        }
        safety.resolve(goal, Safety.MARGIN);
        if (trace != null) {
            trace.frame(frame.tMs, nowMs, raw, smooth, goal);
        }
        return commands(nowMs, dt, present);
    }

    /** 從「送出」到「馬達跟上目標」大約要多久（秒）。 */
    private float lead(int m, Motors.Spec s, long nowMs) {
        if (!opt.motorLead) {
            return opt.fixedAheadS;
        }
        boolean moving = nowMs - motor[m].lastSentMs < Motors.MOVING_WINDOW_MS;
        // 追一個等速移動的目標時，指數趨近會穩定落後一個時間常數
        return (s.delay(moving) + s.tauMs) / 1000f;
    }

    private List<Timeline.Cmd> commands(long nowMs, float dt, boolean present) {
        boolean[] want = new boolean[Motors.COUNT + 1];
        for (int m = 1; m <= Motors.COUNT; m++) {
            boolean far = Math.abs(goal[m] - sent[m]) >= opt.deadbandDeg;
            boolean keepAlive = present && opt.keepAliveMs > 0 && nowMs - sentAt[m] >= opt.keepAliveMs;
            want[m] = (far || keepAlive) && nowMs - sentAt[m] >= MIN_GAP_MS;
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
            motor[c.motor].command(lib.motors.get(c.motor), c);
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
                out.add(new Timeline.Cmd((int) nowMs, m, to[m],
                        Math.min(s.maxCmd, Math.max(50f, Math.min(opt.speedCap, speed)))));
            }
        }
        return out;
    }

    private float position(int m, long nowMs) {
        MotorSim.State s = motor[m].copy();
        s.advance(nowMs);
        return s.pos;
    }

    /** 送出 cmds 後，接下來 {@link #LOOK_AHEAD_MS} 內是否都不會撞。 */
    private boolean pathSafe(List<Timeline.Cmd> cmds, long nowMs) {
        MotorSim.State[] s = new MotorSim.State[Motors.COUNT + 1];
        for (int m = 1; m <= Motors.COUNT; m++) {
            s[m] = motor[m].copy();
        }
        for (Timeline.Cmd c : cmds) {
            s[c.motor].command(lib.motors.get(c.motor), c);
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
