package com.taiwanet.kebbi.solo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 動作庫（kebbi_motion_library.json）：馬達規格、幾何模型、手臂姿勢、舞步、表情對照。 */
public final class Library {

    /** 手臂姿勢庫的一筆。左右手共用同一組馬達角度。 */
    public static final class ArmPose {
        public final float[] joints;
        /** 上臂 (外, 上, 前)、前臂 (外, 上, 前) 單位向量。 */
        public final float[] dir;

        ArmPose(float[] joints, float[] dir) {
            this.joints = joints;
            this.dir = dir;
        }
    }

    /** 舞步的一個關鍵姿勢：在第 beat 拍到位。 */
    public static final class Key {
        public final float beat;
        public final float[] q;

        Key(float beat, float[] q) {
            this.beat = beat;
            this.q = q;
        }
    }

    public static final class Move {
        public final String id, name, category, face;
        public final int energy, maxBpm;
        public final float beats;
        public final boolean loop;
        public final List<Key> keys;

        Move(String id, String name, String category, String face, int energy, int maxBpm, float beats,
             boolean loop, List<Key> keys) {
            this.id = id;
            this.name = name;
            this.category = category;
            this.face = face;
            this.energy = energy;
            this.maxBpm = maxBpm;
            this.beats = beats;
            this.loop = loop;
            this.keys = Collections.unmodifiableList(keys);
        }

        /** 第 beat 拍的姿勢（關鍵姿勢之間線性內插）。 */
        public void sample(float beat, float[] out) {
            Key a = keys.get(0);
            for (Key b : keys) {
                if (beat <= b.beat) {
                    float f = b.beat > a.beat ? Math.max(0f, (beat - a.beat) / (b.beat - a.beat)) : 1f;
                    for (int m = 1; m <= Motors.COUNT; m++) {
                        out[m] = a.q[m] + (b.q[m] - a.q[m]) * f;
                    }
                    return;
                }
                a = b;
            }
            System.arraycopy(a.q, 0, out, 0, out.length);
        }
    }

    public final Motors motors;
    public final Body body;
    public final List<ArmPose> armPoses;
    public final List<Move> moves;
    /** 表情 → Kebbi 臉部動畫名稱；空字串＝預設臉。 */
    public final Map<String, String> faces;

    private Library(Motors motors, Body body, List<ArmPose> armPoses, List<Move> moves, Map<String, String> faces) {
        this.motors = motors;
        this.body = body;
        this.armPoses = armPoses;
        this.moves = moves;
        this.faces = faces;
    }

    public Move move(String id) {
        for (Move m : moves) {
            if (m.id.equals(id)) {
                return m;
            }
        }
        return null;
    }

    /** 沒事做時的姿勢：手臂自然下垂、看正前方。 */
    public static float[] restPose() {
        float[] q = new float[Motors.COUNT + 1];
        for (int side = 0; side < 2; side++) {
            Motors.setArm(q, side, new float[]{0, -10, 8, -20});
        }
        return q;
    }

    public static Library parse(String json) throws JSONException {
        JSONObject o = new JSONObject(json);
        if (!"kebbi-motion-library".equals(o.optString("format")) || o.optInt("version") != 1) {
            throw new JSONException("不是第 1 版的 Kebbi 動作庫");
        }
        Motors motors = motors(o.getJSONArray("motors"));
        Body body = body(o.getJSONObject("kinematics"), o.getJSONObject("sdf"));

        List<ArmPose> poses = new ArrayList<>();
        JSONArray pa = o.getJSONArray("armPoses");
        Body.ArmPoints tmp = new Body.ArmPoints();
        for (int i = 0; i < pa.length(); i++) {
            float[] j = floats(pa.getJSONObject(i).getJSONArray("j"));
            float[] d = new float[6];
            body.directions(Motors.LEFT, j, tmp, d);
            poses.add(new ArmPose(j, d));
        }

        List<Move> moves = new ArrayList<>();
        JSONArray ma = o.getJSONArray("moves");
        for (int i = 0; i < ma.length(); i++) {
            JSONObject m = ma.getJSONObject(i);
            List<Key> keys = new ArrayList<>();
            JSONArray ka = m.getJSONArray("keys");
            for (int k = 0; k < ka.length(); k++) {
                JSONObject key = ka.getJSONObject(k);
                float[] q = new float[Motors.COUNT + 1];
                Motors.setArm(q, Motors.LEFT, floats(key.getJSONArray("L")));
                Motors.setArm(q, Motors.RIGHT, floats(key.getJSONArray("R")));
                float[] h = floats(key.getJSONArray("H"));
                q[Motors.HEAD_PITCH] = h[0];
                q[Motors.HEAD_YAW] = h[1];
                keys.add(new Key((float) key.getDouble("beat"), q));
            }
            moves.add(new Move(m.getString("id"), m.getString("zh"), m.getString("category"),
                    m.optString("face", ""), m.getInt("energy"), m.getInt("maxBpm"),
                    (float) m.getDouble("beats"), m.getBoolean("loop"), keys));
        }

        Map<String, String> faces = new HashMap<>();
        JSONObject fo = o.getJSONObject("faces");
        for (java.util.Iterator<String> it = fo.keys(); it.hasNext(); ) {
            String k = it.next();
            faces.put(k, fo.getString(k));
        }
        return new Library(motors, body, poses, moves, faces);
    }

