package com.taiwanet.kebbi.solo.app;

import android.content.Context;
import android.graphics.Bitmap;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.tasks.components.containers.Category;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker;
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult;
import com.taiwanet.kebbi.solo.FaceTrack;
import com.taiwanet.kebbi.solo.Frame;
import com.taiwanet.kebbi.solo.PoseCleaner;
import com.taiwanet.kebbi.solo.PoseFrame;

import java.io.Closeable;
import java.util.HashMap;
import java.util.Map;

/**
 * 表情辨識。用人體關鍵點直接裁出臉，遠處的小臉也有足夠解析度。
 *
 * <p>{@link #crop} 必須在畫面還有效時呼叫；{@link #detect} 可以在另一條執行緒慢慢算。
 */
final class FaceEngine implements Closeable {

    private static final String MODEL = "face_landmarker.task";
    private static final int SIZE = 256;

    private final FaceLandmarker net;
    private final Bitmap bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888);

    FaceEngine(Context context) {
        net = FaceLandmarker.createFromOptions(context, FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL).build())
                .setRunningMode(RunningMode.IMAGE)
                .setNumFaces(1)
                .setOutputFaceBlendshapes(true)
                .build());
    }

    static int[] crop(Frame frame, PoseFrame p) {
        float cx = frame.width / 2f, cy = frame.height / 2f, side = Math.max(frame.width, frame.height);
        if (p.score[PoseFrame.NOSE] > PoseCleaner.MIN_SCORE) {      // 沒看到鼻子（例如臉部特寫）就找整張畫面
            cx = p.x[PoseFrame.NOSE];
            cy = p.y[PoseFrame.NOSE];
            side = Math.max(64f, Math.max(2.4f * width(p, PoseFrame.L_EAR, PoseFrame.R_EAR),
                    1.1f * width(p, PoseFrame.L_SHOULDER, PoseFrame.R_SHOULDER)));
        }
        int[] argb = new int[SIZE * SIZE];
        frame.sample(cx, cy, side, SIZE, argb);
        return argb;
    }

    private static float width(PoseFrame p, int a, int b) {
        return Math.min(p.score[a], p.score[b]) > PoseCleaner.MIN_SCORE ? Math.abs(p.x[a] - p.x[b]) : 0f;
    }

    /** 一張臉：五種表情分數（順序同 {@link FaceTrack#NAMES}）與原始 blendshape。 */
    static final class Face {
        final float[] scores;
        final Map<String, Float> blendshapes;

        Face(Map<String, Float> blendshapes) {
            this.blendshapes = blendshapes;
            scores = FaceTrack.scores(blendshapes);
        }
    }

    /** @return 沒看到臉回傳 null */
    Face detect(int[] argb) {
        bitmap.setPixels(argb, 0, SIZE, 0, 0, SIZE, SIZE);
        FaceLandmarkerResult r = net.detect(new BitmapImageBuilder(bitmap).build());
        if (!r.faceBlendshapes().isPresent() || r.faceBlendshapes().get().isEmpty()) {
            return null;
        }
        Map<String, Float> b = new HashMap<>();
        for (Category c : r.faceBlendshapes().get().get(0)) {
            b.put(c.categoryName(), c.score());
        }
        return new Face(b);
    }

    @Override
    public void close() {
        net.close();
    }
}
