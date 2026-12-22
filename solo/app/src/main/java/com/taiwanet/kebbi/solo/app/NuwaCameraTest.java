package com.taiwanet.kebbi.solo.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.nuwarobotics.service.camera.common.Constants;
import com.nuwarobotics.service.camera.sdk.CameraSDK;
import com.nuwarobotics.service.camera.sdk.OutputData;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 女媧 Camera SDK 的對照測試：它回什麼、多快、和我們自己開相機能不能並存。
 * SDK 由系統的相機服務開鏡頭並做辨識，只回文字結果，不給畫面，也沒有人體骨架。
 */
final class NuwaCameraTest {

    private static final int DEFAULT_MODULES = Constants.FACE_DETECTION | Constants.FACE_TRACK;
    private static final long CONNECT_TIMEOUT_MS = 8000;

    interface Status {
        void line(String text);
    }

    private NuwaCameraTest() {
    }

    /**
     * @param recognition 是否也開認人（會回傳家庭成員的名字、年齡、性別）
     * @param together    跑到一半時也用 Camera2 開鏡頭，看誰會被踢掉；需要相機權限
     */
    static JSONObject run(Context context, TestRun run, int seconds, boolean recognition, boolean together,
                          AtomicBoolean cancel, Status status) throws IOException, InterruptedException, JSONException {
        int modules = DEFAULT_MODULES | (recognition ? Constants.FACE_RECOGNITION : 0);
        Map<Integer, Integer> counts = new TreeMap<>();
        Samples process = new Samples();
        boolean[] connected = {false};
        long[] last = {0};
        Handler main = new Handler(Looper.getMainLooper());
        CameraSDK[] sdk = {null};
        String name = context.getPackageName();
        CameraSDK.CameraSDKCallback callback = new CameraSDK.CameraSDKCallback() {
            @Override
            public void onConnected(boolean ok) {
                synchronized (counts) {
                    connected[0] = ok;
                }
                event(run, "connected", "ok", ok);
            }

            @Override
            public void onOutput(Map<Integer, OutputData> map) {
                synchronized (counts) {
                    last[0] = System.nanoTime();
                    for (Map.Entry<Integer, OutputData> e : map.entrySet()) {
                        Integer n = counts.get(e.getKey());
                        counts.put(e.getKey(), n == null ? 1 : n + 1);
                        process.add(e.getValue().processTime);
                        try {
                            run.event("nuwa", new JSONObject().put("module", moduleName(e.getKey()))
                                    .put("processMs", e.getValue().processTime).put("data", e.getValue().data));
                        } catch (JSONException x) {
                            throw new IllegalStateException(x);
                        }
                    }
                }
            }

            @Override
            public void onPictureTaken(String path) {
            }
        };
        JSONObject out = new JSONObject();
        main.post(() -> {
            sdk[0] = new CameraSDK(context);
            sdk[0].register(callback, modules, name);
        });
        try {
            long start = System.nanoTime();
            while (!cancel.get() && !read(counts, connected) && ms(start) < CONNECT_TIMEOUT_MS) {
                Thread.sleep(50);
            }
            if (cancel.get()) {
                return out;
            }
            if (!read(counts, connected)) {
                throw new IOException("連不上女媧相機服務（com.nuwarobotics.service.camera）");
            }
            out.put("connectMs", ms(start));
            start = System.nanoTime();
            while (!cancel.get() && ms(start) < seconds * 1000L) {
                Thread.sleep(200);
                synchronized (counts) {
                    status.line("女媧相機 " + ms(start) / 1000 + " 秒，收到：" + named(counts));
                }
            }
            synchronized (counts) {
                out.put("outputs", new JSONObject(named(counts))).put("seconds", ms(start) / 1000.0)
                        .put("processMs", process.json());
            }
            if (together && !cancel.get()) {
                out.put("together", together(context, counts, last));
            }
        } finally {
            main.post(() -> {
                if (sdk[0] != null) {
                    sdk[0].unregister(name);
                }
            });
        }
        return out;
    }

    /** 女媧相機還在用時，自己也開鏡頭 5 秒。 */
    private static JSONObject together(Context context, Map<Integer, Integer> counts, long[] last)
            throws JSONException, InterruptedException {
        JSONObject out = new JSONObject();
        int frames = 0;
        long start = System.nanoTime();
        try (CameraSource camera = new CameraSource(context, 0, 0)) {
            while (ms(start) < 5000) {
                try (CameraSource.Shot s = camera.next()) {
                    frames += s == null ? 0 : 1;
                }
            }
        } catch (android.hardware.camera2.CameraAccessException | IOException | RuntimeException e) {
            out.put("ourError", String.valueOf(e.getMessage()));
        }
        long end = System.nanoTime();
        synchronized (counts) {
            // 我們開鏡頭的後半段，女媧還有沒有繼續送結果
            out.put("nuwaStillRunning", last[0] > end - (end - start) / 2);
        }
        return out.put("ourFrames", frames);
    }

    private static long ms(long since) {
        return (System.nanoTime() - since) / 1_000_000;
    }

    private static boolean read(Object lock, boolean[] v) {
        synchronized (lock) {
            return v[0];
        }
    }

    private static Map<String, Integer> named(Map<Integer, Integer> counts) {
        Map<String, Integer> out = new TreeMap<>();
        for (Map.Entry<Integer, Integer> e : counts.entrySet()) {
            out.put(moduleName(e.getKey()), e.getValue());
        }
        return out;
    }

    private static String moduleName(int id) {
        return id == Constants.FACE_DETECTION ? "faceDetection" : id == Constants.FACE_RECOGNITION ? "faceRecognition"
                : id == Constants.FACE_TRACK ? "faceTrack" : "module" + id;
    }

    private static void event(TestRun run, String type, String key, Object value) {
        try {
            run.event(type, new JSONObject().put(key, value));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }
}
