package com.example.myapplication.analysis;

import com.example.myapplication.model.FaceExpression;
import com.example.myapplication.model.FaceFrame;
import com.taiwanet.kebbi.solo.FaceRules;

import java.util.EnumMap;
import java.util.Map;

/**
 * 由 blendshape 分數判斷單一幀的表情。
 *
 * <p>用途：表情辨識的「判斷」這一半（量測在 {@code pc/extract_face.py}）。
 * 每種表情一個 0~1 分數，最高且超過 {@link #MIN_SCORE} 的就是這一幀的表情，否則 {@link FaceExpression#NEUTRAL}。
 *
 * <p>誰會呼叫它：{@code robot.FaceScriptBuilder}（逐幀算分數再做時間平滑）、
 * PC 端 {@code pc.FaceExpressionEval}（用標註過的照片量準確度）。
 *
 * <p>不負責什麼：不做時間平滑、不決定 Kebbi 何時換臉、不讀檔。純 Java，PC 與 App 共用。
 *
 * <p>規則和門檻只有一份，在獨立版核心的 {@code com.taiwanet.kebbi.solo.FaceRules}
 * （{@code solo/core/src/main/java/...}），這裡只把結果換成 {@link FaceExpression}。
 * 準確率與量測方法見 {@code docs/face/accuracy.md}。
 */
public final class FaceExpressionAnalyzer {

    /** 最高分低於這個值就判成 NEUTRAL。 */
    public static final float MIN_SCORE = FaceRules.MIN_SCORE;

    private FaceExpressionAnalyzer() {
    }

    /**
     * 算出每種表情（不含 NEUTRAL）的分數。
     *
     * @param frame 臉部幀；沒偵測到臉時所有分數為 0
     * @return 表情 → 分數 0~1
     */
    public static Map<FaceExpression, Float> scores(FaceFrame frame) {
        float[] s = FaceRules.scores(frame.blendshapes);
        Map<FaceExpression, Float> scores = new EnumMap<>(FaceExpression.class);
        FaceExpression[] all = FaceExpression.values();
        for (int i = 1; i < all.length; i++) {
            scores.put(all[i], s[i]);
        }
        return scores;
    }

    /**
     * 判斷單一幀的表情。
     *
     * @param frame 臉部幀
     * @return 表情；沒偵測到臉或分數都不夠高時為 NEUTRAL
     */
    public static FaceExpression classify(FaceFrame frame) {
        return best(scores(frame));
    }

    /**
     * 從分數表挑出表情（{@code FaceScriptBuilder} 對平滑後的分數也用這個）。
     *
     * @param scores 表情 → 分數
     * @return 最高分且 ≥ {@link #MIN_SCORE} 的表情，否則 NEUTRAL
     */
    public static FaceExpression best(Map<FaceExpression, Float> scores) {
        FaceExpression[] all = FaceExpression.values();
        float[] s = new float[all.length];
        for (Map.Entry<FaceExpression, Float> e : scores.entrySet()) {
            s[e.getKey().ordinal()] = e.getKey() == FaceExpression.NEUTRAL ? 0f : e.getValue();
        }
        return all[FaceRules.best(s)];
    }
}
