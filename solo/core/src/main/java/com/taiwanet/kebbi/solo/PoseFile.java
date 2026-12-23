package com.taiwanet.kebbi.solo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 影片分析結果（每幀的人體關鍵點與表情分數），存成 JSON。
 *
 * <p>APK 用它當快取，同一支影片不用重算；電腦上的 {@code SoloCli plan} 讀同一種檔案，
 * 所以從 Kebbi 抓回來就能放進 MuJoCo 重播。
 *
 * <pre>{"source": "...", "frames": [{"t": ms, "k": [[x, y, score] × 17]}], "faces": [{"t": ms, "s": [5 個分數] 或 null}]}</pre>
 */
public final class PoseFile {

    public final String source;
    public final List<PoseFrame> frames = new ArrayList<>();
    public final List<FaceTrack.Sample> faces = new ArrayList<>();

    public PoseFile(String source) {
        this.source = source;
    }

    public String toJson() throws JSONException {
        JSONArray f = new JSONArray();
        for (PoseFrame p : frames) {
            JSONArray k = new JSONArray();
            for (int i = 0; i < PoseFrame.COUNT; i++) {
                k.put(new JSONArray().put(round(p.x[i], 10)).put(round(p.y[i], 10)).put(round(p.score[i], 1000)));
            }
            f.put(new JSONObject().put("t", p.tMs).put("k", k));
        }
        JSONArray g = new JSONArray();
        for (FaceTrack.Sample s : faces) {
            JSONArray v = null;
            if (s.scores != null) {
                v = new JSONArray();
                for (float x : s.scores) {
                    v.put(round(x, 1000));
                }
            }
            g.put(new JSONObject().put("t", s.tMs).put("s", v == null ? JSONObject.NULL : v));
        }
        return new JSONObject().put("source", source).put("frames", f).put("faces", g).toString();
    }

    public static PoseFile parse(String json) throws JSONException {
        JSONObject o = new JSONObject(json);
        PoseFile out = new PoseFile(o.optString("source"));
        JSONArray f = o.getJSONArray("frames");
        for (int i = 0; i < f.length(); i++) {
            PoseFrame p = new PoseFrame(f.getJSONObject(i).getLong("t"));
            JSONArray k = f.getJSONObject(i).getJSONArray("k");
            for (int j = 0; j < PoseFrame.COUNT; j++) {
                p.x[j] = (float) k.getJSONArray(j).getDouble(0);
                p.y[j] = (float) k.getJSONArray(j).getDouble(1);
                p.score[j] = (float) k.getJSONArray(j).getDouble(2);
            }
            out.frames.add(p);
        }
        JSONArray g = o.optJSONArray("faces");
        for (int i = 0; g != null && i < g.length(); i++) {
            JSONArray s = g.getJSONObject(i).optJSONArray("s");
            float[] v = s == null ? null : new float[s.length()];
            for (int j = 0; v != null && j < v.length; j++) {
                v[j] = (float) s.getDouble(j);
            }
            out.faces.add(new FaceTrack.Sample(g.getJSONObject(i).getLong("t"), v));
        }
        return out;
    }

    private static double round(float v, int scale) {
        return Math.round(v * scale) / (double) scale;
    }
}
