package com.example.myapplication.ondevice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PlausibilityGateTest {

    private static HumanTarget arm(long t, float liftDeg) {
        HumanTarget h = new HumanTarget();
        h.timeMs = t;
        h.leftValid = h.rightValid = h.headValid = true;
        double r = Math.toRadians(liftDeg);
        h.leftDir[1] = (float) Math.sin(r);
        h.leftDir[2] = (float) -Math.cos(r);
        h.rightDir[2] = -1f;
        return h;
    }

    private static float lift(HumanTarget h) {
        return (float) Math.toDegrees(Math.acos(-h.leftDir[2]));
    }

    @Test
    public void singleFrameFlipIsRejected() {
        PlausibilityGate g = new PlausibilityGate();
        g.check(arm(0, 10));
        g.check(arm(200, 20));
        // 200 ms 內 20° → 170°＝750°/s，而且下一幀又回來：典型的偵測錯誤
        HumanTarget glitch = g.check(arm(400, 170));
        assertEquals(20f, lift(glitch), 0.5f);
        HumanTarget back = g.check(arm(600, 30));
        assertEquals(30f, lift(back), 0.5f);
        assertEquals(1, g.rejectedCount);
        assertEquals(0, g.recoveredCount);
    }

    @Test
    public void normalFastMoveIsNotRejected() {
        PlausibilityGate g = new PlausibilityGate();
        g.check(arm(0, 0));
        // 200 ms 抬 100°＝500°/s，快但合理
        HumanTarget h = g.check(arm(200, 100));
        assertEquals(100f, lift(h), 0.5f);
        assertEquals(0, g.rejectedCount);
    }

    @Test
    public void sustainedJumpIsAcceptedAfterConfirmFrames() {
        PlausibilityGate g = new PlausibilityGate();
        g.check(arm(0, 0));
        g.check(arm(100, 170));         // 被攔下
        HumanTarget h = g.check(arm(200, 172)); // 第二幀一致 → 承認
        assertEquals(172f, lift(h), 0.5f);
        assertEquals(1, g.recoveredCount);
        assertTrue(g.rejectedCount >= 1);
    }

    @Test
    public void invalidLimbHoldsLastValue() {
        PlausibilityGate g = new PlausibilityGate();
        g.check(arm(0, 40));
        HumanTarget lost = arm(200, 0);
        lost.leftValid = false;
        HumanTarget h = g.check(lost);
        assertTrue(h.leftValid);
        assertEquals(40f, lift(h), 0.5f);
    }
}
