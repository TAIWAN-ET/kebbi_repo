package com.taiwanet.kebbi.solo.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.camera2.CameraAccessException;
import android.net.Uri;
import android.os.SystemClock;

import com.taiwanet.kebbi.solo.FaceTrack;
import com.taiwanet.kebbi.solo.PoseFile;
import com.taiwanet.kebbi.solo.PoseFrame;
import com.taiwanet.kebbi.solo.RgbFrame;
import com.taiwanet.kebbi.solo.Timeline;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** 鏡頭分析與表情辨識的測試：只看、只記錄，不動馬達。用的模型和正式模式相同。 */
final class VisionTest {

    private static final int FACE_EVERY = 2;
    private static final int PREVIEW = 320;
    private static final long PREVIEW_MS = 200;

    /** 給畫面顯示用。 */
    static final class View {
        final Bitmap image;
        final PoseFrame pose;
        /** 畫面座標 → 預覽圖座標：(x - left) × scale。 */
        final float left, top, scale;
        final float[] scores;
        final String text;

        View(Bitmap image, PoseFrame pose, float left, float top, float scale, float[] scores, String text) {
            this.image = image;
            this.pose = pose;
            this.left = left;
            this.top = top;
            this.scale = scale;
            this.scores = scores;
            this.text = text;
        }
    }

    interface Screen {
        void show(View view);
    }

    private final Context context;
    private final TestRun run;
    private final PoseEngine engine;
    private final AtomicBoolean cancel;

    VisionTest(Context context, TestRun run, PoseEngine engine, AtomicBoolean cancel) {
        this.context = context;
        this.run = run;
        this.engine = engine;
        this.cancel = cancel;
    }

    static boolean visible(PoseFrame p) {
        return p.score[PoseFrame.L_SHOULDER] > 0.25f || p.score[PoseFrame.R_SHOULDER] > 0.25f;
    }

    /** 逐張照片：姿態與表情。照片先由電腦轉正、縮到合理大小。 */
    JSONObject images() throws IOException, JSONException {
        File[] files = run.input.listFiles(File::isFile);
        if (files == null || files.length == 0) {
            throw new IOException("沒有照片：" + run.input);
        }
        Arrays.sort(files);
        Samples pose = new Samples(), face = new Samples();
        int people = 0, faces = 0, done = 0;
        try (FaceEngine faceEngine = new FaceEngine(context)) {
            for (File file : files) {
                if (cancel.get()) {
                    break;
                }
                Bitmap b = BitmapFactory.decodeFile(file.getPath());
                if (b == null) {
                    run.event("image", new JSONObject().put("file", file.getName()).put("error", "無法解碼"));
                    continue;
                }
                int w = b.getWidth(), h = b.getHeight();
                int[] px = new int[w * h];
                b.getPixels(px, 0, w, 0, 0, w, h);
                b.recycle();
                RgbFrame frame = new RgbFrame(px, w, h);
                if (done == 0) {            // 第一次推論含載入與暖機，不算進耗時
                    faceEngine.detect(FaceEngine.crop(frame, engine.detectStill(frame)));
                }
                long t0 = System.nanoTime();
                PoseFrame p = engine.detectStill(frame);
                long t1 = System.nanoTime();
                FaceEngine.Face f = faceEngine.detect(FaceEngine.crop(frame, p));
                long t2 = System.nanoTime();
                pose.add((t1 - t0) / 1e6);
                face.add((t2 - t1) / 1e6);
                people += visible(p) ? 1 : 0;
                faces += f == null ? 0 : 1;
                done++;
                run.event("image", describe(p, f).put("file", file.getName())
                        .put("poseMs", (t1 - t0) / 1e6).put("faceMs", (t2 - t1) / 1e6));
            }
        }
        return new JSONObject().put("engine", engine.name()).put("images", done).put("people", people)
                .put("faces", faces).put("poseMs", pose.json()).put("faceMs", face.json());
    }

    /** 整支影片：和「跟影片跳舞」相同的分析，結果存成 poses.json。 */
    JSONObject video(File file, VideoAnalyzer.Progress progress) throws IOException, JSONException, InterruptedException {
        VideoAnalyzer analyzer = new VideoAnalyzer(context);
        File result = new File(run.dir, "poses.json");
        Files.deleteIfExists(result.toPath());      // 測試要重新計算，不讀舊結果
        PoseFile p = analyzer.analyze(Uri.fromFile(file), result, engine, cancel, progress);
        JSONObject out = analyzer.stats == null ? new JSONObject() : analyzer.stats;
        if (p != null) {
            JSONArray changes = new JSONArray();
            for (Timeline.Face f : FaceTrack.events(p.faces)) {
                changes.put(new JSONArray().put(f.tMs).put(f.expression));
            }
            out.put("faceEvents", changes);
        }
        return out;
    }

