package com.taiwanet.kebbi.solo.app;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 底盤實機量測：轉向的正負號、延遲、實際轉速，用 Kebbi 頭裡的陀螺儀量（量的時候頭不動）。
 * 前進後退各 0.1 m，距離要用捲尺量（加速度計積分不準）。
 *
 * <p>全程最多轉 20°、離原點 0.1 m，最後回到原位附近。結果寫進報告的 "recommend"，
 * 填到 {@link com.taiwanet.kebbi.solo.BaseSpec} 的預設值。
 */
final class BaseCalibration {

    /** {開始 ms, v, w}；最後一個是結束時間。 */
    private static final float[][] STEPS = {
            {0, 0f, 10f}, {2000, 0f, 0f}, {3500, 0f, -10f}, {5500, 0f, 0f},
            {7000, 0f, 20f}, {8000, 0f, 0f}, {9500, 0f, -20f}, {10500, 0f, 0f},
            {12000, 0.05f, 0f}, {14000, 0f, 0f}, {16000, -0.05f, 0f}, {18000, 0f, 0f}, {20000, 0f, 0f}};

    private final Context context;
    private final BaseDriver base;

    BaseCalibration(Context context, BaseDriver base) {
        this.context = context;
        this.base = base;
    }

    JSONObject run(AtomicBoolean cancel) throws InterruptedException, JSONException {
        SensorManager sm = context.getSystemService(SensorManager.class);
        Sensor gyro = sm == null ? null : sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        Sensor accel = sm == null ? null : sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        List<float[]> g = new ArrayList<>(), a = new ArrayList<>();
        HandlerThread thread = new HandlerThread("base-imu");
        thread.start();
        SensorEventListener l = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent e) {
                float t = (e.timestamp - start) / 1e6f;
                float[] row = {t, e.values[0], e.values[1], e.values[2]};
                synchronized (g) {
                    (e.sensor.getType() == Sensor.TYPE_GYROSCOPE ? g : a).add(row);
                }
            }

