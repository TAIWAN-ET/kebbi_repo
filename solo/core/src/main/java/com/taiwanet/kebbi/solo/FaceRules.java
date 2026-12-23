package com.taiwanet.kebbi.solo;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 表情辨識的唯一參數來源：blendshape → 五種表情分數的規則，以及換臉的時間參數。
 *
 * <p>獨立版（{@link FaceTrack}）和電腦連線版（{@code app/.../analysis/FaceExpressionAnalyzer}、
 * {@code app/.../robot/KebbiFaceMap}）都讀這裡，不要在別處另寫一份。
 * 只用 java.util，電腦端 {@code pc/make_dance.py} 和 {@code pc/face_bench.py} 直接拿這個檔案編譯。
 *
 * <p>準確率怎麼量、數字是多少：{@code docs/face/accuracy.md}。
 */
public final class FaceRules {

    /** 表情名稱，分數陣列的順序（neutral 固定 0 分，其餘都不夠高時就是 neutral）。 */
    public static final String[] NAMES = {"neutral", "happy", "surprised", "angry", "sad"};

    /** 最高分低於這個值就判成 neutral。 */
    public static final float MIN_SCORE = 0.35f;

    /** 新表情要持續這麼久才換臉（毫秒）；過濾眨眼、說話嘴形。規格 v0.9 FR-18 暫定 500 ms。 */
    public static final int STABLE_MS = 500;
    /** 換臉後至少維持這麼久才能再換（毫秒）；Kebbi 的臉是一段動畫，換太快只會一直閃。 */
    public static final int HOLD_MS = 1200;
    /** 連續這麼久看不到臉就回預設臉（毫秒）。 */
    public static final int LOST_MS = 3000;
    /** 換臉指令提早送的時間（毫秒）：補臉部服務與動畫過場。【估計值，待實機錄影校正】 */
    public static final int LEAD_MS = 200;

    private FaceRules() {
    }

    // <face_fit.py> 由 pc/face_fit.py --write-java 產生，不要手改
    static final String[] KEYS = {
            "browDownLeft", "browDownRight", "browInnerUp", "browOuterUpLeft",
            "browOuterUpRight", "cheekPuff", "cheekSquintLeft", "cheekSquintRight",
            "eyeBlinkLeft", "eyeBlinkRight", "eyeLookDownLeft", "eyeLookDownRight",
            "eyeLookInLeft", "eyeLookInRight", "eyeLookOutLeft", "eyeLookOutRight",
            "eyeLookUpLeft", "eyeLookUpRight", "eyeSquintLeft", "eyeSquintRight",
            "eyeWideLeft", "eyeWideRight", "jawForward", "jawLeft",
            "jawOpen", "jawRight", "mouthClose", "mouthDimpleLeft",
            "mouthDimpleRight", "mouthFrownLeft", "mouthFrownRight", "mouthFunnel",
            "mouthLeft", "mouthLowerDownLeft", "mouthLowerDownRight", "mouthPressLeft",
            "mouthPressRight", "mouthPucker", "mouthRight", "mouthRollLower",
            "mouthRollUpper", "mouthShrugLower", "mouthShrugUpper", "mouthSmileLeft",
            "mouthSmileRight", "mouthStretchLeft", "mouthStretchRight", "mouthUpperUpLeft",
            "mouthUpperUpRight", "noseSneerLeft", "noseSneerRight",
    };
    static final float[] BIAS = {4.9746f, -3.9080f, -0.9578f, -0.8878f, 0.7789f};
    static final float[][] WEIGHTS = {
            {  // neutral
                0.9727f, -1.0782f, -0.6629f, 0.8962f, -0.2780f, -128.0870f, 0.0000f, 0.0000f,
                3.4395f, -0.1560f, -1.6970f, -0.1332f, -6.6933f, -2.8365f, -2.3003f, -6.1683f,
                -2.3243f, 2.9361f, -4.4256f, -1.9748f, -5.2228f, -17.5537f, 5.3112f, 3.5923f,
                -1.3259f, 29.2735f, 3.4335f, -3.1857f, -1.8891f, 5.3354f, -5.4378f, 1.9481f,
                -42.0815f, 2.5383f, -0.9726f, 2.7449f, -3.1537f, -0.7013f, 7.9540f, -2.6852f,
                5.0057f, 0.8813f, -1.7547f, -1.2070f, -0.6630f, 0.2460f, 0.5583f, -1.0299f,
                -1.1155f, 0.0000f, 0.0000f,
            },
            {  // happy
                -1.4237f, -2.1155f, 0.2186f, 2.3912f, 0.0621f, -18.7673f, 0.0000f, 0.0000f,
                -3.3133f, -3.2317f, 1.3953f, 1.4539f, 0.8223f, -3.0209f, 4.2844f, 1.7647f,
                -2.8747f, -1.8738f, 2.4623f, 5.8257f, 5.3772f, 10.3212f, -95.7584f, -7.2850f,
                -2.9511f, -36.9990f, 6.9402f, 5.4395f, 5.6815f, 10.9471f, -5.4888f, -2.0727f,
                17.7924f, -1.9538f, 1.7283f, 1.0190f, 1.0608f, -1.4604f, 23.4770f, -0.5905f,
                -0.1969f, 4.6297f, -10.7734f, 2.1105f, 1.5942f, -1.5531f, 0.3740f, 1.7759f,
                -0.6510f, 0.0000f, 0.0000f,
            },
            {  // surprised
                -0.0349f, 1.5990f, -0.8937f, -1.1384f, 2.1344f, 42.2534f, 0.0000f, 0.0000f,
                -2.8996f, 3.2132f, 1.0487f, -2.1184f, 4.0180f, 4.7516f, -3.0505f, 0.4924f,
                6.1384f, -5.3906f, 1.6058f, -1.0600f, 4.3234f, 15.6323f, 278.2988f, -2.1497f,
                1.7406f, 20.2005f, 0.3755f, 1.3783f, 2.0029f, -37.4126f, 23.2666f, 1.6329f,
                19.0542f, -3.8042f, -1.9456f, -5.5573f, 4.4233f, 1.1239f, 13.6258f, 3.6993f,
                -5.6178f, -9.0844f, 5.7040f, -1.0144f, 0.2022f, -5.3327f, -1.2306f, -0.4351f,
                1.7326f, 0.0000f, 0.0000f,
            },
            {  // angry
                -0.9988f, 2.2560f, -2.8606f, 0.2680f, 0.7668f, 61.6458f, 0.0000f, 0.0000f,
                0.7902f, -0.6187f, -0.0035f, -0.1078f, 5.0328f, -0.1235f, -0.5377f, -2.9089f,
                0.5199f, 1.8990f, 0.8125f, -1.7707f, 15.9577f, 0.3057f, -141.5302f, 3.3484f,
                2.8202f, 36.0963f, -6.0288f, 0.5570f, 3.7804f, 7.5974f, -0.9599f, 3.0504f,
                1.3495f, 4.3520f, 0.7911f, 2.4265f, -0.4368f, 0.6314f, 10.9006f, -2.5958f,
                4.3035f, 1.9974f, 2.8247f, 0.5192f, -1.1470f, 3.0499f, -0.7992f, 0.7484f,
                0.4387f, 0.0000f, 0.0000f,
            },
            {  // sad
                1.4847f, -0.6613f, 4.1986f, -2.4170f, -2.6853f, 42.9552f, 0.0000f, 0.0000f,
                1.9831f, 0.7931f, -0.7434f, 0.9054f, -3.1798f, 1.2293f, 1.6041f, 6.8201f,
                -1.4593f, 2.4292f, -0.4550f, -1.0202f, -20.4355f, -8.7056f, -46.3215f, 2.4940f,
                -0.2838f, -48.5714f, -4.7204f, -4.1891f, -9.5757f, 13.5328f, -11.3801f, -4.5588f,
                3.8853f, -1.1321f, 0.3987f, -0.6331f, -1.8937f, 0.4065f, -55.9574f, 2.1721f,
                -3.4944f, 1.5761f, 3.9994f, -0.4083f, 0.0135f, 3.5899f, 1.0976f, -1.0592f,
                -0.4048f, 0.0000f, 0.0000f,
            },
    };
    // </face_fit.py>

