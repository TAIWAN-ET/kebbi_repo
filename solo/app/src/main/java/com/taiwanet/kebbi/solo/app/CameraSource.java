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

import com.taiwanet.kebbi.solo.Frame;

import java.io.Closeable;
import java.io.IOException;
import java.util.Collections;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** 用 Camera2 直接拿鏡頭畫面，永遠只給最新一幀；處理不完的舊畫面自動丟掉。 */
final class CameraSource implements Closeable {

    private static final int WIDTH = 640, HEIGHT = 480;
    private static final long FIRST_FRAME_TIMEOUT_NS = 8_000_000_000L;

    /** 一幀畫面；用完要 close，否則相機會停。 */
    static final class Shot implements Closeable {
        private final Image image;
        final Frame frame;
        /** 從拍到到取得這一幀過了多久。 */
        final double ageMs;
        /** 拍到的時間，{@link SystemClock#elapsedRealtimeNanos} 的時鐘。 */
        final long takenNano;

        private Shot(Image image, int rotation, double ageMs) {
            this.image = image;
            this.ageMs = ageMs;
            frame = Media.wrap(image, rotation);
            takenNano = SystemClock.elapsedRealtimeNanos() - (long) (ageMs * 1e6);
        }

        @Override
        public void close() {
            image.close();
        }
    }

    private final HandlerThread thread = new HandlerThread("camera");
    private final Handler handler;
    private final ImageReader reader = ImageReader.newInstance(WIDTH, HEIGHT, ImageFormat.YUV_420_888, 3);
    private final Semaphore arrived = new Semaphore(0);
    private final AtomicReference<CameraDevice> device = new AtomicReference<>();
    private final AtomicReference<String> error = new AtomicReference<>();
    private final int rotation;
    private final boolean realtime;
    private final long opened = System.nanoTime();
    private boolean started;

    /** 需要先取得相機權限。 @param displayDeg 螢幕旋轉角度 @param extraDeg 使用者另外指定的旋轉 */
    @SuppressLint("MissingPermission")
    CameraSource(Context context, int displayDeg, int extraDeg) throws CameraAccessException, IOException {
        CameraManager manager = context.getSystemService(CameraManager.class);
        String id = pick(manager);
        CameraCharacteristics info = manager.getCameraCharacteristics(id);
        Integer sensor = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
        Integer facing = info.get(CameraCharacteristics.LENS_FACING);
        Integer source = info.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
        boolean back = facing != null && facing == CameraCharacteristics.LENS_FACING_BACK;
        rotation = (sensor == null ? 0 : sensor) + (back ? -displayDeg : displayDeg) + extraDeg;
        realtime = source != null && source == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;
        thread.start();
        handler = new Handler(thread.getLooper());
        reader.setOnImageAvailableListener(r -> arrived.release(), handler);
        try {
            manager.openCamera(id, new Opened(), handler);
        } catch (CameraAccessException | RuntimeException e) {
            thread.quitSafely();
            reader.close();
            throw e;
        }
    }

    /** 等最新一幀，最多 200 ms；還沒有新畫面回傳 null。相機出錯時丟例外。 */
    Shot next() throws IOException, InterruptedException {
        if (error.get() != null) {
            throw new IOException(error.get());
        }
        if (!arrived.tryAcquire(200, TimeUnit.MILLISECONDS)) {
            if (!started && System.nanoTime() - opened > FIRST_FRAME_TIMEOUT_NS) {
                throw new IOException("相機沒有送出畫面，可能被其他 App 佔用");
            }
            return null;
        }
        arrived.drainPermits();
        Image image = reader.acquireLatestImage();
        if (image == null) {
            return null;
        }
        started = true;
        long clock = realtime ? SystemClock.elapsedRealtimeNanos() : System.nanoTime();
        double age = (clock - image.getTimestamp()) / 1e6;
        return new Shot(image, rotation, age < 0 || age > 500 ? 50 : age);      // 時間戳不可信時用估計值
    }

    @Override
    public void close() {
        try {
            // 還在開啟中就停止：等它開好再關，否則相機會一直被佔住
            for (int i = 0; i < 20 && device.get() == null && error.get() == null; i++) {
                Thread.sleep(100);
            }
            CameraDevice d = device.getAndSet(null);
            if (d != null) {
                d.close();
            }
            thread.quitSafely();
            thread.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        reader.close();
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

    private final class Opened extends CameraDevice.StateCallback {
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
    }
}
