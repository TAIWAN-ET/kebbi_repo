package com.example.myapplication.ondevice;

import com.example.myapplication.model.PoseFeature;

import java.util.ArrayList;
import java.util.List;

/**
 * 規格書 4.2 的流程（PoseFeature → 攔截 → 自然動作預測 → 動作庫配對），兩種模式共用。
 * 純 Java：同一份程式在 Kebbi 上跑，也在 PC / CI 的單元測試與效能量測中跑。
 */
public final class OnDevicePipeline {

    public final ModeConfig config;
    public final PlausibilityGate gate = new PlausibilityGate();
    public final MotionPredictor predictor = new MotionPredictor(gate);
    public final MotionMatcher matcher;
    /** 配對決策耗時（ms），NFR-1。 */
    public final LatencyStats decisionMs = new LatencyStats();
    public int fallbackCount;

    public OnDevicePipeline(ModeConfig config, KeyPoseLibrary library) {
        this.config = config;
        this.matcher = new MotionMatcher(library);
    }

    public void reset() {
        gate.reset();
        predictor.reset();
        matcher.reset();
        decisionMs.clear();
        fallbackCount = 0;
    }

    /**
     * 處理一個姿態。
     *
     * @param feature  姿態特徵；null＝這一幀沒偵測到人
     * @param timeMs   影片時間（舞蹈）或拍攝時間（互動）
     * @param horizonMs 互動模式往前預測多久；舞蹈模式傳 0
     * @param moving   馬達是否在動
     */
    public MotionMatcher.Result step(PoseFeature feature, long timeMs, long horizonMs, boolean moving) {
        long t0 = System.nanoTime();
        HumanTarget t = HumanTarget.from(feature, timeMs, config.mirror);
        gate.check(t);
        predictor.update(t);
        HumanTarget q = horizonMs > 0 ? predictor.predict(t, horizonMs) : t;
        long searchHorizon = Math.max(config.frameIntervalMs, horizonMs);
        MotionMatcher.Result r = matcher.match(q, predictor, searchHorizon, moving);
        for (Limb l : Limb.values()) {
            if (q.valid(l) && r.chosen[l.ordinal()] == null) {
                fallbackCount++;
            }
        }
        decisionMs.add((System.nanoTime() - t0) / 1e6);
        return r;
    }

    /** 舞蹈模式：整段特徵 → 取樣點目標。 */
    public List<DanceTimelinePlanner.Frame> analyzeDance(List<PoseFeature> features, List<Long> timesMs) {
        reset();
        List<DanceTimelinePlanner.Frame> frames = new ArrayList<>();
        for (int i = 0; i < features.size(); i++) {
            long t = timesMs.get(i);
            MotionMatcher.Result r = step(features.get(i), t, 0, true);
            DanceTimelinePlanner.Frame f = new DanceTimelinePlanner.Frame(t);
            f.apply(r);
            frames.add(f);
        }
        return frames;
    }

    /** 動作能量（沒有音軌時的 BPM 退路）：相鄰取樣點各肢體描述子變化量總和。 */
    public static float[] motionEnergy(List<PoseFeature> features) {
        float[] e = new float[features.size()];
        HumanTarget prev = null;
        for (int i = 0; i < features.size(); i++) {
            HumanTarget t = HumanTarget.from(features.get(i), 0, false);
            if (prev != null) {
                float s = 0f;
                if (t.leftValid && prev.leftValid) {
                    s += ArmKinematics.angleDeg(t.leftDir, prev.leftDir) + Math.abs(t.leftBend - prev.leftBend);
                }
                if (t.rightValid && prev.rightValid) {
                    s += ArmKinematics.angleDeg(t.rightDir, prev.rightDir) + Math.abs(t.rightBend - prev.rightBend);
                }
                if (t.headValid && prev.headValid) {
                    s += Math.abs(t.headYaw - prev.headYaw) + Math.abs(t.headPitch - prev.headPitch);
                }
                e[i] = s;
            }
            prev = t;
        }
        // 累積成「位置」型的包絡，BpmEstimator 會再做差分
        for (int i = 1; i < e.length; i++) {
            e[i] += e[i - 1] * 0.5f;
        }
        return e;
    }
}
