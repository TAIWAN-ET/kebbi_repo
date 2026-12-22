package com.taiwanet.kebbi.solo;

/**
 * Kebbi 的幾何模型：手臂正向運動學 + 碰撞間隙（純數學，機上每次約數微秒）。
 *
 * <p>座標：公尺，x = 機器人前方，y = 機器人左方，z = 上方。
 * 手臂當成兩段膠囊（上臂、前臂），底座與頭是 1 cm 格的距離場（由 build_library.py 從 3D 模型算好）。
 */
public final class Body {

    /** 一個關節：零位姿勢下的位置 p、轉軸 a，與馬達角度的正負號。 */
    public static final class Joint {
        final int motor;
        final float sign;
        final float[] p, a;

        public Joint(int motor, float sign, float[] p, float[] a) {
            this.motor = motor;
            this.sign = sign;
            this.p = p;
            this.a = a;
        }

        /** 把點 v 繞這個關節轉 deg（馬達角度），結果寫回 v。 */
        void rotate(float[] v, float deg) {
            double r = Math.toRadians(deg * sign), c = Math.cos(r), s = Math.sin(r);
            double x = v[0] - p[0], y = v[1] - p[1], z = v[2] - p[2];
            double dot = (a[0] * x + a[1] * y + a[2] * z) * (1 - c);
            v[0] = (float) (p[0] + x * c + (a[1] * z - a[2] * y) * s + a[0] * dot);
            v[1] = (float) (p[1] + y * c + (a[2] * x - a[0] * z) * s + a[1] * dot);
            v[2] = (float) (p[2] + z * c + (a[0] * y - a[1] * x) * s + a[2] * dot);
        }
    }

    /** 一隻手臂的零位幾何。 */
    public static final class Arm {
        final Joint[] joints;
        final float[] shoulder, elbow, hand, tip;
        final float upperRadius, foreRadius;

        public Arm(Joint[] joints, float[] shoulder, float[] elbow, float[] hand, float[] tip,
                   float upperRadius, float foreRadius) {
            this.joints = joints;
            this.shoulder = shoulder;
            this.elbow = elbow;
            this.hand = hand;
            this.tip = tip;
            this.upperRadius = upperRadius;
            this.foreRadius = foreRadius;
        }
    }

    /** 手臂在某個姿勢下的關鍵點。 */
    public static final class ArmPoints {
        public final float[] shoulder = new float[3], elbow = new float[3], hand = new float[3], tip = new float[3];
    }

    /** 距離場：格點上存「到零件表面的距離」（mm，負值＝在裡面）。 */
    public static final class Sdf {
        final float[] origin;
        final float cell;
        final int nx, ny, nz;
        final byte[] mm;

        public Sdf(float[] origin, float cell, int nx, int ny, int nz, byte[] mm) {
            if (mm.length != nx * ny * nz) {
                throw new IllegalArgumentException("SDF 大小不符");
            }
            this.origin = origin;
            this.cell = cell;
            this.nx = nx;
            this.ny = ny;
            this.nz = nz;
            this.mm = mm;
        }

        /** 三線性內插的距離（公尺）；格子外面至少離 5 cm，直接回傳一個大值。 */
        float at(float[] v) {
            float fx = (v[0] - origin[0]) / cell, fy = (v[1] - origin[1]) / cell, fz = (v[2] - origin[2]) / cell;
            int x = (int) Math.floor(fx), y = (int) Math.floor(fy), z = (int) Math.floor(fz);
            if (x < 0 || y < 0 || z < 0 || x >= nx - 1 || y >= ny - 1 || z >= nz - 1) {
                return 0.05f;
            }
            fx -= x;
            fy -= y;
            fz -= z;
            int i = (x * ny + y) * nz + z, dx = ny * nz, dy = nz;
            float a = mix(mix(mm[i], mm[i + 1], fz), mix(mm[i + dy], mm[i + dy + 1], fz), fy);
            float b = mix(mix(mm[i + dx], mm[i + dx + 1], fz), mix(mm[i + dx + dy], mm[i + dx + dy + 1], fz), fy);
            return mix(a, b, fx) / 1000f;
        }

        private static float mix(float a, float b, float f) {
            return a + (b - a) * f;
        }
    }

    private static final float[] UPPER_SAMPLES = {0.6f, 1f};
    private static final float[] FORE_SAMPLES = {0f, 0.35f, 0.7f, 1f};

    private final Arm[] arms;
    private final Joint[] head;
    private final Sdf bodySdf, headSdf;

    public Body(Arm left, Arm right, Joint[] head, Sdf bodySdf, Sdf headSdf) {
        this.arms = new Arm[]{left, right};
        this.head = head;
        this.bodySdf = bodySdf;
        this.headSdf = headSdf;
    }

