package com.taiwanet.kebbi.solo.app;

import android.content.Context;
import android.content.res.AssetFileDescriptor;

import com.taiwanet.kebbi.solo.CropTracker;
import com.taiwanet.kebbi.solo.Frame;
import com.taiwanet.kebbi.solo.PoseFrame;

import org.tensorflow.lite.DataType;
import org.tensorflow.lite.Interpreter;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;

/**
 * MoveNet Lightning（TFLite INT8）。在 Kebbi CPU 上實測 4 執行緒約 29 ms，比 BlazePose Lite 快一倍以上，
 * 有模型檔時優先使用。模型檔沒有放進 repo，取得方式見 solo/README.md。
 */
final class MoveNetEngine implements PoseEngine {

    static final String MODEL = "movenet_lightning_int8.tflite";
    private static final int SIZE = 192;

    private final Interpreter net;
    private final boolean floatInput;
    private final int[] argb = new int[SIZE * SIZE];
    private final ByteBuffer input;
    /** 同一塊緩衝區；用 Buffer 型別呼叫 rewind()，Android 9 的 ByteBuffer 沒有自己的版本。 */
    private final Buffer inputCursor;
    private final float[][][][] output = new float[1][1][PoseFrame.COUNT][3];
    private final int threads;
    private CropTracker crop;

    private MoveNetEngine(ByteBuffer model, int threads) {
        this.threads = threads;
        net = new Interpreter(model, new Interpreter.Options().setNumThreads(threads));
        floatInput = net.getInputTensor(0).dataType() == DataType.FLOAT32;
        input = ByteBuffer.allocateDirect(SIZE * SIZE * 3 * (floatInput ? 4 : 1)).order(ByteOrder.nativeOrder());
        inputCursor = input;
    }

    /** 先找 App 資料夾（adb push 進來的），再找 APK 內建的；都沒有就回傳 null。 */
    static MoveNetEngine open(Context context, int threads) {
        ByteBuffer model;
        try {
            File pushed = new File(context.getExternalFilesDir(null), MODEL);
            if (pushed.isFile()) {
                try (FileInputStream in = new FileInputStream(pushed)) {
                    model = in.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, pushed.length());
                }
            } else {
                try (AssetFileDescriptor fd = context.getAssets().openFd(MODEL);
                     FileInputStream in = new FileInputStream(fd.getFileDescriptor())) {
                    model = in.getChannel().map(FileChannel.MapMode.READ_ONLY, fd.getStartOffset(), fd.getLength());
                }
            }
        } catch (IOException e) {
            return null;
        }
        return new MoveNetEngine(model, threads);
    }

    @Override
    public String name() {
        return "MoveNet Lightning（" + threads + " 執行緒）";
    }

    @Override
    public PoseFrame detect(Frame frame, long tMs) {
        if (crop == null) {
            crop = new CropTracker(frame.width, frame.height);
        }
        float side = crop.side, x0 = crop.cx - side / 2f, y0 = crop.cy - side / 2f;
        frame.sample(crop.cx, crop.cy, side, SIZE, argb);
        inputCursor.rewind();
        for (int p : argb) {
            if (floatInput) {
                input.putFloat(p >> 16 & 255).putFloat(p >> 8 & 255).putFloat(p & 255);
            } else {
                input.put((byte) (p >> 16)).put((byte) (p >> 8)).put((byte) p);
            }
        }
        inputCursor.rewind();
        net.run(input, output);
        PoseFrame f = new PoseFrame(tMs);
        for (int k = 0; k < PoseFrame.COUNT; k++) {
            float[] o = output[0][0][k];        // y, x, score（0~1，相對裁切區）
            f.x[k] = x0 + o[1] * side;
            f.y[k] = y0 + o[0] * side;
            f.score[k] = o[2];
        }
        crop.update(f);
        return f;
    }

    @Override
    public PoseFrame detectStill(Frame frame) {
        crop = null;
        PoseFrame f = detect(frame, 0);
        crop = null;
        return f;
    }

    @Override
    public void close() {
        net.close();
    }
}
