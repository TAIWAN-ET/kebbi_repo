package com.example.myapplication.ondevice;

import static org.junit.Assert.assertTrue;

import com.example.myapplication.model.PoseFeature;
import com.example.myapplication.model.RobotCommand;
import com.example.myapplication.robot.RobotMapper;
import com.example.myapplication.robot.RobotMotor;

import org.junit.Test;

import java.util.List;
import java.util.Random;

/** FK 必須和 RobotMapper 的反解一致，否則動作庫的描述子和既有映射對不上。 */
public class ArmKinematicsTest {

    @Test
    public void fkInvertsRobotMapperForReachableDirections() {
        Random rnd = new Random(1);
        RobotMapper mapper = new RobotMapper();
        float[] fk = new float[3];
        int checked = 0;
        for (int n = 0; n < 2000; n++) {
            float[] d = {rnd.nextFloat() * 2 - 1, rnd.nextFloat() * 2 - 1, rnd.nextFloat() * 2 - 1};
            if (!ArmKinematics.normalize(d)) {
                continue;
            }
            PoseFeature f = new PoseFeature();
            f.hasArmDirection = true;
            f.leftArmForward = d[0];
            f.leftArmOut = d[1];
            f.leftArmUp = d[2];
            f.leftElbowAngle = f.rightElbowAngle = 175f;
            f.rightArmUp = -1f;
            List<RobotCommand> cmds = mapper.map(f);
            float z = get(cmds, RobotMotor.LEFT_SHOULDER_Z), y = get(cmds, RobotMotor.LEFT_SHOULDER_Y),
                    x = get(cmds, RobotMotor.LEFT_SHOULDER_X);
            // 只比沒被限位夾到的（夾到就本來不會一樣）
            if (atLimit(RobotMotor.LEFT_SHOULDER_Z, z) || atLimit(RobotMotor.LEFT_SHOULDER_Y, y)
                    || atLimit(RobotMotor.LEFT_SHOULDER_X, x)) {
                continue;
            }
            ArmKinematics.upperArmDir(z, y, x, fk);
            float err = ArmKinematics.angleDeg(fk, d);
            assertTrue("dir " + d[0] + "," + d[1] + "," + d[2] + " err " + err, err < 1f);
            checked++;
        }
        assertTrue("checked " + checked, checked > 200);
    }

    private static boolean atLimit(int m, float v) {
        return v <= RobotMapper.minDegFor(m) + 0.01f || v >= RobotMapper.maxDegFor(m) - 0.01f;
    }

    private static float get(List<RobotCommand> cmds, int motor) {
        for (RobotCommand c : cmds) {
            if (c.motorId == motor) {
                return c.degree;
            }
        }
        throw new AssertionError("missing motor " + motor);
    }
}
