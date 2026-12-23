package com.taiwanet.kebbi.solo;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

public class FaceRulesTest {

    private static Map<String, Float> face(Object... kv) {
        Map<String, Float> b = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            b.put((String) kv[i], ((Number) kv[i + 1]).floatValue());
        }
        return b;
    }

    private static String classify(Object... kv) {
        return FaceRules.NAMES[FaceRules.best(FaceRules.scores(face(kv)))];
    }

    @Test
    public void faceTrackReadsTheSharedConstants() {
        assertSame(FaceRules.NAMES, FaceTrack.NAMES);
        assertEquals(FaceRules.STABLE_MS, FaceTrack.STABLE_MS);
        assertEquals(FaceRules.HOLD_MS, FaceTrack.HOLD_MS);
        assertEquals(FaceRules.LOST_MS, FaceTrack.LOST_MS);
        assertEquals(FaceRules.LEAD_MS, FaceTrack.LEAD_MS);
        // 規格 v0.9：換臉穩定時間 500 ms
        assertEquals(500, FaceRules.STABLE_MS);
    }

    @Test
    public void typicalFacesGetTheirExpression() {
        // neutral：CREMA-D + RAVDESS 標成 neutral 的臉，每個 blendshape 取中位數（≥0.005 的才列）
        assertEquals("neutral", classify("browDownLeft", 0.010f, "browDownRight", 0.011f, "browInnerUp", 0.077f, "browOuterUpLeft", 0.116f, "browOuterUpRight", 0.070f, "eyeBlinkLeft", 0.114f, "eyeBlinkRight", 0.077f, "eyeLookDownLeft", 0.201f, "eyeLookDownRight", 0.201f, "eyeLookInLeft", 0.028f, "eyeLookInRight", 0.126f, "eyeLookOutLeft", 0.138f, "eyeLookOutRight", 0.033f, "eyeLookUpLeft", 0.048f, "eyeLookUpRight", 0.045f, "eyeSquintLeft", 0.323f, "eyeSquintRight", 0.263f, "eyeWideLeft", 0.008f, "eyeWideRight", 0.008f, "jawOpen", 0.066f, "mouthDimpleLeft", 0.006f, "mouthFunnel", 0.012f, "mouthLowerDownLeft", 0.008f, "mouthLowerDownRight", 0.009f, "mouthPressLeft", 0.024f, "mouthPressRight", 0.022f, "mouthPucker", 0.019f, "mouthRollUpper", 0.016f, "mouthShrugUpper", 0.011f, "mouthUpperUpRight", 0.005f));
        // happy：CREMA-D + RAVDESS 標成 happy 的臉，每個 blendshape 取中位數（≥0.005 的才列）
        assertEquals("happy", classify("browDownLeft", 0.006f, "browDownRight", 0.005f, "browInnerUp", 0.139f, "browOuterUpLeft", 0.170f, "browOuterUpRight", 0.115f, "eyeBlinkLeft", 0.156f, "eyeBlinkRight", 0.121f, "eyeLookDownLeft", 0.266f, "eyeLookDownRight", 0.253f, "eyeLookInLeft", 0.034f, "eyeLookInRight", 0.139f, "eyeLookOutLeft", 0.141f, "eyeLookOutRight", 0.037f, "eyeLookUpLeft", 0.045f, "eyeLookUpRight", 0.041f, "eyeSquintLeft", 0.427f, "eyeSquintRight", 0.425f, "eyeWideLeft", 0.007f, "eyeWideRight", 0.007f, "jawOpen", 0.095f, "mouthDimpleLeft", 0.009f, "mouthDimpleRight", 0.010f, "mouthFunnel", 0.009f, "mouthLowerDownLeft", 0.039f, "mouthLowerDownRight", 0.064f, "mouthPressLeft", 0.052f, "mouthPressRight", 0.060f, "mouthPucker", 0.007f, "mouthRollLower", 0.006f, "mouthRollUpper", 0.026f, "mouthShrugUpper", 0.007f, "mouthSmileLeft", 0.603f, "mouthSmileRight", 0.597f, "mouthStretchLeft", 0.009f, "mouthStretchRight", 0.016f, "mouthUpperUpLeft", 0.165f, "mouthUpperUpRight", 0.213f));
        // sad：CREMA-D + RAVDESS 標成 sad 的臉，每個 blendshape 取中位數（≥0.005 的才列）
        assertEquals("sad", classify("browDownLeft", 0.046f, "browDownRight", 0.047f, "browInnerUp", 0.052f, "browOuterUpLeft", 0.025f, "browOuterUpRight", 0.019f, "eyeBlinkLeft", 0.151f, "eyeBlinkRight", 0.113f, "eyeLookDownLeft", 0.194f, "eyeLookDownRight", 0.193f, "eyeLookInLeft", 0.024f, "eyeLookInRight", 0.138f, "eyeLookOutLeft", 0.160f, "eyeLookOutRight", 0.034f, "eyeLookUpLeft", 0.053f, "eyeLookUpRight", 0.051f, "eyeSquintLeft", 0.421f, "eyeSquintRight", 0.376f, "eyeWideLeft", 0.005f, "jawOpen", 0.051f, "mouthClose", 0.005f, "mouthFunnel", 0.009f, "mouthLowerDownLeft", 0.006f, "mouthLowerDownRight", 0.007f, "mouthPressLeft", 0.021f, "mouthPressRight", 0.023f, "mouthPucker", 0.015f, "mouthRollUpper", 0.010f, "mouthShrugUpper", 0.013f, "mouthSmileLeft", 0.010f, "mouthSmileRight", 0.009f, "mouthStretchRight", 0.006f, "mouthUpperUpLeft", 0.006f, "mouthUpperUpRight", 0.008f));
    }

    @Test
    public void scoresAreProbabilities() {
        float[] s = FaceRules.scores(face("mouthSmileLeft", 0.6f, "mouthSmileRight", 0.6f));
        float sum = 0f;
        for (float v : s) {
            sum += v;
        }
        assertEquals(0f, s[0], 0f);                 // neutral 固定 0，交給 MIN_SCORE
        assertTrue(sum > 0f && sum <= 1f);
    }

    @Test
    public void csvToolMatchesScores() throws Exception {
        String csv = "label,image,jawOpen,mouthSmileLeft,mouthSmileRight\n"
                + "happy,a.jpg,0.095,0.603,0.597\n"
                + "neutral,b.jpg,,,\n";
        InputStream in = System.in;
        PrintStream out = System.out;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try {
            System.setIn(new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)));
            System.setOut(new PrintStream(buf, true, "UTF-8"));
            FaceRules.main(new String[0]);
        } finally {
            System.setIn(in);
            System.setOut(out);
        }
        String[] lines = new String(buf.toByteArray(), StandardCharsets.UTF_8).trim().split("\\R");
        assertEquals(2, lines.length);
        float[] want = FaceRules.scores(face("jawOpen", 0.095f, "mouthSmileLeft", 0.603f, "mouthSmileRight", 0.597f));
        String[] got = lines[0].split(",");
        assertEquals(FaceRules.NAMES[FaceRules.best(want)], got[0]);
        for (int i = 0; i < want.length; i++) {
            assertEquals(want[i], Float.parseFloat(got[i + 1]), 1e-4f);
        }
        assertEquals("none", lines[1]);
    }
}
