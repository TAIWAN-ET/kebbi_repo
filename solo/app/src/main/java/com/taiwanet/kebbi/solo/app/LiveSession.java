package com.taiwanet.kebbi.solo.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import com.taiwanet.kebbi.solo.FaceTrack;
import com.taiwanet.kebbi.solo.Library;
import com.taiwanet.kebbi.solo.LivePlanner;
import com.taiwanet.kebbi.solo.PoseFrame;
import com.taiwanet.kebbi.solo.Timeline;
import com.taiwanet.kebbi.solo.YuvFrame;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** 互動模式：相機 → 姿態 → 馬達，永遠只處理最新一幀。 */
final class LiveSession {

    private static final int WIDTH = 640, HEIGHT = 480, FACE_EVERY = 5;

    interface Status {
        void onStatus(double fps, double poseMs, double ageMs, boolean seen);
    }

    private final Context context;
    private final Library lib;
    private final KebbiDriver driver;
    private final AtomicReference<String> error = new AtomicReference<>();

    LiveSession(Context context, Library lib, KebbiDriver driver) {
        this.context = context;
        this.lib = lib;
        this.driver = driver;
    }

    /**
     * 執行到 cancel 為止。呼叫前機器人要在休息姿勢，且已有相機權限。
     *
     * @param displayDeg 螢幕旋轉角度 @param extraDeg 使用者另外指定的相機旋轉
     */
    @SuppressLint("MissingPermission")
    JSONObject run(PoseEngine engine, int displayDeg, int extraDeg, AtomicBoolean cancel, Status status)
            throws CameraAccessException, IOException, InterruptedException, JSONException {
        CameraManager manager = context.getSystemService(CameraManager.class);
        String id = pick(manager);
        CameraCharacteristics info = manager.getCameraCharacteristics(id);
        Integer sensor = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
        Integer facing = info.get(CameraCharacteristics.LENS_FACING);
        Integer source = info.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
        int base = sensor == null ? 0 : sensor;
        boolean back = facing != null && facing == CameraCharacteristics.LENS_FACING_BACK;
        int rotation = base + (back ? -displayDeg : displayDeg) + extraDeg;
        boolean realtime = source != null && source == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;

        HandlerThread thread = new HandlerThread("camera");
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        ImageReader reader = ImageReader.newInstance(WIDTH, HEIGHT, ImageFormat.YUV_420_888, 3);
        Semaphore arrived = new Semaphore(0);
        reader.setOnImageAvailableListener(r -> arrived.release(), handler);
        AtomicReference<CameraDevice> device = new AtomicReference<>();
        ExecutorService faceThread = Executors.newSingleThreadExecutor();
        AtomicBoolean faceBusy = new AtomicBoolean();
        FaceTrack.Switcher switcher = new FaceTrack.Switcher();
        LivePlanner planner = new LivePlanner(lib);
        Samples pose = new Samples(), age = new Samples(), decide = new Samples(), total = new Samples();
        long start = System.nanoTime(), lastStatus = 0;
        int frames = 0, seen = 0, commands = 0;
        FaceEngine faceEngine = new FaceEngine(context);
        try {
            manager.openCamera(id, opened(device, reader, handler), handler);
            while (!cancel.get()) {
                if (error.get() != null) {
                    throw new IOException(error.get());
                }
                if (!arrived.tryAcquire(200, TimeUnit.MILLISECONDS)) {
                    if (frames == 0 && System.nanoTime() - start > 8_000_000_000L) {
                        throw new IOException("相機沒有送出畫面，可能被其他 App 佔用");
                    }
                    continue;
                }
                arrived.drainPermits();
                Image image = reader.acquireLatestImage();
                if (image == null) {
                    continue;
                }
                PoseFrame p;
                double ageMs;
                try {
                    long clock = realtime ? SystemClock.elapsedRealtimeNanos() : System.nanoTime();
                    ageMs = (clock - image.getTimestamp()) / 1e6;
                    if (ageMs < 0 || ageMs > 500) {
                        ageMs = 50;         // 相機的時間戳不可信時用估計值
                    }
                    long taken = Math.round((System.nanoTime() - start) / 1e6 - ageMs);
                    YuvFrame frame = Media.wrap(image, rotation);
                    long t0 = System.nanoTime();
                    p = engine.detect(frame, taken);
                    pose.since(t0);
                    if (frames % FACE_EVERY == 0 && faceBusy.compareAndSet(false, true)) {
                        int[] crop = FaceEngine.crop(frame, p);
                        faceThread.execute(() -> {
                            try {
                                String f = switcher.next(new FaceTrack.Sample(taken, faceEngine.detect(crop)));
                                if (f != null) {
                                    driver.face(f);
                                }
                            } finally {
                                faceBusy.set(false);
                            }
                        });
                    }
                } finally {
                    image.close();
                }
                long now = Math.round((System.nanoTime() - start) / 1e6);
                long t1 = System.nanoTime();
                java.util.List<Timeline.Cmd> cmds = planner.next(p, now);
                decide.since(t1);
                for (Timeline.Cmd c : cmds) {
                    driver.motor(c.motor, c.deg, c.speed);
                }
                double done = (System.nanoTime() - start) / 1e6 - p.tMs;
                age.add(ageMs);
                total.add(done);
                commands += cmds.size();
                frames++;
                boolean visible = p.score[PoseFrame.L_SHOULDER] > 0.25f || p.score[PoseFrame.R_SHOULDER] > 0.25f;
                seen += visible ? 1 : 0;
                if (now - lastStatus > 500) {
                    lastStatus = now;
                    status.onStatus(frames * 1000.0 / now, pose.quantile(0.5), done, visible);
                }
            }
        } finally {
            driver.hold();
            // 相機還在開啟中就按停止：等它開好再關，否則相機會一直被佔住
            for (int i = 0; i < 20 && device.get() == null && error.get() == null; i++) {
                Thread.sleep(100);
            }
            CameraDevice d = device.getAndSet(null);
            if (d != null) {
                d.close();
            }
            thread.quitSafely();
            thread.join(1000);
            reader.close();
            faceThread.shutdown();
            faceThread.awaitTermination(2, TimeUnit.SECONDS);
            faceEngine.close();
        }
        double seconds = (System.nanoTime() - start) / 1e9;
        return new JSONObject().put("engine", engine.name()).put("frames", frames).put("seen", seen)
                .put("fps", Math.round(frames / seconds * 10) / 10.0).put("commands", commands)
                .put("cameraAgeMs", age.json()).put("poseMs", pose.json()).put("decideMs", decide.json())
                .put("captureToCommandMs", total.json());
    }

