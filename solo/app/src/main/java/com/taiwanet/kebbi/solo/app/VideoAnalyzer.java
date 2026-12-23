package com.taiwanet.kebbi.solo.app;

import android.content.Context;
import android.net.Uri;

import com.taiwanet.kebbi.solo.FaceTrack;
import com.taiwanet.kebbi.solo.PoseFile;
import com.taiwanet.kebbi.solo.PoseFrame;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 舞蹈模式的影片分析：解碼 → 每 100 ms 一次姿態、每 300 ms 一次表情。結果存檔，同一支影片只算一次。
 * 姿態在呼叫的執行緒算，表情在另一條執行緒算，兩者同時進行。
 */
final class VideoAnalyzer {

    static final int STEP_MS = 100, FACE_EVERY = 3;

    interface Progress {
        void onProgress(long doneMs, long totalMs);
    }

    private final Context context;
    /** 這次分析的耗時；讀快取時為 null。 */
    JSONObject stats;

    VideoAnalyzer(Context context) {
        this.context = context;
    }

    /** @param key 影片的識別（檔名與大小） */
    File cacheFile(String key, PoseEngine engine) throws IOException {
        return new File(folder(context, "poses"), key.replaceAll("[^\\p{L}\\p{N}._-]", "_") + "."
                + engine.getClass().getSimpleName() + ".json");
    }

    /** @param cache 結果存放處；已經存在就直接讀 @return null = 被取消 */
    PoseFile analyze(Uri uri, File cache, PoseEngine engine, AtomicBoolean cancel, Progress progress)
            throws IOException, JSONException, InterruptedException {
        if (cache.isFile()) {
            try {
                return PoseFile.parse(new String(Files.readAllBytes(cache.toPath()), StandardCharsets.UTF_8));
            } catch (JSONException e) {
                android.util.Log.w("VideoAnalyzer", "快取損壞，重新分析：" + e);
            }
        }
        PoseFile out = new PoseFile(engine.name());
        Samples pose = new Samples(), face = new Samples();
        List<Future<FaceTrack.Sample>> faces = new ArrayList<>();
        ExecutorService faceThread = Executors.newSingleThreadExecutor();
        long start = System.nanoTime();
        try (FaceEngine faceEngine = new FaceEngine(context)) {
            try {
                Media.video(context, uri, STEP_MS, (frame, t, total) -> {
                    long t0 = System.nanoTime();
                    PoseFrame p = engine.detect(frame, t);
                    pose.since(t0);
                    if (out.frames.size() % FACE_EVERY == 0) {
                        int[] crop = FaceEngine.crop(frame, p);
                        faces.add(faceThread.submit(() -> {
                            long t1 = System.nanoTime();
                            FaceTrack.Sample s = sample(t, faceEngine.detect(crop));
                            face.since(t1);
                            return s;
                        }));
                        waitFor(faces, faces.size() - 4);       // 表情算不過來時等一下，不讓裁好的圖堆積
                    }
                    out.frames.add(p);
                    progress.onProgress(t, total);
                    return !cancel.get();
                });
                waitFor(faces, faces.size() - 1);
            } finally {
                faceThread.shutdownNow();
                faceThread.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS);
            }
        }
        if (cancel.get()) {
            return null;
        }
        for (Future<FaceTrack.Sample> f : faces) {
            out.faces.add(get(f));
        }
        double wall = (System.nanoTime() - start) / 1e6;
        long length = out.frames.isEmpty() ? 0 : out.frames.get(out.frames.size() - 1).tMs;
        stats = new JSONObject().put("engine", engine.name()).put("frames", out.frames.size())
                .put("wallMs", Math.round(wall)).put("videoMs", length)
                .put("poseMs", pose.json()).put("faceMs", face.json());
        Files.write(cache.toPath(), out.toJson().getBytes(StandardCharsets.UTF_8));
        return out;
    }

    static FaceTrack.Sample sample(long tMs, FaceEngine.Face face) {
        return new FaceTrack.Sample(tMs, face == null ? null : face.scores);
    }

    private static void waitFor(List<Future<FaceTrack.Sample>> list, int index) {
        if (index >= 0) {
            get(list.get(index));
        }
    }

    private static FaceTrack.Sample get(Future<FaceTrack.Sample> f) {
        try {
            return f.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("分析中斷", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("表情辨識失敗：" + e.getCause(), e);
        }
    }

    /** App 專屬資料夾，不需要儲存權限，adb 可以直接存取。 */
    static File folder(Context context, String name) throws IOException {
        File dir = new File(context.getExternalFilesDir(null), name);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("無法建立資料夾 " + dir);
        }
        return dir;
    }
}
