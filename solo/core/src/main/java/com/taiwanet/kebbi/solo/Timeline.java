package com.taiwanet.kebbi.solo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 排好時間的演出：什麼時候送哪顆馬達、什麼時候換臉。播放器只照表送，不再做任何計算。
 *
 * <p>時間軸是「實際播放時間」（影片以 {@link #rate} 倍速播放時已經換算過）。指令時間可以是負的：
 * 馬達從靜止起動要約 100 ms 才開始動，所以影片第一個動作的指令要在影片開始前送出，播放器會先計時
 * {@link #firstMs()} 的絕對值再開始播影片。
 */
public final class Timeline {

    /** 指令最多可以比影片開頭早送多久。 */
    public static final int LEAD_MS = 250;

    public static final class Cmd {
        public final int tMs, motor;
        public final float deg, speed;

        public Cmd(int tMs, int motor, float deg, float speed) {
            this.tMs = tMs;
            this.motor = motor;
            this.deg = deg;
            this.speed = speed;
        }
    }

    public static final class Face {
        public final int tMs;
        public final String expression;

        public Face(int tMs, String expression) {
            this.tMs = tMs;
            this.expression = expression;
        }
    }

    /** 辨識出的舞步區段（給畫面顯示與報告用）。 */
    public static final class Action {
        public final int fromMs, toMs;
        public final String moveId;
        public final float score;

        public Action(int fromMs, int toMs, String moveId, float score) {
            this.fromMs = fromMs;
            this.toMs = toMs;
            this.moveId = moveId;
            this.score = score;
        }
    }

    public final int durationMs;
    public final float rate;
    /** 開始前先擺好的姿勢（索引 = 馬達編號）。 */
    public final float[] start;
    /** 依時間排序。 */
    public final List<Cmd> cmds;
    public final List<Face> faces;
    public final List<Action> actions;

    public Timeline(int durationMs, float rate, float[] start, List<Cmd> cmds, List<Face> faces, List<Action> actions) {
        this.durationMs = durationMs;
        this.rate = rate;
        this.start = start;
        this.cmds = cmds;
        this.faces = faces;
        this.actions = actions;
    }

    /** 第一個指令的時間；沒有早於 0 的指令就是 0。 */
    public int firstMs() {
        return cmds.isEmpty() ? 0 : Math.min(0, cmds.get(0).tMs);
    }

    public String toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("format", "kebbi-timeline").put("version", 1).put("durationMs", durationMs).put("rate", (double) rate);
        JSONArray s = new JSONArray();
        for (int m = 1; m <= Motors.COUNT; m++) {
            s.put(r1(start[m]));
        }
        o.put("start", s);
        JSONArray c = new JSONArray();
        for (Cmd x : cmds) {
            c.put(new JSONArray().put(x.tMs).put(x.motor).put(r1(x.deg)).put(r1(x.speed)));
        }
        o.put("cmds", c);
        JSONArray f = new JSONArray();
        for (Face x : faces) {
            f.put(new JSONArray().put(x.tMs).put(x.expression));
        }
        o.put("faces", f);
        JSONArray a = new JSONArray();
        for (Action x : actions) {
            a.put(new JSONObject().put("from", x.fromMs).put("to", x.toMs).put("move", x.moveId).put("score", r1(x.score * 100) / 100));
        }
        return o.put("actions", a).toString();
    }

    public static Timeline parse(String json) throws JSONException {
        JSONObject o = new JSONObject(json);
        if (!"kebbi-timeline".equals(o.optString("format")) || o.optInt("version") != 1) {
            throw new JSONException("不是第 1 版的演出檔");
        }
        float[] start = new float[Motors.COUNT + 1];
        for (int m = 1; m <= Motors.COUNT; m++) {
            start[m] = (float) o.getJSONArray("start").getDouble(m - 1);
        }
        List<Cmd> cmds = new ArrayList<>();
        JSONArray c = o.getJSONArray("cmds");
        for (int i = 0; i < c.length(); i++) {
            JSONArray x = c.getJSONArray(i);
            cmds.add(new Cmd(x.getInt(0), x.getInt(1), (float) x.getDouble(2), (float) x.getDouble(3)));
        }
        List<Face> faces = new ArrayList<>();
        JSONArray f = o.getJSONArray("faces");
        for (int i = 0; i < f.length(); i++) {
            faces.add(new Face(f.getJSONArray(i).getInt(0), f.getJSONArray(i).getString(1)));
        }
        List<Action> actions = new ArrayList<>();
        JSONArray a = o.getJSONArray("actions");
        for (int i = 0; i < a.length(); i++) {
            JSONObject x = a.getJSONObject(i);
            actions.add(new Action(x.getInt("from"), x.getInt("to"), x.getString("move"), (float) x.getDouble("score")));
        }
        return new Timeline(o.getInt("durationMs"), (float) o.getDouble("rate"), start, cmds, faces, actions);
    }

    private static double r1(float v) {
        return Math.round(v * 10f) / 10.0;
    }
}