    /**
     * MediaPipe blendshape → 五種表情分數（順序同 {@link #NAMES}，neutral 固定 0）。
     *
     * <p>線性模型（多類別 logistic regression）：{@code 機率 = softmax(WEIGHTS · blendshape + BIAS)}，
     * neutral 也是其中一類，只是輸出時設成 0，交給 {@link #best} 的 {@link #MIN_SCORE} 決定。
     * 權重由 {@code pc/face_fit.py --write-java} 用公開資料集（CREMA-D、RAVDESS）訓練後寫入；
     * 缺的 blendshape 當 0。
     */
    public static float[] scores(Map<String, Float> b) {
        double[] z = new double[NAMES.length];
        double max = Double.NEGATIVE_INFINITY;
        for (int c = 0; c < z.length; c++) {
            double v = BIAS[c];
            for (int k = 0; k < KEYS.length; k++) {
                v += WEIGHTS[c][k] * get(b, KEYS[k]);
            }
            z[c] = v;
            max = Math.max(max, v);
        }
        double sum = 0;
        for (int c = 0; c < z.length; c++) {
            z[c] = Math.exp(z[c] - max);
            sum += z[c];
        }
        float[] s = new float[NAMES.length];
        for (int c = 1; c < s.length; c++) {
            s[c] = (float) (z[c] / sum);
        }
        return s;
    }

    /** 分數最高且 ≥ {@link #MIN_SCORE} 的表情索引，否則 0（neutral）；同分取前面的。 */
    public static int best(float[] s) {
        int best = 0;
        for (int i = 1; i < s.length; i++) {
            if (s[i] >= MIN_SCORE && s[i] > (best == 0 ? 0f : s[best])) {
                best = i;
            }
        }
        return best;
    }

    private static float get(Map<String, Float> b, String k) {
        Float v = b.get(k);
        return v == null ? 0f : v;
    }

    /**
     * 給電腦端量準確率用：stdin 讀 CSV（第一行是欄名，blendshape 欄用 MediaPipe 的名稱，其他欄忽略），
     * stdout 每行輸出 {@code 表情名稱,五個分數}。blendshape 欄是空的（沒偵測到臉）輸出 {@code none}。
     */
    public static void main(String[] args) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        PrintStream out = new PrintStream(System.out, false, "UTF-8");
        String header = in.readLine();
        if (header == null) {
            return;
        }
        String[] names = header.split(",", -1);
        String line;
        while ((line = in.readLine()) != null) {
            String[] cells = line.split(",", -1);
            Map<String, Float> b = new HashMap<>();
            for (int i = 0; i < names.length && i < cells.length; i++) {
                if (isNumber(cells[i])) {
                    b.put(names[i], Float.parseFloat(cells[i]));
                }
            }
            if (!b.containsKey("jawOpen")) {
                out.println("none");
                continue;
            }
            float[] s = scores(b);
            StringBuilder sb = new StringBuilder(NAMES[best(s)]);
            for (float v : s) {
                sb.append(String.format(Locale.US, ",%.4f", v));
            }
            out.println(sb);
        }
        out.flush();
    }

    private static boolean isNumber(String s) {
        if (s.isEmpty()) {
            return false;
        }
        try {
            Float.parseFloat(s);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
