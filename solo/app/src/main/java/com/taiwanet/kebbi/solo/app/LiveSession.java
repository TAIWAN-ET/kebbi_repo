package com.taiwanet.kebbi.solo.app;

import android.content.Context;
import android.hardware.camera2.CameraAccessException;

import com.taiwanet.kebbi.solo.FaceTrack;
import com.taiwanet.kebbi.solo.Library;
import com.taiwanet.kebbi.solo.LivePlanner;
import com.taiwanet.kebbi.solo.PoseFrame;
import com.taiwanet.kebbi.solo.Timeline;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** 互動模式：相機 → 姿態 → 決策，永遠只處理最新一幀；ctlMotor 在 {@link MotorSender} 的執行緒送。 */
final class LiveSession {

    private static final int FACE_EVERY = 5;

    interface Status {
        void onStatus(double fps, double poseMs, double ageMs, boolean seen);
    }

    private final Library lib;
    private final KebbiDriver driver;

    LiveSession(Library lib, KebbiDriver driver) {
        this.lib = lib;
        this.driver = driver;
    }

    /** 執行到 cancel 為止。呼叫前機器人要在休息姿勢，且已有相機權限。 */
    JSONObject run(Context context, PoseEngine engine, int displayDeg, int extraDeg, AtomicBoolean cancel, Status status)
            throws CameraAccessException, IOException, InterruptedException, JSONException {
        FaceTrack.Switcher switcher = new FaceTrack.Switcher();
        LivePlanner planner = new LivePlanner(lib);
        Samples pose = new Samples(), age = new Samples(), decide = new Samples(), total = new Samples();
        Samples call = new Samples(), queued = new Samples();
        long start = System.nanoTime(), lastStatus = 0;
        int frames = 0, seen = 0, commands = 0;
        try (FaceWorker faces = new FaceWorker(context, (face, taken, ms) -> {
                 String f = switcher.next(VideoAnalyzer.sample(taken, face));
                 if (f != null) {
                     driver.face(f);
                 }
             });
             CameraSource camera = new CameraSource(context, displayDeg, extraDeg);
             MotorSender sender = new MotorSender(driver, call, queued)) {
            while (!cancel.get()) {
                PoseFrame p;
                double ageMs;
                try (CameraSource.Shot shot = camera.next()) {
                    if (shot == null) {
                        continue;
                    }
                    ageMs = shot.ageMs;
                    long taken = Math.round((System.nanoTime() - start) / 1e6 - ageMs);
                    long t0 = System.nanoTime();
                    p = engine.detect(shot.frame, taken);
                    pose.since(t0);
                    if (frames % FACE_EVERY == 0) {
                        faces.offer(shot.frame, p, taken);
                    }
                }
                long now = Math.round((System.nanoTime() - start) / 1e6);
                long t1 = System.nanoTime();
                List<Timeline.Cmd> cmds = planner.next(p, now);
                decide.since(t1);
                sender.send(cmds);
                double done = (System.nanoTime() - start) / 1e6 - p.tMs;
                age.add(ageMs);
                total.add(done);
                commands += cmds.size();
                frames++;
                boolean visible = VisionTest.visible(p);
                seen += visible ? 1 : 0;
                if (now - lastStatus > 500) {
                    lastStatus = now;
                    status.onStatus(frames * 1000.0 / now, pose.quantile(0.5), done, visible);
                }
            }
        } finally {
            driver.hold();
        }
        double seconds = (System.nanoTime() - start) / 1e9;
        return new JSONObject().put("engine", engine.name()).put("frames", frames).put("seen", seen)
                .put("fps", Math.round(frames / seconds * 10) / 10.0).put("commands", commands)
                .put("cameraAgeMs", age.json()).put("poseMs", pose.json()).put("decideMs", decide.json())
                .put("captureToCommandMs", total.json()).put("ctlMotorMs", call.json()).put("sendWaitMs", queued.json());
    }
}
