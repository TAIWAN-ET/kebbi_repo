package com.example.myapplication.ondevice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.example.myapplication.robot.RobotMotor;

import org.junit.Test;

public class KebbiHardwareTest {

    @Test
    public void saturatedMotorsCapAt120() {
        assertEquals(120f, KebbiHardware.maxCmdSpeed(RobotMotor.NECK_PITCH), 0.01f);   // M1 68.6 飽和
        assertEquals(120f, KebbiHardware.maxCmdSpeed(RobotMotor.NECK_YAW), 0.01f);     // M2
        assertEquals(120f, KebbiHardware.maxCmdSpeed(RobotMotor.LEFT_SHOULDER_X), 0.01f); // M9
        assertEquals(200f, KebbiHardware.maxCmdSpeed(RobotMotor.RIGHT_SHOULDER_Z), 0.01f); // M3
    }

    @Test
    public void shoulderXNeverBelowStallSpeed() {
        assertTrue(KebbiHardware.cmdSpeedFor(RobotMotor.RIGHT_SHOULDER_X, 5f) >= 31f);
        assertTrue(KebbiHardware.cmdSpeedFor(RobotMotor.LEFT_SHOULDER_X, 5f) >= 31f);
    }

    @Test
    public void cmdSpeedInvertsActualSpeed() {
        for (int m = 1; m <= 10; m++) {
            for (float want = 40f; want < KebbiHardware.maxActualSpeed(m); want += 10f) {
                float cmd = KebbiHardware.cmdSpeedFor(m, want);
                assertEquals("M" + m + " want " + want, want, KebbiHardware.actualSpeed(m, cmd), 0.5f);
            }
        }
    }

    @Test
    public void libLimitsInsideHardLimits() {
        for (int m = 1; m <= 10; m++) {
            assertTrue(KebbiHardware.libMinDeg(m) >= KebbiHardware.clampHard(m, -1000f));
            assertTrue(KebbiHardware.libMaxDeg(m) <= KebbiHardware.clampHard(m, 1000f));
        }
    }
}
