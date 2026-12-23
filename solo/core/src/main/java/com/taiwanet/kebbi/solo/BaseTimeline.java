package com.taiwanet.kebbi.solo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 排好時間的底盤指令，和 {@link Timeline} 用同一條時間軸，由另一條執行緒播放。
 *
 * <p>演出檔（kebbi-timeline JSON）裡放在 "base" 欄位；沒有這個欄位就是不用底盤。
 */
public final class BaseTimeline {

    public static final class Cmd {
        public final int tMs;
        /** m/s，正 = 前進。 */
        public final float v;
        /** °/s，正 = 向左轉。 */
        public final float w;

        public Cmd(int tMs, float v, float w) {
            this.tMs = tMs;
            this.v = v;
            this.w = w;
        }
    }

    public final BaseSpec spec;
    public final int durationMs;
    /** 依時間排序；最後一個一定是停。 */
    public final List<Cmd> cmds;
    /** 規劃時的目標：[取樣][前進 m, 朝向 °]，間隔 {@link #stepMs}。 */
    public final float[][] target;
    /** 依模型試播的位置：[取樣][x, y, 朝向]。 */
    public float[][] path;
    public final int stepMs;
    /** 試播結果：最遠距離、最大偏角、朝向平均誤差、被安全檢查降速的次數。 */
    public float maxDistance, maxHeading, headingErrorDeg, endDistance, endHeading;
    public int limited;

    public BaseTimeline(BaseSpec spec, int durationMs, List<Cmd> cmds, float[][] target, float[][] path, int stepMs) {
        this.spec = spec;
        this.durationMs = durationMs;
        this.cmds = cmds;
        this.target = target;
        this.path = path;
        this.stepMs = stepMs;
    }

    /** 有沒有真的要動。 */
    public boolean moves() {
        for (Cmd c : cmds) {
            if (c.v != 0f || c.w != 0f) {
                return true;
            }
        }
        return false;
    }

    public JSONObject toJsonObject() throws JSONException {
        JSONArray c = new JSONArray();
        for (Cmd x : cmds) {
            c.put(new JSONArray().put(x.tMs).put(r(x.v, 1000)).put(r(x.w, 10)));
        }
        return new JSONObject().put("format", "kebbi-base").put("version", 1).put("durationMs", durationMs)
                .put("spec", spec.toJsonObject()).put("cmds", c).put("stepMs", stepMs)
                .put("target", rows(target)).put("path", rows(path))
                .put("stats", new JSONObject().put("maxDistance", r(maxDistance, 1000)).put("maxHeading", r(maxHeading, 10))
                        .put("headingErrorDeg", r(headingErrorDeg, 10)).put("endDistance", r(endDistance, 1000))
                        .put("endHeading", r(endHeading, 10)).put("limited", limited));
    }

    public static BaseTimeline from(JSONObject o) throws JSONException {
        if (!"kebbi-base".equals(o.optString("format")) || o.optInt("version") != 1) {
            throw new JSONException("不是第 1 版的底盤檔");
        }
        List<Cmd> cmds = new ArrayList<>();
        JSONArray c = o.getJSONArray("cmds");
        for (int i = 0; i < c.length(); i++) {
            JSONArray x = c.getJSONArray(i);
            cmds.add(new Cmd(x.getInt(0), (float) x.getDouble(1), (float) x.getDouble(2)));
        }
        BaseTimeline t = new BaseTimeline(BaseSpec.from(o.getJSONObject("spec")), o.getInt("durationMs"), cmds,
                rows(o.optJSONArray("target")), rows(o.optJSONArray("path")), o.optInt("stepMs", 100));
        JSONObject s = o.optJSONObject("stats");
        if (s != null) {
            t.maxDistance = (float) s.optDouble("maxDistance", 0);
            t.maxHeading = (float) s.optDouble("maxHeading", 0);
            t.headingErrorDeg = (float) s.optDouble("headingErrorDeg", 0);
            t.endDistance = (float) s.optDouble("endDistance", 0);
            t.endHeading = (float) s.optDouble("endHeading", 0);
            t.limited = s.optInt("limited", 0);
        }
        return t;
    }

    private static JSONArray rows(float[][] q) throws JSONException {
        JSONArray a = new JSONArray();
        for (float[] row : q) {
            JSONArray x = new JSONArray();
            for (int i = 0; i < row.length; i++) {
                x.put(r(row[i], i == row.length - 1 ? 10 : 1000));
            }
            a.put(x);
        }
        return a;
    }

    private static float[][] rows(JSONArray a) throws JSONException {
        if (a == null) {
            return new float[0][];
        }
        float[][] q = new float[a.length()][];
        for (int i = 0; i < q.length; i++) {
            JSONArray x = a.getJSONArray(i);
            q[i] = new float[x.length()];
            for (int j = 0; j < q[i].length; j++) {
                q[i][j] = (float) x.getDouble(j);
            }
        }
        return q;
    }

    private static double r(float v, int scale) {
        return Math.round(v * scale) / (double) scale;
    }
}
