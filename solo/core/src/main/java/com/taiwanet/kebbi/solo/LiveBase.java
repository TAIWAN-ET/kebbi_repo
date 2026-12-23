package com.taiwanet.kebbi.solo;

/**
 * 互動模式的底盤：轉向面對使用者、小範圍保持距離（規格「轉向面對使用者，小範圍跟隨」）。
 *
 * <p>人在哪個方向：肩膀中點在畫面上偏多少 → 用鏡頭水平視角換成角度，再加上頭的左右角度（鏡頭在頭上）。
 * 影像是過去拍的：拍到之後底盤又轉了多少，用 {@link BaseSim} 推算後扣掉，避免轉過頭。
 * 人有多遠：軀幹在畫面上的長度，假設實際約 0.5 m（只是估計，用來決定「太近就不往前」）。
 *
 * <p>規則：
 * <ul>
 *   <li>人偏離正前方超過 10° 持續 0.3 秒才轉，轉到 4° 以內停。</li>
 *   <li>距離超過 1.8 m 且人在正前方 15° 內才往前；近於 0.9 m 往後退；1.2 m 以內絕不往前。</li>
 *   <li>看不到人 0.8 秒就停。所有指令都經過 {@link BaseGuard}。</li>
 * </ul>
 * 只能由同一條執行緒呼叫。
 */
public final class LiveBase {

    private static final float TORSO_M = 0.5f;
    private static final float TURN_START = 10f, TURN_STOP = 4f, TURN_GAIN = 1.5f;
    private static final int TURN_CONFIRM_MS = 300, LOST_MS = 800;
    private static final float FAR_M = 1.8f, KEEP_M = 1.5f, NEAR_M = 0.9f, BACK_TO_M = 1.2f, NO_FORWARD_M = 1.2f;
    private static final float FORWARD_CONE = 15f, FOLLOW_GAIN = 0.5f;
    /** 互動時人就在旁邊，速度比舞蹈模式更低。 */
    private static final float LIVE_LINEAR = 0.08f;

    private final BaseGuard guard;
    private final float hfovDeg, mirror;
    /** 底盤朝向的歷史（每 20 ms 一筆，存 2 秒），用來扣掉拍到之後自己轉的角度。 */
    private final float[] history = new float[100];
    private long historyMs = Long.MIN_VALUE;
    private long offSince = Long.MIN_VALUE, seenMs = Long.MIN_VALUE / 2;
    private boolean turning;
    private float distance = Float.NaN;
    /** 最近一次估計：人的方向（°，正 = Kebbi 的左邊）與距離（m）。 */
    public float lastBearing = Float.NaN, lastDistance = Float.NaN;

    /**
     * @param hfovDeg 鏡頭的水平視角
     * @param mirrored 畫面是否左右鏡像（前鏡頭常見；實機確認）
     */
    public LiveBase(BaseSpec spec, float hfovDeg, boolean mirrored) {
        BaseSpec s = spec.copy();
        s.maxLinear = Math.min(s.maxLinear, LIVE_LINEAR);
        s.maxYaw = Math.max(s.maxYaw, 90f);     // 人走到旁邊時要轉得過去
        this.guard = new BaseGuard(s);
        this.hfovDeg = hfovDeg;
        this.mirror = mirrored ? -1f : 1f;
    }

    public BaseGuard guard() {
        return guard;
    }

    /**
     * @param frame   tMs 為拍到的時間
     * @param width   畫面寬（像素）
     * @param headYaw 頭的左右角度（馬達 2，正 = 向左）
     * @return 要送的 {v, w}；null = 不用改
     */
    public float[] next(PoseFrame frame, int width, long nowMs, float headYaw) {
        record(nowMs);
        float[] seen = locate(frame, width);
        float v = 0f, w = 0f;
        if (seen != null) {
            seenMs = frame.tMs;
            float since = guard.at(nowMs).heading - headingAt(frame.tMs);
            float bearing = seen[0] + headYaw - since;
            distance = Float.isNaN(distance) ? seen[1] : distance + 0.3f * (seen[1] - distance);
            lastBearing = bearing;
            lastDistance = distance;
            float off = Math.abs(bearing);
            if (off > TURN_START) {
                offSince = offSince == Long.MIN_VALUE ? nowMs : offSince;
                turning |= nowMs - offSince >= TURN_CONFIRM_MS;
            } else {
                offSince = Long.MIN_VALUE;
            }
            if (off < TURN_STOP) {
                turning = false;
            }
            if (turning) {
                w = TURN_GAIN * bearing;
            }
            if (distance > FAR_M && off < FORWARD_CONE) {
                v = FOLLOW_GAIN * (distance - KEEP_M);
            } else if (distance < NEAR_M) {
                v = -FOLLOW_GAIN * (BACK_TO_M - distance);
            }
            if (distance < NO_FORWARD_M) {
                v = Math.min(v, 0f);
            }
        } else if (frame.tMs - seenMs < LOST_MS) {
            return null;            // 短暫看不到：維持原指令（看門狗與保活由播放端處理）
        } else {
            turning = false;
            offSince = Long.MIN_VALUE;
        }
        return guard.gate(nowMs, v, w);
    }

    /** 人的 {方向°, 距離 m}；看不到肩膀與髖就是 null。 */
    float[] locate(PoseFrame f, int width) {
        if (!DancerMotion.ok(f, PoseFrame.L_SHOULDER) || !DancerMotion.ok(f, PoseFrame.R_SHOULDER)) {
            return null;
        }
        float focal = (width / 2f) / (float) Math.tan(Math.toRadians(hfovDeg / 2f));
        float mx = (f.x[PoseFrame.L_SHOULDER] + f.x[PoseFrame.R_SHOULDER]) / 2f;
        // 畫面右邊 = Kebbi 的右邊 = 負角度
        float bearing = -mirror * (float) Math.toDegrees(Math.atan((mx - width / 2f) / focal));
        float shoulders = Math.abs(f.x[PoseFrame.L_SHOULDER] - f.x[PoseFrame.R_SHOULDER]) / DancerMotion.DEFAULT_RATIO;
        float size = shoulders;
        if (DancerMotion.ok(f, PoseFrame.L_HIP) && DancerMotion.ok(f, PoseFrame.R_HIP)) {
            size = Math.max(size, DancerMotion.torso(f));
        }
        if (size < 4f) {
            return null;
        }
        return new float[]{bearing, focal * TORSO_M / size};
    }

    private void record(long nowMs) {
        float h = guard.at(nowMs).heading;
        if (historyMs == Long.MIN_VALUE) {
            java.util.Arrays.fill(history, h);
            historyMs = nowMs;
        }
        while (historyMs + 20 <= nowMs) {
            historyMs += 20;
            System.arraycopy(history, 1, history, 0, history.length - 1);
            history[history.length - 1] = h;
        }
    }

    private float headingAt(long tMs) {
        int back = (int) ((historyMs - tMs) / 20);
        return history[Math.max(0, Math.min(history.length - 1, history.length - 1 - back))];
    }
}
