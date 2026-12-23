package com.example.myapplication.ondevice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.example.myapplication.model.DanceScript;
import com.example.myapplication.model.RobotCommand;
import com.example.myapplication.robot.RobotMotor;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class DanceTimelinePlannerTest {

    private static List<DanceTimelinePlanner.Frame> headTurn(float deg, long atMs) {
        List<DanceTimelinePlanner.Frame> frames = new ArrayList<>();
        for (long t = 0; t <= 2000; t += 200) {
            DanceTimelinePlanner.Frame f = new DanceTimelinePlanner.Frame(t);
            f.target[RobotMotor.NECK_YAW] = t >= atMs ? deg : 0f;
            frames.add(f);
        }
        return frames;
    }

    private static long sendTimeOf(DanceTimelinePlanner.Plan p, int motor) {
        for (DanceScript.Step s : p.script.steps) {
            for (RobotCommand c : s.commands) {
                if (c.motorId == motor) {
                    return s.timeMs - p.videoStartOffsetMs;
                }
            }
        }
        throw new AssertionError();
    }

    @Test
    public void sendsEarlyByIdleDelay() {
        // 舞者在 800→1000 ms 間把頭轉 20°（100°/s，M2 120 指令可達 166）
        DanceTimelinePlanner.Plan p = DanceTimelinePlanner.plan(headTurn(20f, 1000), 1f, "t", 200);
        long send = sendTimeOf(p, RobotMotor.NECK_YAW);
        assertEquals(800 - KebbiHardware.idleDelayMs(RobotMotor.NECK_YAW), send);
        assertEquals(0, p.lateSegments);
    }

    @Test
    public void slowingDownStretchesTimeline() {
        DanceTimelinePlanner.Plan p = DanceTimelinePlanner.plan(headTurn(20f, 1000), 0.5f, "t", 200);
        long send = sendTimeOf(p, RobotMotor.NECK_YAW);
        assertEquals(1600 - KebbiHardware.idleDelayMs(RobotMotor.NECK_YAW), send);
    }

    @Test
    public void tooFastMoveIsCenteredAndCounted() {
        // 頭上下（M1 實際最快 68.6°/s）200 ms 內要轉 30° → 150°/s 做不到
        List<DanceTimelinePlanner.Frame> frames = new ArrayList<>();
        for (long t = 0; t <= 1000; t += 200) {
            DanceTimelinePlanner.Frame f = new DanceTimelinePlanner.Frame(t);
            f.target[RobotMotor.NECK_PITCH] = t >= 600 ? 15f : -15f;
            frames.add(f);
        }
        DanceTimelinePlanner.Plan p = DanceTimelinePlanner.plan(frames, 1f, "t", 200);
        assertTrue(p.lateSegments >= 1);
        DanceTimelinePlanner.Plan slower = DanceTimelinePlanner.planWithRate(frames, 1f, 0.5f, 0.0f, "t", 200);
        assertTrue(slower.rate < 1f);
    }

    @Test
    public void commandsRespectLimitsAndSpeeds() {
        List<DanceTimelinePlanner.Frame> frames = new ArrayList<>();
        java.util.Random rnd = new java.util.Random(3);
        for (long t = 0; t <= 10000; t += 200) {
            DanceTimelinePlanner.Frame f = new DanceTimelinePlanner.Frame(t);
            for (int m = 1; m <= 10; m++) {
                f.target[m] = rnd.nextFloat() * 400 - 200;
            }
            frames.add(f);
        }
        DanceTimelinePlanner.Plan p = DanceTimelinePlanner.plan(frames, 1f, "t", 200);
        long prev = Long.MIN_VALUE;
        for (DanceScript.Step s : p.script.steps) {
            assertTrue(s.timeMs >= 0 && s.timeMs >= prev);
            prev = s.timeMs;
            for (RobotCommand c : s.commands) {
                assertEquals(KebbiHardware.clampHard(c.motorId, c.degree), c.degree, 1e-4);
                assertTrue(c.speedDegPerSec >= KebbiHardware.minCmdSpeed(c.motorId) - 1e-3);
                assertTrue(c.speedDegPerSec <= KebbiHardware.maxCmdSpeed(c.motorId) + 1e-3);
            }
        }
    }
}
