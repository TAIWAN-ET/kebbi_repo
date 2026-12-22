package com.taiwanet.kebbi.solo;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** 測試共用：讀真正的動作庫；用動作庫的舞步合成「人」的關鍵點。 */
final class TestData {

    private static Library lib;

    private TestData() {
    }

    static synchronized Library library() throws Exception {
        if (lib == null) {
            File f = new File("../library/dist/kebbi_motion_library.json");
            lib = Library.parse(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
        }
        return lib;
    }

    /** 一個面向鏡頭、手臂姿勢和 q 相同的人（軀幹長 100 像素），關鍵點加上 noise 像素的雜訊。 */
    static PoseFrame person(Library lib, float[] q, long t, float noise, Random r) {
        PoseFrame f = new PoseFrame(t);
        put(f, PoseFrame.NOSE, 300, 65);
        put(f, PoseFrame.L_EYE, 306, 58);
        put(f, PoseFrame.R_EYE, 294, 58);
        put(f, PoseFrame.L_EAR, 315, 60);
        put(f, PoseFrame.R_EAR, 285, 60);
        put(f, PoseFrame.L_HIP, 320, 200);
        put(f, PoseFrame.R_HIP, 280, 200);
        float[] d = new float[6];
        for (int side = 0; side < 2; side++) {
            float sign = side == Motors.LEFT ? 1 : -1;
            lib.body.directions(side, Motors.armOf(q, side), new Body.ArmPoints(), d);
            float x = 300 + sign * 36, y = 100;
            put(f, PoseFrame.L_SHOULDER + side, x, y);
            x += sign * d[0] * 58;
            y -= d[1] * 58;
            put(f, PoseFrame.L_ELBOW + side, x, y);
            put(f, PoseFrame.L_WRIST + side, x + sign * d[3] * 50, y - d[4] * 50);
        }
        for (int k = 0; k < PoseFrame.COUNT; k++) {
            f.x[k] += (float) r.nextGaussian() * noise;
            f.y[k] += (float) r.nextGaussian() * noise;
        }
        return f;
    }

    private static void put(PoseFrame f, int k, float x, float y) {
        f.x[k] = x;
        f.y[k] = y;
        f.score[k] = 0.9f;
    }

    /** 休息 2 秒 → 跳 loops 次舞步 → 休息 2 秒，10 fps。 */
    static List<PoseFrame> dance(Library lib, String moveId, float bpm, int loops, float noise) {
        Library.Move m = lib.move(moveId);
        Random r = new Random(7);
        List<PoseFrame> out = new ArrayList<>();
        float beat = 60000f / bpm, length = m.beats * beat * loops;
        float[] q = new float[Motors.COUNT + 1], rest = Library.restPose();
        for (int t = 0; t <= 4000 + length; t += 100) {
            float in = t - 2000;
            if (in < 0 || in > length) {
                float w = in < 0 ? Math.min(1f, -in / 500f) : Math.min(1f, (in - length) / 500f);
                m.sample(0, q);
                for (int k = 1; k <= Motors.COUNT; k++) {
                    q[k] += (rest[k] - q[k]) * w;
                }
            } else {
                m.sample(in / beat % m.beats, q);
            }
            out.add(person(lib, q, t, noise, r));
        }
        return out;
    }
}
