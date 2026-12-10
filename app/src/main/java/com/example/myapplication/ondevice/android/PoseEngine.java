package com.example.myapplication.ondevice.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import com.example.myapplication.model.Landmark;
import com.example.myapplication.model.PoseFrame;
import com.example.myapplication.model.PoseLandmark;
import com.example.myapplication.ondevice.LatencyStats;
import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.core.Delegate;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker;
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarkerResult;

import java.io.Closeable;
import java.util.ArrayList;
import java.util.List;

/**
 * 在 Kebbi 上跑姿態模型：MediaPipe Pose Landmarker <b>Lite</b>（assets/pose_landmarker_lite.task，5.8 MB）。
 *
 * <p>為了省 CPU 的幾個選擇（效果都要在實機上量，見「效能量測」按鈕）：
 * <ul>
 *   <li><b>VIDEO 模式</b>：MediaPipe 會用上一幀的結果追蹤，只有追丟時才再跑人體偵測器，
 *       比 IMAGE 模式每幀都偵測省一半左右的推論（官方說法，Kebbi 上【待量測】）。</li>
 *   <li><b>先縮圖</b>：模型輸入只有 256×256，原始 720p/1080p 畫面先縮到最長邊 {@code maxSide}，
 *       省掉 Bitmap 複製與 MediaPipe 內部縮放的成本。</li>
 *   <li>CPU 為預設；可選 GPU delegate，Kebbi 的 GPU 驅動不支援時自動退回 CPU【待量測】。</li>
 * </ul>
 * 一個 PoseEngine 只給一個時間序列用（時間戳必須遞增）；換影片 / 換模式就建新的。
 */
public final class PoseEngine implements Closeable {

    private static final String TAG = "PoseEngine";
    private static final String MODEL = "pose_landmarker_lite.task";

    private final PoseLandmarker landmarker;
    private final int maxSide;
    private long lastTs = Long.MIN_VALUE;
    public final String delegate;

    /** 前處理（縮圖、轉 ARGB_8888）耗時（ms）。 */
    public final LatencyStats prepMs = new LatencyStats();
    /** 模型推論耗時（ms）。 */
    public final LatencyStats inferMs = new LatencyStats();
    public int detected, missed;

    public PoseEngine(Context context, int maxSide, boolean tryGpu) {
        this.maxSide = maxSide;
        PoseLandmarker lm = null;
        String used = "CPU";
        if (tryGpu) {
            try {
                lm = create(context, Delegate.GPU);
                used = "GPU";
            } catch (RuntimeException e) {
                Log.w(TAG, "GPU delegate failed, fallback CPU: " + e.getMessage());
            }
        }
        if (lm == null) {
            lm = create(context, Delegate.CPU);
            used = "CPU";
        }
        landmarker = lm;
        delegate = used;
    }

    private static PoseLandmarker create(Context context, Delegate delegate) {
        BaseOptions base = BaseOptions.builder()
                .setModelAssetPath(MODEL)
                .setDelegate(delegate)
                .build();
        PoseLandmarker.PoseLandmarkerOptions options = PoseLandmarker.PoseLandmarkerOptions.builder()
                .setBaseOptions(base)
                .setRunningMode(RunningMode.VIDEO)
                .setNumPoses(1)
                .setMinPoseDetectionConfidence(0.5f)
                .setMinPosePresenceConfidence(0.5f)
                .setMinTrackingConfidence(0.5f)
                .build();
        return PoseLandmarker.createFromOptions(context, options);
    }

    /**
     * 偵測一張畫面。呼叫端保有 bitmap 的所有權（這裡不 recycle 傳入的 bitmap）。
     *
     * @return 姿態；沒偵測到人回傳 null
     */
    public PoseFrame detect(Bitmap bitmap, long timeMs) {
        long t0 = System.nanoTime();
        Bitmap input = prepare(bitmap);
        long t1 = System.nanoTime();
        long ts = timeMs <= lastTs ? lastTs + 1 : timeMs;
        lastTs = ts;
        PoseLandmarkerResult result;
        try {
            MPImage image = new BitmapImageBuilder(input).build();
            result = landmarker.detectForVideo(image, ts);
        } finally {
            if (input != bitmap) {
                input.recycle();
            }
        }
        long t2 = System.nanoTime();
        prepMs.add((t1 - t0) / 1e6);
        inferMs.add((t2 - t1) / 1e6);
        if (result == null || result.landmarks().isEmpty()) {
            missed++;
            return null;
        }
        detected++;
        List<com.google.mediapipe.tasks.components.containers.Landmark> world =
                result.worldLandmarks() == null || result.worldLandmarks().isEmpty()
                        ? null : result.worldLandmarks().get(0);
        return toPoseFrame(timeMs, result.landmarks().get(0), world);
    }

    private Bitmap prepare(Bitmap src) {
        int w = src.getWidth(), h = src.getHeight();
        float scale = Math.min(1f, maxSide / (float) Math.max(w, h));
        if (scale >= 0.999f && src.getConfig() == Bitmap.Config.ARGB_8888) {
            return src;
        }
        Bitmap scaled = scale < 0.999f
                ? Bitmap.createScaledBitmap(src, Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)), true)
                : src;
        if (scaled.getConfig() != Bitmap.Config.ARGB_8888) {
            Bitmap argb = scaled.copy(Bitmap.Config.ARGB_8888, false);
            if (scaled != src) {
                scaled.recycle();
            }
            scaled = argb;
        }
        return scaled;
    }

    /** 與 VideoAnalyzer.toPoseFrame 相同的轉換（visibility/presence 沒回報時當 1）。 */
    static PoseFrame toPoseFrame(long timeMs, List<NormalizedLandmark> raw,
                                 List<com.google.mediapipe.tasks.components.containers.Landmark> rawWorld) {
        List<Landmark> landmarks = new ArrayList<>(PoseLandmark.COUNT);
        List<Landmark> world = new ArrayList<>(PoseLandmark.COUNT);
        for (int id = 0; id < PoseLandmark.COUNT; id++) {
            float vis = 0f, pres = 0f;
            if (id < raw.size()) {
                NormalizedLandmark lm = raw.get(id);
                vis = lm.visibility().orElse(1.0f);
                pres = lm.presence().orElse(1.0f);
                landmarks.add(new Landmark(lm.x(), lm.y(), lm.z(), vis, pres));
            } else {
                landmarks.add(new Landmark(0f, 0f, 0f, 0f, 0f));
            }
            if (rawWorld != null && id < rawWorld.size()) {
                com.google.mediapipe.tasks.components.containers.Landmark w = rawWorld.get(id);
                world.add(new Landmark(w.x(), w.y(), w.z(), vis, pres));
            }
        }
        return new PoseFrame((int) (timeMs / 100), timeMs, landmarks,
                world.size() >= PoseLandmark.COUNT ? world : null);
    }

    @Override
    public void close() {
        try {
            landmarker.close();
        } catch (Exception ignored) {
        }
    }
}