    /** 即時鏡頭：姿態逐幀，表情在另一條執行緒。 */
    JSONObject camera(int displayDeg, int extraDeg, int seconds, Screen screen)
            throws CameraAccessException, IOException, InterruptedException, JSONException {
        Samples age = new Samples(), pose = new Samples(), poseDone = new Samples(), face = new Samples(),
                faceDone = new Samples(), preview = new Samples();
        FaceTrack.Switcher switcher = new FaceTrack.Switcher();
        AtomicReference<float[]> scores = new AtomicReference<>();
        AtomicReference<String> stable = new AtomicReference<>(FaceTrack.NAMES[0]);
        int[] faces = {0, 0};
        long start = System.nanoTime(), shown = 0;
        int frames = 0, seen = 0;
        int[] argb = new int[PREVIEW * PREVIEW];
        try (FaceWorker worker = new FaceWorker(context, (f, taken, ms) -> {
                 long now = SystemClock.elapsedRealtime();
                 scores.set(f == null ? null : f.scores);
                 String change = switcher.next(VideoAnalyzer.sample(taken, f));
                 if (change != null) {
                     stable.set(change);
                 }
                 face.add(ms);
                 faceDone.add(now - taken);
                 faces[0]++;
                 faces[1] += f == null ? 0 : 1;
                 try {
                     run.event("face", describe(null, f).put("taken", taken).put("inferMs", ms).put("stable", stable.get()));
                 } catch (JSONException e) {
                     throw new IllegalStateException(e);
                 }
             });
             CameraSource camera = new CameraSource(context, displayDeg, extraDeg)) {
            while (!cancel.get() && System.nanoTime() - start < seconds * 1_000_000_000L) {
                try (CameraSource.Shot shot = camera.next()) {
                    if (shot == null) {
                        continue;
                    }
                    if (frames == 0) {
                        start = System.nanoTime();      // 開相機的時間不算進 fps
                    }
                    long taken = shot.takenNano / 1_000_000, t0 = System.nanoTime();
                    PoseFrame p = engine.detect(shot.frame, taken);
                    double ms = (System.nanoTime() - t0) / 1e6;
                    if (frames % FACE_EVERY == 0) {
                        worker.offer(shot.frame, p, taken);
                    }
                    frames++;
                    seen += visible(p) ? 1 : 0;
                    age.add(shot.ageMs);
                    pose.add(ms);
                    poseDone.add(SystemClock.elapsedRealtime() - taken);
                    run.event("pose", describe(p, null).put("taken", taken).put("inferMs", ms));
                    if (System.nanoTime() - shown > PREVIEW_MS * 1_000_000) {
                        shown = System.nanoTime();
                        float w = shot.frame.width, h = shot.frame.height, side = Math.max(w, h);
                        shot.frame.sample(w / 2f, h / 2f, side, PREVIEW, argb);
                        screen.show(new View(Bitmap.createBitmap(argb, PREVIEW, PREVIEW, Bitmap.Config.ARGB_8888), p,
                                (w - side) / 2f, (h - side) / 2f, PREVIEW / side, scores.get(), String.format(Locale.US,
                                "%s，表情：%s　每秒 %.1f 幀，姿態 %.0f ms，表情 %.0f ms", visible(p) ? "看到人" : "沒看到人",
                                scores.get() == null ? "看不到臉" : stable.get(), frames * 1e9 / (System.nanoTime() - start),
                                pose.quantile(0.5), face.quantile(0.5))));
                        preview.since(shown);
                    }
                }
            }
        }
        double s = (System.nanoTime() - start) / 1e9;
        return new JSONObject().put("engine", engine.name()).put("frames", frames).put("people", seen)
                .put("faceRuns", faces[0]).put("faces", faces[1])
                .put("fps", Math.round(frames / s * 10) / 10.0).put("faceFps", Math.round(faces[0] / s * 10) / 10.0)
                .put("cameraAgeMs", age.json()).put("poseMs", pose.json()).put("captureToPoseMs", poseDone.json())
                .put("faceMs", face.json()).put("captureToFaceMs", faceDone.json()).put("previewMs", preview.json());
    }

    private static JSONObject describe(PoseFrame p, FaceEngine.Face f) throws JSONException {
        JSONObject o = new JSONObject();
        if (p != null) {
            JSONArray k = new JSONArray();
            for (int i = 0; i < PoseFrame.COUNT; i++) {
                k.put(new JSONArray().put(Math.round(p.x[i])).put(Math.round(p.y[i])).put(Math.round(p.score[i] * 100) / 100.0));
            }
            o.put("k", k);
        }
        if (f != null) {
            JSONArray s = new JSONArray();
            for (float v : f.scores) {
                s.put(Math.round(v * 1000) / 1000.0);
            }
            JSONObject b = new JSONObject();
            for (Map.Entry<String, Float> e : f.blendshapes.entrySet()) {
                b.put(e.getKey(), Math.round(e.getValue() * 1000) / 1000.0);
            }
            o.put("s", s).put("label", FaceTrack.NAMES[FaceTrack.best(f.scores)]).put("b", b);
        }
        return o;
    }
}
