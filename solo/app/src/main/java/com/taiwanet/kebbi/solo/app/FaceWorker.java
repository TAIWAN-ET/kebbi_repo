package com.taiwanet.kebbi.solo.app;

import android.content.Context;

import com.taiwanet.kebbi.solo.Frame;
import com.taiwanet.kebbi.solo.PoseFrame;

import java.io.Closeable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 即時模式的表情辨識：在另一條執行緒算，還沒算完時送來的畫面直接略過，不拖慢姿態。 */
final class FaceWorker implements Closeable {

    interface Result {
        /** 在表情執行緒呼叫。 @param face null = 沒看到臉 @param tag {@link #offer} 給的標記 */
        void onFace(FaceEngine.Face face, long tag, double inferMs);
    }

    private final ExecutorService thread = Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy = new AtomicBoolean();
    private final FaceEngine engine;
    private final Result result;

    FaceWorker(Context context, Result result) {
        this.engine = new FaceEngine(context);
        this.result = result;
    }

    /** frame 只在這次呼叫中使用。 */
    void offer(Frame frame, PoseFrame pose, long tag) {
        if (!busy.compareAndSet(false, true)) {
            return;
        }
        int[] crop = FaceEngine.crop(frame, pose);
        thread.execute(() -> {
            try {
                long t0 = System.nanoTime();
                FaceEngine.Face f = engine.detect(crop);
                result.onFace(f, tag, (System.nanoTime() - t0) / 1e6);
            } finally {
                busy.set(false);
            }
        });
    }

    @Override
    public void close() {
        thread.shutdown();
        try {
            thread.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        engine.close();
    }
}
