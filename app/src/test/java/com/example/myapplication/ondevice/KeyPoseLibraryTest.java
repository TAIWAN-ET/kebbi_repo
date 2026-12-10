package com.example.myapplication.ondevice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Random;

public class KeyPoseLibraryTest {

    private static final KeyPoseLibrary LIB = KeyPoseLibrary.buildDefault();

    @Test
    public void everyEntryWithinLimitsAndSafe() {
        for (Limb l : Limb.values()) {
            assertTrue(LIB.entries(l).size() > 50);
            for (KeyPose k : LIB.entries(l)) {
                for (int i = 0; i < l.motors.length; i++) {
                    int m = l.motors[i];
                    assertTrue(k.id(), k.joints[i] >= KebbiHardware.libMinDeg(m) - 1e-3f);
                    assertTrue(k.id(), k.joints[i] <= KebbiHardware.libMaxDeg(m) + 1e-3f);
                }
                if (l != Limb.HEAD) {
                    assertTrue(k.id(), CollisionGuard.armSafe(k.joints));
                }
            }
        }
        System.out.println(LIB.describe());
        assertTrue("library too big for brute force on Kebbi: " + LIB.size(), LIB.size() < 3000);
    }

    @Test
    public void restPoseIsInLibrary() {
        boolean found = false;
        for (KeyPose k : LIB.entries(Limb.LEFT_ARM)) {
            if (k.descriptor[2] < -0.999f && k.descriptor[3] == 0f) {
                found = true;
            }
        }
        assertTrue(found);
    }

    /** 剪枝後的最佳解應該幾乎都和全部遍歷相同（FR-7 不能明顯降低配對品質）。 */
    @Test
    public void prunedMatchAgreesWithFullScan() {
        Random rnd = new Random(7);
        PlausibilityGate gate = new PlausibilityGate();
        MotionPredictor pred = new MotionPredictor(gate);
        MotionMatcher pruned = new MotionMatcher(LIB);
        MotionMatcher full = new MotionMatcher(LIB);
        full.prune = false;
        int same = 0, total = 0;
        long evalPruned = 0, evalFull = 0;
        for (int n = 0; n < 500; n++) {
            HumanTarget t = randomTarget(rnd);
            pruned.reset();
            full.reset();
            MotionMatcher.Result a = pruned.match(t, pred, 200, false);
            MotionMatcher.Result b = full.match(t, null, 200, false);
            evalPruned += a.evaluated;
            evalFull += b.evaluated;
            for (Limb l : new Limb[]{Limb.LEFT_ARM, Limb.RIGHT_ARM}) {
                if (b.chosen[l.ordinal()] == null) {
                    continue;
                }
                total++;
                if (a.chosen[l.ordinal()] != null
                        && Math.abs(a.distance[l.ordinal()] - b.distance[l.ordinal()]) < 1e-3f) {
                    same++;
                }
            }
        }
        System.out.printf("pruned agrees %d/%d, evaluated %.0f vs %.0f per decision%n",
                same, total, evalPruned / 500.0, evalFull / 500.0);
        assertTrue(same >= total * 0.97);
        assertTrue(evalPruned < evalFull);
    }

    static HumanTarget randomTarget(Random rnd) {
        HumanTarget t = new HumanTarget();
        t.headValid = t.leftValid = t.rightValid = true;
        t.headPitch = rnd.nextFloat() * 30 - 15;
        t.headYaw = rnd.nextFloat() * 50 - 25;
        for (float[] d : new float[][]{t.leftDir, t.rightDir}) {
            d[0] = rnd.nextFloat() * 1.6f - 0.4f;
            d[1] = rnd.nextFloat() * 1.4f - 0.3f;
            d[2] = rnd.nextFloat() * 2 - 1;
            ArmKinematics.normalize(d);
        }
        t.leftBend = rnd.nextFloat() * 90;
        t.rightBend = rnd.nextFloat() * 90;
        return t;
    }

    @Test
    public void armCandidatesContainNearbyEntries() {
        float[] down = {0, 0, -1};
        java.util.List<Integer> out = new java.util.ArrayList<>();
        LIB.armCandidates(Limb.LEFT_ARM, down, 30f, out);
        for (KeyPose k : LIB.entries(Limb.LEFT_ARM)) {
            if (ArmKinematics.angleDeg(down, k.descriptor) <= 30f) {
                assertTrue(k.id(), out.contains(k.index));
            }
        }
        assertEquals(false, out.isEmpty());
    }

    @Test
    public void armCandidatesNeverMissEntriesInsideRadius() {
        Random rnd = new Random(5);
        java.util.List<Integer> out = new java.util.ArrayList<>();
        for (int n = 0; n < 300; n++) {
            float[] d = {rnd.nextFloat() * 2 - 1, rnd.nextFloat() * 2 - 1, rnd.nextFloat() * 2 - 1};
            ArmKinematics.normalize(d);
            float radius = 10f + rnd.nextFloat() * 60f;
            LIB.armCandidates(Limb.RIGHT_ARM, d, radius, out);
            for (KeyPose k : LIB.entries(Limb.RIGHT_ARM)) {
                if (ArmKinematics.angleDeg(d, k.descriptor) <= radius) {
                    assertTrue(k.id() + " r=" + radius, out.contains(k.index));
                }
            }
        }
    }
}