            @Override
            public void onAccuracyChanged(Sensor s, int accuracy) {
            }
        };
        JSONObject report = new JSONObject().put("mode", "base-test")
                .put("gyro", gyro != null).put("accelerometer", accel != null);
        JSONArray sent = new JSONArray();
        Handler h = new Handler(thread.getLooper());
        start = SystemClock.elapsedRealtimeNanos();
        if (gyro != null) {
            sm.registerListener(l, gyro, SensorManager.SENSOR_DELAY_FASTEST, h);
        }
        if (accel != null) {
            sm.registerListener(l, accel, SensorManager.SENSOR_DELAY_GAME, h);
        }
        try {
            Thread.sleep(1000);                     // 靜止 1 秒：量陀螺儀零點與重力方向
            t0 = elapsed();
            int i = 0;
            while (i < STEPS.length - 1 && !cancel.get() && base.tripped() == null) {
                float now = elapsed() - t0;
                while (i < STEPS.length - 1 && STEPS[i + 1][0] <= now) {
                    i++;
                }
                if (i >= STEPS.length - 1) {
                    break;
                }
                float[] got = base.drive(STEPS[i][1], STEPS[i][2]);
                sent.put(new JSONArray().put(Math.round(t0 + now)).put(got[0]).put(got[1]));
                Thread.sleep(100);
            }
            base.halt();
            Thread.sleep(800);
        } finally {
            if (sm != null) {
                sm.unregisterListener(l);
            }
            thread.quitSafely();
        }
        report.put("sent", sent).put("cancelled", cancel.get()).put("tripped", base.tripped());
        synchronized (g) {
            analyze(report, g, a, t0);
            report.put("gyroSamples", g.size());
        }
        report.put("forwardNote", "12–14 秒以 0.05 m/s 前進 2 秒（應走 0.10 m），16–18 秒倒退回來：請用捲尺量實際距離");
        return report;
    }

    private long start;
    /** 第一個指令的時間（從開始量測起算，ms）。 */
    private float t0 = 1000f;

    private float elapsed() {
        return (SystemClock.elapsedRealtimeNanos() - start) / 1e6f;
    }

    /** 找出垂直軸（靜止時重力方向）→ 每個轉向步驟的實際轉速、延遲、轉了幾度。 */
    private static void analyze(JSONObject r, List<float[]> g, List<float[]> a, float t0) throws JSONException {
        if (g.size() < 50 || a.isEmpty()) {
            r.put("analysis", "沒有陀螺儀或加速度計資料，只能目視：+10°/s 時 Kebbi 應該向自己的左邊轉");
            return;
        }
        float[] up = new float[3], bias = new float[3];
        int na = 0, ng = 0;
        for (float[] s : a) {
            if (s[0] < t0) {
                for (int k = 0; k < 3; k++) {
                    up[k] += s[k + 1];
                }
                na++;
            }
        }
        for (float[] s : g) {
            if (s[0] < t0) {
                for (int k = 0; k < 3; k++) {
                    bias[k] += s[k + 1];
                }
                ng++;
            }
        }
        float norm = 0f;
        for (int k = 0; k < 3; k++) {
            up[k] /= Math.max(1, na);
            bias[k] /= Math.max(1, ng);
            norm += up[k] * up[k];
        }
        norm = (float) Math.sqrt(norm);
        for (int k = 0; k < 3; k++) {
            up[k] /= norm;      // 加速度計靜止時量到的是「往上」的反作用力
        }
        // 繞垂直軸的角速度（°/s，正 = 從上面看逆時針 = 向左轉）
        int n = g.size();
        float[] t = new float[n], yaw = new float[n];
        for (int i = 0; i < n; i++) {
            float[] s = g.get(i);
            t[i] = s[0] - t0;
            float z = 0f;
            for (int k = 0; k < 3; k++) {
                z += (s[k + 1] - bias[k]) * up[k];
            }
            yaw[i] = (float) Math.toDegrees(z);
        }
        JSONArray steps = new JSONArray();
        float latencySum = 0f, ratioSum = 0f;
        int counted = 0, agree = 0, disagree = 0;
        for (int s = 0; s < 8; s++) {
            float w = STEPS[s][2];
            if (w == 0f) {
                continue;
            }
            float from = STEPS[s][0], to = STEPS[s + 1][0];
            float startT = Float.NaN, sum = 0f, angle = 0f;
            int steady = 0;
            for (int i = 1; i < n; i++) {
                if (t[i] < from || t[i] > to + 1200) {
                    continue;
                }
                angle += yaw[i] * (t[i] - t[i - 1]) / 1000f;
                if (Float.isNaN(startT) && Math.abs(yaw[i]) > 0.3f * Math.abs(w)) {
                    startT = t[i] - from;
                }
                if (t[i] > from + 0.5f * (to - from) && t[i] < to) {
                    sum += yaw[i];
                    steady++;
                }
            }
            float rate = steady == 0 ? Float.NaN : sum / steady;
            if (!Float.isNaN(rate) && Math.abs(rate) > 1f) {
                if (Math.signum(rate) == Math.signum(w)) {
                    agree++;
                } else {
                    disagree++;
                }
                ratioSum += Math.abs(rate / w);
                if (!Float.isNaN(startT)) {
                    latencySum += startT;
                    counted++;
                }
            }
            steps.put(new JSONObject().put("commandDegPerS", w).put("measuredDegPerS", round(rate))
                    .put("startMs", round(startT)).put("turnedDeg", round(angle))
                    .put("expectedDeg", w * (to - from) / 1000f));
        }
        r.put("up", new JSONArray().put(round(up[0])).put(round(up[1])).put(round(up[2]))).put("turns", steps);
        JSONObject rec = new JSONObject();
        if (agree + disagree > 0) {
            rec.put("angularSign", agree >= disagree ? 1 : -1);
            rec.put("angularRateRatio", round(ratioSum / (agree + disagree)));
        }
        if (counted > 0) {
            rec.put("latencyMs", Math.round(latencySum / counted));
        }
        r.put("recommend", rec);
    }

    private static Object round(float v) {
        return Float.isNaN(v) ? JSONObject.NULL : (Object) (Math.round(v * 100) / 100.0);
    }
}
