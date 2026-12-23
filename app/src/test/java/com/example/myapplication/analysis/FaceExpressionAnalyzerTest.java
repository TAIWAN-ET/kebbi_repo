package com.example.myapplication.analysis;

import static org.junit.Assert.assertEquals;

import com.example.myapplication.model.FaceExpression;
import com.example.myapplication.model.FaceFrame;
import com.example.myapplication.robot.KebbiFaceMap;
import com.taiwanet.kebbi.solo.FaceRules;

import org.junit.Test;

import java.util.Random;

/** 電腦連線版和獨立版必須用同一份表情規則與換臉參數（FaceRules）。 */
public class FaceExpressionAnalyzerTest {

    private static final String[] KEYS = {"mouthSmileLeft", "mouthSmileRight", "mouthFrownLeft", "mouthFrownRight",
            "browInnerUp", "browOuterUpLeft", "browOuterUpRight", "browDownLeft", "browDownRight", "jawOpen",
            "mouthStretchLeft", "mouthStretchRight"};

    @Test
    public void timingConstantsComeFromFaceRules() {
        assertEquals(FaceRules.STABLE_MS, KebbiFaceMap.MIN_STABLE_MS);
        assertEquals(FaceRules.HOLD_MS, KebbiFaceMap.MIN_HOLD_MS);
        assertEquals(FaceRules.LOST_MS, KebbiFaceMap.FACE_LOST_RESET_MS);
        assertEquals(FaceRules.LEAD_MS, KebbiFaceMap.FACE_LEAD_MS);
        assertEquals(FaceRules.MIN_SCORE, FaceExpressionAnalyzer.MIN_SCORE, 0f);
    }

    @Test
    public void classifyMatchesFaceRulesOnRandomFaces() {
        Random rnd = new Random(7);
        for (int n = 0; n < 2000; n++) {
            FaceFrame f = new FaceFrame();
            f.detected = true;
            for (String k : KEYS) {
                f.blendshapes.put(k, rnd.nextFloat() * rnd.nextFloat());
            }
            FaceExpression got = FaceExpressionAnalyzer.classify(f);
            int want = FaceRules.best(FaceRules.scores(f.blendshapes));
            assertEquals(FaceRules.NAMES[want], got.name().toLowerCase(java.util.Locale.ROOT));
        }
    }
}
