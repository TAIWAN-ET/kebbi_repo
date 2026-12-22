package com.taiwanet.kebbi.solo.app;

import android.content.Context;

import com.taiwanet.kebbi.solo.Choreographer;
import com.taiwanet.kebbi.solo.DancePlanner;
import com.taiwanet.kebbi.solo.Library;
import com.taiwanet.kebbi.solo.LivePlanner;
import com.taiwanet.kebbi.solo.Motors;
import com.taiwanet.kebbi.solo.PoseFrame;
import com.taiwanet.kebbi.solo.YuvFrame;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;

/** 在 Kebbi 上量各步驟的實際耗時。馬達只下「停在現在角度」的指令，機器人不會動。 */
final class Benchmark {

    private static final int RUNS = 30, WARM_UP = 5;

    interface Step {
        void run() throws Exception;
    }

    interface Log {
        void line(String text);
    }

    private final JSONObject out = new JSONObject();
    private final AtomicBoolean cancel;
    private final Log log;

    Benchmark(AtomicBoolean cancel, Log log) {
        this.cancel = cancel;
        this.log = log;
    }

    JSONObject run(Context context, Library lib, KebbiDriver driver) throws Exception {
        YuvFrame frame = noise(1280, 720);
        int[] argb = new int[192 * 192];
        measure("取樣 192×192", RUNS, () -> frame.sample(640, 360, 720, 192, argb));
        for (int threads : new int[]{2, 4, 6, 8}) {
            try (MoveNetEngine e = MoveNetEngine.open(context, threads)) {
                if (e == null) {
                    out.put("MoveNet", "沒有模型檔");
                    log.line("MoveNet：沒有模型檔");
                    break;
                }
                measure("MoveNet " + threads + " 執行緒", RUNS, () -> e.detect(frame, 0));
            }
        }
        try (BlazePoseEngine e = new BlazePoseEngine(context)) {
            measure("Pose Lite（畫面沒有人，含偵測器）", RUNS, () -> e.detect(frame, 0));
        }
        try (FaceEngine e = new FaceEngine(context)) {
            int[] crop = FaceEngine.crop(frame, new PoseFrame(0));
            measure("表情（畫面沒有臉）", RUNS, () -> e.detect(crop));
        }
        DancePlanner planner = new DancePlanner(lib);
        measure("規劃 110 秒舞步展示", 3, () -> {
            Choreographer.Dance show = Choreographer.showcase(lib, 110f);
            planner.fromTrack(show.track, show.actions, show.faces);
        });
        LivePlanner live = new LivePlanner(lib);
        Random rnd = new Random(1);
        long[] t = {0};
        measure("互動決策一幀", 200, () -> {
            t[0] += 60;
            PoseFrame p = new PoseFrame(t[0]);
            for (int k = 0; k < PoseFrame.COUNT; k++) {     // 大致站立的人加上亂揮的手
                p.x[k] = 320 + (k % 2 == 0 ? -40 : 40) + (k > 6 && k < 11 ? rnd.nextInt(120) - 60 : 0);
                p.y[k] = 100 + k * 18 + (k > 6 && k < 11 ? rnd.nextInt(160) - 80 : 0);
                p.score[k] = 0.9f;
            }
            live.next(p, t[0] + 80);
        });
        driver.awaitReady();
        if (driver.ready()) {
            float[] q = driver.present();
            measure("讀 10 顆馬達角度", RUNS, driver::present);
            int[] m = {0};
            measure("ctlMotor 一次", RUNS, () -> {
                m[0] = m[0] % Motors.COUNT + 1;
                driver.motor(m[0], q[m[0]], 30f);
            });
        }
        return out;
    }

    private void measure(String name, int runs, Step step) throws Exception {
        if (cancel.get()) {
            return;
        }
        for (int i = 0; i < Math.min(WARM_UP, runs); i++) {
            step.run();
        }
        Samples s = new Samples();
        for (int i = 0; i < runs && !cancel.get(); i++) {
            long t0 = System.nanoTime();
            step.run();
            s.since(t0);
        }
        put(name, s);
    }

    private void put(String name, Samples s) throws JSONException {
        out.put(name, s.json());
        log.line(String.format(java.util.Locale.US, "%s：%.1f ms（p95 %.1f）", name, s.quantile(0.5), s.quantile(0.95)));
    }

    private static YuvFrame noise(int w, int h) {
        ByteBuffer y = ByteBuffer.allocateDirect(w * h), uv = ByteBuffer.allocateDirect(w * h / 2);
        byte[] row = new byte[w];
        Random r = new Random(1);
        for (int i = 0; i < h; i++) {
            r.nextBytes(row);
            y.put(row);
        }
        ByteBuffer v = uv.duplicate();
        ((Buffer) y).rewind();
        ((Buffer) v).position(1);
        return new YuvFrame(y, w, 1, uv, v, w, 2, 0, 0, w, h, 0);
    }
}
