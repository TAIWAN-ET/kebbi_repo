package com.example.myapplication.ondevice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Random;

public class BpmEstimatorTest {

    private static float[] pulses(float bpm, float rateHz, float seconds, long seed) {
        Random rnd = new Random(seed);
        int n = (int) (rateHz * seconds);
        float[] e = new float[n];
        double period = rateHz * 60.0 / bpm;
        for (int i = 0; i < n; i++) {
            double phase = (i % period) / period;
            e[i] = (float) (Math.exp(-phase * 8) + 0.15 * rnd.nextGaussian());
        }
        return e;
    }

    @Test
    public void audioEnvelope120() {
        BpmEstimator.Result r = BpmEstimator.estimate(pulses(120, 100, 20, 1), 100, "audio");
        assertEquals(120f, r.bpm, 2f);
    }

    @Test
    public void audioEnvelope92() {
        BpmEstimator.Result r = BpmEstimator.estimate(pulses(92, 100, 20, 2), 100, "audio");
        assertEquals(92f, r.bpm, 2f);
    }

    @Test
    public void coarseMotionEnergyAt5Hz() {
        BpmEstimator.Result r = BpmEstimator.estimate(pulses(75, 5, 40, 3), 5, "motion");
        assertEquals(75f, r.bpm, 6f);
    }

    @Test
    public void tooShortReturnsNaN() {
        assertTrue(Float.isNaN(BpmEstimator.estimate(new float[10], 100, "audio").bpm));
    }

    @Test
    public void rateForTarget() {
        assertEquals(1f, BpmEstimator.rateForTarget(100, 110, 0.83f), 1e-6);
        assertEquals(110f / 128f, BpmEstimator.rateForTarget(128, 110, 0.83f), 1e-4);
        assertEquals(0.83f, BpmEstimator.rateForTarget(170, 110, 0.83f), 1e-6);
    }
}
