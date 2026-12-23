package com.taiwanet.kebbi.solo;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * 底盤的限制與反應模型。
 *
 * <p>座標一律以「開演時 Kebbi 站的位置」為原點：x 朝 Kebbi 的正前方（觀眾），y 朝 Kebbi 的左邊，
 * 角度逆時針（從上面看）為正，也就是正值 = 向 Kebbi 自己的左邊轉。
 *
 * <p>SDK 的硬上限取 NUWA SDK 文件寫的 move ±0.2 m/s、turn ±30°/s（Javadoc 寫 0.3 與 50，取小的）。
 * 軟體上限、範圍、反應延遲與加速度是估計值，<b>還沒有在實機量過</b>，量法見 solo/docs/base.md。
 */
public final class BaseSpec {

    /** SDK 文件的硬上限，任何情況都不超過。 */
    public static final float SDK_MAX_LINEAR = 0.2f, SDK_MAX_ANGULAR = 30f;

    /** 軟體速度上限（m/s、°/s）。 */
    public float maxLinear = 0.10f, maxAngular = 20f;
    /** 離原點最遠幾公尺、朝向最多偏幾度。 */
    public float radius = 0.20f, maxYaw = 40f;
    /** 指令送出到輪子開始反應（ms）。 */
    public int latencyMs = 250;
    /** 加減速度（m/s²、°/s²）。 */
    public float linearAccel = 0.4f, angularAccel = 60f;
    /** 多久沒有新指令就自動停（ms）。播放端每 {@link #KEEPALIVE_MS} 重送一次。 */
    public int watchdogMs = 500;
    /** 指令數值與實際方向的對應（實機量過才知道）：-1 代表 SDK 的正負和這裡相反。 */
    public int linearSign = 1, angularSign = 1;

    public static final int KEEPALIVE_MS = 200;

    public BaseSpec copy() {
        try {
            return parse(toJson());
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 速度上限不超過 SDK；範圍、延遲等不合理的值改回安全的值。 */
    public BaseSpec sane() {
        maxLinear = clamp(maxLinear, 0f, SDK_MAX_LINEAR);
        maxAngular = clamp(maxAngular, 0f, SDK_MAX_ANGULAR);
        radius = clamp(radius, 0f, 0.5f);
        maxYaw = clamp(maxYaw, 0f, 180f);
        latencyMs = Math.max(0, Math.min(1500, latencyMs));
        linearAccel = clamp(linearAccel, 0.05f, 5f);
        angularAccel = clamp(angularAccel, 5f, 720f);
        watchdogMs = Math.max(KEEPALIVE_MS * 2, Math.min(2000, watchdogMs));
        linearSign = linearSign < 0 ? -1 : 1;
        angularSign = angularSign < 0 ? -1 : 1;
        return this;
    }

    /** 從 v（m/s）以加速度煞停要走多遠（不含延遲）。 */
    public float brakeDistance(float v) {
        return v * v / (2f * linearAccel);
    }

    public float brakeAngle(float w) {
        return w * w / (2f * angularAccel);
    }

    public JSONObject toJsonObject() throws JSONException {
        return new JSONObject().put("maxLinear", (double) maxLinear).put("maxAngular", (double) maxAngular)
                .put("radius", (double) radius).put("maxYaw", (double) maxYaw).put("latencyMs", latencyMs)
                .put("linearAccel", (double) linearAccel).put("angularAccel", (double) angularAccel)
                .put("watchdogMs", watchdogMs).put("linearSign", linearSign).put("angularSign", angularSign);
    }

    public String toJson() throws JSONException {
        return toJsonObject().toString();
    }

    public static BaseSpec parse(String json) throws JSONException {
        return from(new JSONObject(json));
    }

    /** 缺的欄位用預設值。 */
    public static BaseSpec from(JSONObject o) {
        BaseSpec s = new BaseSpec();
        s.maxLinear = (float) o.optDouble("maxLinear", s.maxLinear);
        s.maxAngular = (float) o.optDouble("maxAngular", s.maxAngular);
        s.radius = (float) o.optDouble("radius", s.radius);
        s.maxYaw = (float) o.optDouble("maxYaw", s.maxYaw);
        s.latencyMs = o.optInt("latencyMs", s.latencyMs);
        s.linearAccel = (float) o.optDouble("linearAccel", s.linearAccel);
        s.angularAccel = (float) o.optDouble("angularAccel", s.angularAccel);
        s.watchdogMs = o.optInt("watchdogMs", s.watchdogMs);
        s.linearSign = o.optInt("linearSign", s.linearSign);
        s.angularSign = o.optInt("angularSign", s.angularSign);
        return s.sane();
    }

    static float clamp(float v, float lo, float hi) {
        return Float.isNaN(v) ? lo : Math.max(lo, Math.min(hi, v));
    }
}