    /** 優先用面向使用者的鏡頭。 */
    private static String pick(CameraManager m) throws CameraAccessException, IOException {
        String[] ids = m.getCameraIdList();
        if (ids.length == 0) {
            throw new IOException("找不到相機");
        }
        for (String id : ids) {
            Integer f = m.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
            if (f != null && f == CameraCharacteristics.LENS_FACING_FRONT) {
                return id;
            }
        }
        return ids[0];
    }

    private CameraDevice.StateCallback opened(AtomicReference<CameraDevice> device, ImageReader reader, Handler handler) {
        return new CameraDevice.StateCallback() {
            @Override
            public void onOpened(CameraDevice camera) {
                device.set(camera);
                try {
                    CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                    b.addTarget(reader.getSurface());
                    camera.createCaptureSession(Collections.singletonList(reader.getSurface()),
                            new CameraCaptureSession.StateCallback() {
                                @Override
                                public void onConfigured(CameraCaptureSession session) {
                                    try {
                                        session.setRepeatingRequest(b.build(), null, handler);
                                    } catch (CameraAccessException | IllegalStateException e) {
                                        error.set("相機啟動失敗：" + e.getMessage());
                                    }
                                }

                                @Override
                                public void onConfigureFailed(CameraCaptureSession session) {
                                    error.set("相機不支援 " + WIDTH + "×" + HEIGHT);
                                }
                            }, handler);
                } catch (CameraAccessException | IllegalStateException e) {
                    error.set("相機啟動失敗：" + e.getMessage());
                }
            }

            @Override
            public void onDisconnected(CameraDevice camera) {
                camera.close();
                error.set("相機被其他 App 拿走了");
            }

            @Override
            public void onError(CameraDevice camera, int code) {
                camera.close();
                error.set("相機錯誤 " + code);
            }
        };
    }
}
