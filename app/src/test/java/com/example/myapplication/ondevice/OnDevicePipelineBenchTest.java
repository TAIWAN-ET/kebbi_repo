package com.example.myapplication.ondevice;

import static org.junit.Assert.assertTrue;

import com.example.myapplication.model.PoseFeature;

import org.junit.Test;

import java.util.Random;

/**
 * PC 上的配對決策效能（NFR-1 參考值）。Kebbi 的 CPU 慢很多，真正的數字要用 App 的「效能量測」在實機上跑；
 * 這裡只證明演算法本身是微秒~毫秒等級，瓶頸不在配對而在姿態模型。
 */
public class OnDevicePipelineBenchTest {

    @Test
    public void decisionLatency() {
        long b0 = System.nanoTime();
        KeyPoseLibrary lib = KeyPoseLibrary.buildDefault();
        double buildMs = (System.nanoTime() - b0) / 1e6;
        Random rnd = new Random(11);
        for (boolean prune : new boolean[]{false, true}) {
            OnDevicePipeline p = new OnDevicePipeline(ModeConfig.interactive(), lib);
            p.matcher.prune = prune;
            long evaluated = 0;
            float leftOut = 0.2f, leftUp = -0.9f;
            for (int i = 0; i < 3000; i++) {
                PoseFeature f = new PoseFeature();
                f.hasArmDirection = true;
                f.headConfident = f.leftArmConfident = f.rightArmConfident = true;
                // 平滑隨機漫步（像真人），偶爾跳變
                leftOut += (rnd.nextFloat() - 0.5f) * 0.2f;
                leftUp += (rnd.nextFloat() - 0.5f) * 0.2f;
                f.leftArmForward = 0.3f;
                f.leftArmOut = leftOut;
                f.leftArmUp = leftUp;
                f.rightArmForward = rnd.nextFloat() * 0.2f;
                f.rightArmOut = 0.5f;
                f.rightArmUp = -0.5f;
                f.leftElbowAngle = 120 + rnd.nextFloat() * 40;
                f.rightElbowAngle = 170;
                f.headYaw = rnd.nextFloat() * 10;
                MotionMatcher.Result r = p.step(f, i * 150L, 250, i % 2 == 0);
                evaluated += r.evaluated;
            }
            System.out.printf("[bench] build=%.1fms prune=%s decision %s, evaluated/decision=%.0f of %d%n",
                    buildMs, prune, p.decisionMs.summary("ms"), evaluated / 3000.0, lib.size());
            assertTrue(p.decisionMs.percentile(95) < 20);
        }
    }
}
