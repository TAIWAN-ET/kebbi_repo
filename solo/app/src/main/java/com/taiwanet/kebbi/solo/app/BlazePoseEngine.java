package com.taiwanet.kebbi.solo.app;

import android.content.Context;
import android.graphics.Bitmap;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker;
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarkerResult;
import com.taiwanet.kebbi.solo.Frame;
import com.taiwanet.kebbi.solo.PoseFrame;

import java.util.List;

/** MediaPipe Pose Lite：隨 APK 附上，沒有 MoveNet 模型檔時使用。Kebbi 上實測約 52 ms，追丟時再加偵測器 71 ms。 */
final class BlazePoseEngine implements PoseEngine {

    private static final String MODEL = "pose_landmarker_lite.task";
    private static final int SIZE = 320;
    /** BlazePose 33 點中對應 COCO 17 點的編號。 */
    private static final int[] TO_COCO = {0, 2, 5, 7, 8, 11, 12, 13, 14, 15, 16, 23, 24, 25, 26, 27, 28};

    private final Context context;
    /** 連續影像與單張照片要用不同的模式開啟，第一次用到才載入。 */
    private PoseLandmarker video, still;
    private final int[] argb = new int[SIZE * SIZE];
    private final Bitmap bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888);
    private long lastMs = -1;

    BlazePoseEngine(Context context) {
        this.context = context;
    }

    private PoseLandmarker open(RunningMode mode) {
        return PoseLandmarker.createFromOptions(context, PoseLandmarker.PoseLandmarkerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
                .setRunningMode(mode)
                .setNumPoses(1)
                .build());
    }

    @Override
    public String name() {
        return "MediaPipe Pose Lite";
    }

    @Override
    public PoseFrame detect(Frame frame, long tMs) {
        video = video == null ? open(RunningMode.VIDEO) : video;
        lastMs = Math.max(lastMs + 1, tMs);
        return convert(video.detectForVideo(input(frame), lastMs), frame, tMs);
    }

    @Override
    public PoseFrame detectStill(Frame frame) {
        still = still == null ? open(RunningMode.IMAGE) : still;
        return convert(still.detect(input(frame)), frame, 0);
    }

    private MPImage input(Frame frame) {
        frame.sample(frame.width / 2f, frame.height / 2f, Math.max(frame.width, frame.height), SIZE, argb);
        bitmap.setPixels(argb, 0, SIZE, 0, 0, SIZE, SIZE);
        return new BitmapImageBuilder(bitmap).build();
    }

    private static PoseFrame convert(PoseLandmarkerResult r, Frame frame, long tMs) {
        float side = Math.max(frame.width, frame.height);
        PoseFrame f = new PoseFrame(tMs);
        if (r.landmarks().isEmpty()) {
            return f;
        }
        List<NormalizedLandmark> p = r.landmarks().get(0);
        for (int k = 0; k < PoseFrame.COUNT; k++) {
            NormalizedLandmark q = p.get(TO_COCO[k]);
            f.x[k] = frame.width / 2f + (q.x() - 0.5f) * side;
            f.y[k] = frame.height / 2f + (q.y() - 0.5f) * side;
            // BlazePose 會猜畫面外的點在哪，不可信；×0.5 讓 visibility 0.5 對上 PoseCleaner 的門檻 0.25
            boolean inside = f.x[k] >= 0 && f.y[k] >= 0 && f.x[k] <= frame.width && f.y[k] <= frame.height;
            f.score[k] = inside ? q.visibility().orElse(1f) * 0.5f : 0f;
        }
        return f;
    }

    @Override
    public void close() {
        for (PoseLandmarker n : new PoseLandmarker[]{video, still}) {
            if (n != null) {
                n.close();
            }
        }
    }
}