    private static Motors motors(JSONArray a) throws JSONException {
        Motors.Spec[] specs = new Motors.Spec[Motors.COUNT + 1];
        for (int i = 0; i < a.length(); i++) {
            JSONObject m = a.getJSONObject(i);
            JSONArray t = m.getJSONArray("speed");
            float[][] table = new float[t.length()][];
            for (int k = 0; k < table.length; k++) {
                table[k] = floats(t.getJSONArray(k));
            }
            specs[m.getInt("id")] = new Motors.Spec(m.getString("name"), (float) m.getDouble("min"),
                    (float) m.getDouble("max"), (float) m.getDouble("minCmd"), (float) m.getDouble("maxCmd"),
                    m.getInt("delayMs"), m.getInt("movingDelayMs"), m.optInt("tauMs", 0), table);
        }
        for (int m = 1; m <= Motors.COUNT; m++) {
            if (specs[m] == null) {
                throw new JSONException("動作庫缺少馬達 " + m);
            }
        }
        return new Motors(specs);
    }

    private static Body body(JSONObject kin, JSONObject sdf) throws JSONException {
        JSONObject arms = kin.getJSONObject("arms");
        return new Body(arm(arms.getJSONObject("L")), arm(arms.getJSONObject("R")),
                joints(kin.getJSONObject("head").getJSONArray("joints")),
                sdf(sdf.getJSONObject("body")), sdf(sdf.getJSONObject("head")));
    }

    private static Body.Arm arm(JSONObject a) throws JSONException {
        return new Body.Arm(joints(a.getJSONArray("joints")), floats(a.getJSONArray("shoulder")),
                floats(a.getJSONArray("elbow")), floats(a.getJSONArray("hand")), floats(a.getJSONArray("tip")),
                (float) a.getDouble("upperRadius"), (float) a.getDouble("foreRadius"));
    }

    private static Body.Joint[] joints(JSONArray a) throws JSONException {
        Body.Joint[] out = new Body.Joint[a.length()];
        for (int i = 0; i < out.length; i++) {
            JSONObject j = a.getJSONObject(i);
            out[i] = new Body.Joint(j.getInt("motor"), (float) j.getDouble("sign"),
                    floats(j.getJSONArray("p")), floats(j.getJSONArray("a")));
        }
        return out;
    }

    private static Body.Sdf sdf(JSONObject o) throws JSONException {
        JSONArray d = o.getJSONArray("dims");
        return new Body.Sdf(floats(o.getJSONArray("origin")), (float) o.getDouble("cell"),
                d.getInt(0), d.getInt(1), d.getInt(2), base64(o.getString("data")));
    }

    static float[] floats(JSONArray a) throws JSONException {
        float[] out = new float[a.length()];
        for (int i = 0; i < out.length; i++) {
            out[i] = (float) a.getDouble(i);
        }
        return out;
    }

    /** java.util.Base64 要 API 26，android.util.Base64 不能在 PC 上跑，所以自己解。 */
    static byte[] base64(String s) {
        String abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        int[] map = new int[128];
        for (int i = 0; i < 64; i++) {
            map[abc.charAt(i)] = i;
        }
        int pad = s.endsWith("==") ? 2 : s.endsWith("=") ? 1 : 0;
        byte[] out = new byte[s.length() / 4 * 3 - pad];
        for (int i = 0, o = 0; i < s.length(); i += 4) {
            int v = 0;
            for (int k = 0; k < 4; k++) {
                char c = s.charAt(i + k);
                v = v << 6 | (c == '=' ? 0 : map[c]);
            }
            for (int k = 16; k >= 0 && o < out.length; k -= 8) {
                out[o++] = (byte) (v >> k);
            }
        }
        return out;
    }
}