    /** 正向運動學。j = [肩Z, 肩Y, 肩X, 肘]（馬達角度）。 */
    public void solve(int side, float[] j, ArmPoints out) {
        Arm a = arms[side];
        move(a, j, a.shoulder, 1, out.shoulder);
        move(a, j, a.elbow, 3, out.elbow);
        move(a, j, a.hand, 4, out.hand);
        move(a, j, a.tip, 4, out.tip);
    }

    private static void move(Arm a, float[] j, float[] from, int joints, float[] out) {
        System.arraycopy(from, 0, out, 0, 3);
        for (int i = joints - 1; i >= 0; i--) {
            a.joints[i].rotate(out, j[i]);
        }
    }

    /**
     * 上臂、前臂方向，換成「人自己的身體座標」(外, 上, 前)，左右手可以直接互比。
     *
     * @param out 長度 6：上臂 (外, 上, 前)、前臂 (外, 上, 前)
     */
    public void directions(int side, float[] j, ArmPoints tmp, float[] out) {
        solve(side, j, tmp);
        float outward = side == Motors.LEFT ? 1f : -1f;
        unit(tmp.shoulder, tmp.elbow, outward, out, 0);
        unit(tmp.elbow, tmp.hand, outward, out, 3);
    }

    private static void unit(float[] a, float[] b, float outward, float[] out, int o) {
        float x = b[0] - a[0], y = b[1] - a[1], z = b[2] - a[2];
        float n = (float) Math.sqrt(x * x + y * y + z * z);
        out[o] = y * outward / n;
        out[o + 1] = z / n;
        out[o + 2] = x / n;
    }

    /** 整個姿勢的最小間隙（公尺）；負值表示膠囊模型已經重疊。 */
    public float clearance(float[] q) {
        ArmPoints l = new ArmPoints(), r = new ArmPoints();
        solve(Motors.LEFT, Motors.armOf(q, Motors.LEFT), l);
        solve(Motors.RIGHT, Motors.armOf(q, Motors.RIGHT), r);
        float d = Math.min(armClearance(arms[0], l, q), armClearance(arms[1], r, q));
        float uu = arms[0].upperRadius, ff = arms[0].foreRadius;
        d = Math.min(d, segmentDistance(l.elbow, l.tip, r.elbow, r.tip) - ff - ff);
        d = Math.min(d, segmentDistance(l.elbow, l.tip, r.shoulder, r.elbow) - ff - uu);
        return Math.min(d, segmentDistance(l.shoulder, l.elbow, r.elbow, r.tip) - ff - uu);
    }

    private float armClearance(Arm a, ArmPoints p, float[] q) {
        float d = 1f;
        float[] v = new float[3];
        for (float f : UPPER_SAMPLES) {
            lerp(p.shoulder, p.elbow, f, v);
            d = Math.min(d, obstacle(v, q) - a.upperRadius);
        }
        for (float f : FORE_SAMPLES) {
            lerp(p.elbow, p.tip, f, v);
            d = Math.min(d, obstacle(v, q) - a.foreRadius);
        }
        return d;
    }

    /** 點到底座與頭的最近距離；v 會被改掉。頭的格子跟著頭轉，所以把點反轉回頭的零位座標。 */
    private float obstacle(float[] v, float[] q) {
        float d = bodySdf.at(v);
        for (Joint j : head) {
            j.rotate(v, -q[j.motor]);
        }
        return Math.min(d, headSdf.at(v));
    }

    private static void lerp(float[] a, float[] b, float f, float[] out) {
        for (int i = 0; i < 3; i++) {
            out[i] = a[i] + (b[i] - a[i]) * f;
        }
    }

    /** 兩線段最短距離（Ericson, Real-Time Collision Detection 5.1.9）。 */
    static float segmentDistance(float[] p1, float[] q1, float[] p2, float[] q2) {
        double[] d1 = sub(q1, p1), d2 = sub(q2, p2), r = sub(p1, p2);
        double a = dot(d1, d1), e = dot(d2, d2), f = dot(d2, r), c = dot(d1, r), b = dot(d1, d2);
        double den = a * e - b * b;
        double s = den > 1e-12 ? clamp01((b * f - c * e) / den) : 0;
        double t = (b * s + f) / e;
        if (t < 0) {
            t = 0;
            s = clamp01(-c / a);
        } else if (t > 1) {
            t = 1;
            s = clamp01((b - c) / a);
        }
        double x = r[0] + d1[0] * s - d2[0] * t, y = r[1] + d1[1] * s - d2[1] * t, z = r[2] + d1[2] * s - d2[2] * t;
        return (float) Math.sqrt(x * x + y * y + z * z);
    }

    private static double[] sub(float[] a, float[] b) {
        return new double[]{a[0] - b[0], a[1] - b[1], a[2] - b[2]};
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
    }

    private static double clamp01(double v) {
        return Math.max(0, Math.min(1, v));
    }
}
