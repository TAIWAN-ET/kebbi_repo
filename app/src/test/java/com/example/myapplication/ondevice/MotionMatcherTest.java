package com.example.myapplication.ondevice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class MotionMatcherTest {

    private static final KeyPoseLibrary LIB = KeyPoseLibrary.buildDefault();

    private static HumanTarget fromPose(KeyPose left, KeyPose right) {
        HumanTarget t = new HumanTarget();
        t.leftValid = t.rightValid = true;
        System.arraycopy(left.descriptor, 0, t.leftDir, 0, 3);
        t.leftBend = left.descriptor[3];
        System.arraycopy(right.descriptor, 0, t.rightDir, 0, 3);
        t.rightBend = right.descriptor[3];
        return t;
    }

    @Test
    public void exactLibraryPoseIsMatched() {
        KeyPose l = LIB.entries(Limb.LEFT_ARM).get(LIB.entries(Limb.LEFT_ARM).size() / 2);
        KeyPose r = LIB.entries(Limb.RIGHT_ARM).get(3);
        MotionMatcher m = new MotionMatcher(LIB);
        MotionMatcher.Result res = m.match(fromPose(l, r), null, 200, false);
        if (CollisionGuard.pairSafe(l.joints, r.joints)) {
            assertEquals(0f, res.distance[Limb.LEFT_ARM.ordinal()], 0.1f);
            assertEquals(0f, res.distance[Limb.RIGHT_ARM.ordinal()], 0.1f);
        }
        assertNull("head invalid → hold", res.chosen[Limb.HEAD.ordinal()]);
    }

    @Test
    public void unreachableDirectionMapsToNearestReachable() {
        HumanTarget t = new HumanTarget();
        t.leftValid = true;
        // 手臂往正後方水平伸（肩 Y 上限 27°，做不到）
        t.leftDir[0] = -1f;
        MotionMatcher m = new MotionMatcher(LIB);
        m.maxArmDist = 180f;
        MotionMatcher.Result res = m.match(t, null, 200, false);
        KeyPose k = res.chosen[Limb.LEFT_ARM.ordinal()];
        assertNotNull(k);
        assertTrue(k.joints[Limb.ARM_Y] <= KebbiHardware.libMaxDeg(Limb.LEFT_ARM.motors[Limb.ARM_Y]));
    }

    @Test
    public void lowConfidenceFallsBackToHold() {
        HumanTarget t = new HumanTarget();
        t.leftValid = true;
        t.leftDir[0] = -1f;  // 正後方，最近的姿勢也差很多
        MotionMatcher m = new MotionMatcher(LIB);
        m.maxArmDist = 20f;
        MotionMatcher.Result res = m.match(t, null, 200, false);
        assertNull(res.chosen[Limb.LEFT_ARM.ordinal()]);
        assertTrue(!res.confident[Limb.LEFT_ARM.ordinal()]);
    }

    @Test
    public void crossingArmsAreAvoided() {
        // 兩手往前舉、內收、彎肘：ArmSSquare 類的碰撞姿勢
        float[] folded = {-60f, -90f, 5f, -60f};
        float[] dir = new float[3];
        ArmKinematics.upperArmDir(folded[0], folded[1], folded[2], dir);
        HumanTarget t = new HumanTarget();
        t.leftValid = t.rightValid = true;
        System.arraycopy(dir, 0, t.leftDir, 0, 3);
        System.arraycopy(dir, 0, t.rightDir, 0, 3);
        t.leftBend = t.rightBend = 60f;
        MotionMatcher m = new MotionMatcher(LIB);
        MotionMatcher.Result res = m.match(t, null, 200, false);
        KeyPose l = res.chosen[Limb.LEFT_ARM.ordinal()], r = res.chosen[Limb.RIGHT_ARM.ordinal()];
        assertTrue(CollisionGuard.pairSafe(l == null ? null : l.joints, r == null ? null : r.joints));
        assertTrue(res.collisionAvoided);
    }

    @Test
    public void hysteresisKeepsCurrentPoseForTinyChanges() {
        MotionMatcher m = new MotionMatcher(LIB);
        KeyPose l = LIB.entries(Limb.LEFT_ARM).get(10);
        KeyPose r = LIB.entries(Limb.RIGHT_ARM).get(10);
        HumanTarget t = fromPose(l, r);
        m.match(t, null, 200, false);
        // 稍微偏一點（2°），不應該換姿勢
        t.leftDir[0] += 0.03f;
        ArmKinematics.normalize(t.leftDir);
        MotionMatcher.Result res = m.match(t, null, 200, true);
        assertEquals(l, res.chosen[Limb.LEFT_ARM.ordinal()]);
    }
}
