package com.example.myapplication.ondevice.android;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.TextView;
import android.widget.VideoView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.example.myapplication.R;
import com.example.myapplication.analysis.PoseAnalyzer;
import com.example.myapplication.camera.CameraController;
import com.example.myapplication.model.DanceScript;
import com.example.myapplication.model.PoseFeature;
import com.example.myapplication.model.PoseFrame;
import com.example.myapplication.model.RobotCommand;
import com.example.myapplication.ondevice.BpmEstimator;
import com.example.myapplication.ondevice.DanceTimelinePlanner;
import com.example.myapplication.ondevice.KebbiHardware;
import com.example.myapplication.ondevice.KeyPoseLibrary;
import com.example.myapplication.ondevice.LatencyStats;
import com.example.myapplication.ondevice.LiveCommandPlanner;
import com.example.myapplication.ondevice.ModeConfig;
import com.example.myapplication.ondevice.MotionMatcher;
import com.example.myapplication.ondevice.OnDevicePipeline;
import com.example.myapplication.robot.DanceScriptPlayer;
import com.example.myapplication.robot.RobotController;

import java.io.File;
import java.io.FileWriter;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 單機模式：一個 APK、全部在 Kebbi 的 CPU 上跑，不需要電腦（規格書 v0.6 的目標流程，部署改為機上）。
 *
 * <pre>
 * 舞蹈模式：選影片 → [機上] 抽幀 + MediaPipe Pose Lite → PoseFeature（快取）
 *          → 音軌 BPM → 攔截 / 動作庫配對 → 依實測馬達模型排時間（必要時放慢）
 *          → DanceScriptPlayer 播放，同時以同一時間零點播放影片（放慢同倍率）
 * 互動模式：前鏡頭 → 每 150 ms 取最新一幀 → Pose Lite → 攔截 → 預測（補償推論＋起動延遲）
 *          → 剪枝後的動作庫配對 → 立刻送馬達
 * 效能量測：在 Kebbi 上量解碼 / 推論 / 配對耗時，寫 ondevice_bench.json（實機可行性的依據）
 * </pre>
 *
 * 狀態機（規格 6.5）：待機 → 分析中 → 舞蹈播放 → 待機；待機 ↔ 互動；待機 → 量測 → 待機。
 * 任何時候按「停止」：停在原地（emergencyStop），不歸位。
 */
public class OnDeviceActivity extends AppCompatActivity {

    private static final String TAG = "OnDevice";
    private static final int CAMERA_PERMISSION = 31;
    private static final long[] INTERVALS = {125, 150, 200, 250};
    /** 舞蹈模式「馬達跟不上」的段數比例上限，超過就再放慢（直到 minRate）。 */
    private static final float MAX_LATE_FRACTION = 0.15f;

    private enum State { IDLE, ANALYZING, DANCING, INTERACTIVE, BENCH }

    private volatile State state = State.IDLE;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile boolean cancel;

    private RobotController robot;
    private DanceScriptPlayer player;
    private volatile KeyPoseLibrary library;
    private Uri videoUri;
    private long intervalMs = 200;

    private TextView statusView, logView;
    private VideoView videoView;
    private TextureView cameraView;
    private CheckBox mirrorBox, gpuBox;
    private Button intervalButton;
    private MediaPlayer mediaPlayer;
    private ActivityResultLauncher<String[]> pickVideo;

    // 互動模式
    private CameraController camera;
    private PoseEngine liveEngine;
    private OnDevicePipeline livePipeline;
    private LiveCommandPlanner livePlanner;
    private final LatencyStats loopMs = new LatencyStats();
    private long lastStatsUiMs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_on_device);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        statusView = findViewById(R.id.odStatus);
        logView = findViewById(R.id.odLog);
        videoView = findViewById(R.id.danceVideo);
        cameraView = findViewById(R.id.cameraPreview);
        mirrorBox = findViewById(R.id.odMirror);
        gpuBox = findViewById(R.id.odGpu);
        intervalButton = findViewById(R.id.odInterval);

        robot = RobotController.acquireShared(this);
        player = new DanceScriptPlayer(robot::sendMotorCommand);

        pickVideo = registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
            if (uri == null) {
                return;
            }
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
                // 不是每個檔案提供者都給持久權限；這次執行期間仍可讀
            }
            videoUri = uri;
            showVideoPane();
            videoView.setVideoURI(uri);
            videoView.seekTo(1);
            log("已選影片：" + uri.getLastPathSegment());
        });

        findViewById(R.id.odPickVideo).setOnClickListener(v -> {
            if (state == State.IDLE) {
                pickVideo.launch(new String[]{"video/*"});
            }
        });
        findViewById(R.id.odDance).setOnClickListener(v -> startDance());
        findViewById(R.id.odInteractive).setOnClickListener(v -> toggleInteractive());
        findViewById(R.id.odBench).setOnClickListener(v -> startBench());
        findViewById(R.id.odStop).setOnClickListener(v -> stopAll(true));
        findViewById(R.id.odHome).setOnClickListener(v -> {
            if (state != State.IDLE) {
                log("播放/互動中不能歸位，先按停止");
                return;
            }
            worker.execute(() -> robot.home(msg -> log(msg)));
        });
        intervalButton.setOnClickListener(v -> {
            int i = 0;
            while (i < INTERVALS.length && INTERVALS[i] != intervalMs) {
                i++;
            }
            intervalMs = INTERVALS[(i + 1) % INTERVALS.length];
            intervalButton.setText("抽幀 " + intervalMs + "ms");
        });

        setStatus("建立動作庫…");
        worker.execute(() -> {
            long t0 = System.nanoTime();
            KeyPoseLibrary lib = KeyPoseLibrary.buildDefault();
            double ms = (System.nanoTime() - t0) / 1e6;
            library = lib;
            log(String.format(Locale.US, "%s，建庫 %.1f ms", lib.describe(), ms));
            setStatus("單機模式：待機" + (robot.isReady() ? "" : "（機器人 SDK 尚未就緒）"));
        });
    }

    // ==================================================================
    // 舞蹈模式
    // ==================================================================

    private void startDance() {
        if (state != State.IDLE) {
            log("忙碌中（" + state + "），先按停止");
            return;
        }
        if (videoUri == null) {
            log("先選影片");
            return;
        }
        if (library == null) {
            log("動作庫還在建立");
            return;
        }
        state = State.ANALYZING;
        cancel = false;
        final ModeConfig cfg = ModeConfig.dance();
        cfg.frameIntervalMs = intervalMs;
        final boolean gpu = gpuBox.isChecked();
        final Uri uri = videoUri;
        showVideoPane();
        log("== 舞蹈模式 == " + cfg.describe());
        for (String s : cfg.sacrificed()) {
            log("  犧牲：" + s);
        }
        worker.execute(() -> {
            try {
                // Step1：機上姿態分析（有快取就直接讀）
                VideoPoseExtractor.Result pose = new VideoPoseExtractor(this).extract(uri, cfg.frameIntervalMs,
                        cfg.inputMaxSide, gpu, 0, (done, total, latest) -> {
                            setStatus(String.format(Locale.US, "分析中 %.1f / %.1f s", done / 1000f, total / 1000f));
                            return !cancel;
                        });
                if (pose == null || cancel) {
                    finishState("分析已取消");
                    return;
                }
                if (pose.fromCache) {
                    log("姿態：讀取快取（" + pose.features.size() + " 點）");
                } else {
                    log(String.format(Locale.US, "姿態：%d 點，偵測到 %d，%s；耗時 %.1f s = 片長 × %.2f",
                            pose.features.size(), pose.detected, pose.delegate, pose.wallMs / 1000f,
                            pose.realtimeFactor()));
                    log("  解碼 " + pose.decodeMs.summary("ms"));
                    log("  前處理 " + pose.prepMs.summary("ms"));
                    log("  推論 " + pose.inferMs.summary("ms"));
                }

                // Step2：BPM（音軌優先，沒有就用動作能量）
                long a0 = System.nanoTime();
                float[] env = AudioEnvelopeExtractor.extract(this, uri, pose.durationMs);
                BpmEstimator.Result bpm = env != null
                        ? BpmEstimator.estimate(env, AudioEnvelopeExtractor.RATE_HZ, "audio")
                        : BpmEstimator.estimate(OnDevicePipeline.motionEnergy(pose.features),
                        1000f / cfg.frameIntervalMs, "motion");
                float bpmRate = BpmEstimator.rateForTarget(bpm.bpm, cfg.targetMaxBpm, cfg.minRate);
                log(String.format(Locale.US, "BPM %.1f（%s，信心 %.2f，%.0f ms）→ BPM 倍率 %.2f",
                        bpm.bpm, bpm.source, bpm.confidence, (System.nanoTime() - a0) / 1e6, bpmRate));

                // Step3：攔截 + 配對
                OnDevicePipeline pipe = new OnDevicePipeline(cfg, library);
                List<DanceTimelinePlanner.Frame> frames = pipe.analyzeDance(pose.features, pose.timesMs);
                log(String.format(Locale.US, "配對 %d 點：決策 %s；攔截 %d（恢復 %d），無把握 %d",
                        frames.size(), pipe.decisionMs.summary("ms"), pipe.gate.rejectedCount,
                        pipe.gate.recoveredCount, pipe.fallbackCount));

                // Step4：依實測馬達模型排時間，跟不上就再放慢
                float rate = Build.VERSION.SDK_INT >= 23 ? bpmRate : 1f;
                float minRate = Build.VERSION.SDK_INT >= 23 ? cfg.minRate : 1f;
                DanceTimelinePlanner.Plan plan = DanceTimelinePlanner.planWithRate(frames, rate, minRate,
                        MAX_LATE_FRACTION, "ondevice", cfg.frameIntervalMs);
                log("腳本：" + plan.describe());
                writeDanceReport(cfg, pose, bpm, pipe, plan);
                if (cancel) {
                    finishState("已取消");
                    return;
                }
                ui.post(() -> playDance(plan, pose.durationMs));
            } catch (Exception e) {
                Log.e(TAG, "dance failed", e);
                finishState("舞蹈模式失敗：" + e);
            }
        });
    }

    private void playDance(DanceTimelinePlanner.Plan plan, long videoDurationMs) {
        if (cancel) {
            finishState("已取消");
            return;
        }
        state = State.DANCING;
        mediaPlayer = null;
        videoView.setOnPreparedListener(mp -> {
            mediaPlayer = mp;
            mp.setVolume(1f, 1f);
        });
        videoView.setVideoURI(videoUri);
        final long[] startClock = new long[1];
        boolean ok = player.play(plan.script, true, new DanceScriptPlayer.Listener() {
            @Override
            public void onStep(int index, int total, DanceScript.Step step) {
                if (index % 10 == 0) {
                    setStatus(String.format(Locale.US, "舞蹈播放 %d / %d", index + 1, total));
                }
            }

            @Override
            public void onFinished(boolean completed, String message) {
                long elapsed = nowMs() - startClock[0];
                log(String.format(Locale.US, "播放結束（%s）：機器人耗時 %.1f s ÷ 舞蹈 %.1f s = %.2f（NFR-2）\n  %s",
                        completed ? "完成" : "中止", elapsed / 1000f, videoDurationMs / 1000f,
                        videoDurationMs > 0 ? elapsed / (float) videoDurationMs : Float.NaN, message));
                ui.post(() -> videoView.pause());
                finishState(completed ? "舞蹈完成" : "舞蹈中止");
            }
        });
        if (!ok) {
            finishState("播放器拒絕腳本（空的或正在播放）");
            return;
        }
        // 影片 t=0 ＝ 腳本時間軸的 videoStartOffsetMs（最早的指令可能要在影片開始前送，補起動延遲）
        long zero = player.getTimelineZeroMs();
        long videoAt = zero + plan.videoStartOffsetMs;
        startClock[0] = videoAt;
        long delay = Math.max(0, videoAt - nowMs());
        final float rate = plan.rate;
        ui.postDelayed(() -> {
            if (state != State.DANCING) {
                return;
            }
            videoView.start();
            if (rate < 0.999f && Build.VERSION.SDK_INT >= 23 && mediaPlayer != null) {
                try {
                    mediaPlayer.setPlaybackParams(mediaPlayer.getPlaybackParams().setSpeed(rate));
                } catch (Exception e) {
                    log("影片無法變速（" + e.getMessage() + "），動作會比影片慢");
                }
            }
            log(String.format(Locale.US, "影片開始（倍率 %.2f，比預定晚 %d ms）", rate, nowMs() - videoAt));
        }, delay);
    }

    private void writeDanceReport(ModeConfig cfg, VideoPoseExtractor.Result pose, BpmEstimator.Result bpm,
                                  OnDevicePipeline pipe, DanceTimelinePlanner.Plan plan) {
        String json = "{\n"
                + "  \"device\": " + deviceJson() + ",\n"
                + "  \"mode\": \"" + cfg.describe() + "\",\n"
                + String.format(Locale.US, "  \"pose\": {\"points\": %d, \"detected\": %d, \"fromCache\": %s, \"delegate\": \"%s\", "
                        + "\"wallMs\": %d, \"videoMs\": %d, \"realtimeFactor\": %.3f, \"decodeMs\": %s, \"prepMs\": %s, \"inferMs\": %s},\n",
                pose.features.size(), pose.detected, pose.fromCache, pose.delegate, pose.wallMs, pose.durationMs,
                pose.realtimeFactor(), pose.decodeMs.json(), pose.prepMs.json(), pose.inferMs.json())
                + String.format(Locale.US, "  \"bpm\": {\"bpm\": %.2f, \"source\": \"%s\", \"confidence\": %.3f},\n",
                bpm.bpm, bpm.source, bpm.confidence)
                + String.format(Locale.US, "  \"matching\": {\"decisionMs\": %s, \"gateRejected\": %d, \"gateRecovered\": %d, \"fallback\": %d},\n",
                pipe.decisionMs.json(), pipe.gate.rejectedCount, pipe.gate.recoveredCount, pipe.fallbackCount)
                + String.format(Locale.US, "  \"plan\": {\"rate\": %.3f, \"segments\": %d, \"late\": %d, \"steps\": %d, \"commands\": %d, \"durationMs\": %d}\n",
                plan.rate, plan.segments, plan.lateSegments, plan.script.steps.size(), plan.script.getCommandCount(),
                plan.script.durationMs)
                + "}\n";
        writeFile("dance_report.json", json);
    }

    // ==================================================================
    // 互動模式
    // ==================================================================

    private void toggleInteractive() {
        if (state == State.INTERACTIVE) {
            stopInteractive();
            finishState("互動模式結束");
            return;
        }
        if (state != State.IDLE) {
            log("忙碌中（" + state + "），先按停止");
            return;
        }
        if (library == null) {
            log("動作庫還在建立");
            return;
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION);
            return;
        }
        startInteractive();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == CAMERA_PERMISSION && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startInteractive();
        } else if (requestCode == CAMERA_PERMISSION) {
            log("沒有相機權限，無法進入互動模式");
        }
    }

    private void startInteractive() {
        state = State.INTERACTIVE;
        cancel = false;
        ModeConfig cfg = ModeConfig.interactive();
        cfg.frameIntervalMs = Math.min(intervalMs, 200);
        cfg.mirror = mirrorBox.isChecked();
        log("== 互動模式 == " + cfg.describe());
        for (String s : cfg.sacrificed()) {
            log("  犧牲：" + s);
        }
        if (!robot.isReady()) {
            log("警告：機器人 SDK 未就緒，只會分析不會動");
        }
        videoView.setVisibility(View.GONE);
        cameraView.setVisibility(View.VISIBLE);
        livePipeline = new OnDevicePipeline(cfg, library);
        livePlanner = new LiveCommandPlanner();
        loopMs.clear();
        final boolean gpu = gpuBox.isChecked();
        camera = new CameraController(cameraView, () -> {
            // 相機就緒：在相機執行緒上建立模型並開始迴圈（和 CameraTestActivity 一樣在相機執行緒 grab）
            camera.postDelayed(() -> {
                try {
                    liveEngine = new PoseEngine(this, cfg.inputMaxSide, gpu);
                    log("姿態模型：" + liveEngine.delegate);
                    camera.postDelayed(this::liveTick, 0);
                } catch (Exception e) {
                    log("姿態模型載入失敗：" + e);
                }
            }, 300);
        }, msg -> log("相機：" + msg));
        camera.start();
        setStatus("互動模式：等待相機");
    }

    /** 互動迴圈的一拍：只處理最新的一幀，處理不完就丟（不排隊）。 */
    private void liveTick() {
        if (state != State.INTERACTIVE || cancel || liveEngine == null) {
            return;
        }
        long t0 = nowMs();
        ModeConfig cfg = livePipeline.config;
        try {
            Bitmap bmp = camera.grabPreview();
            if (bmp != null) {
                PoseFrame pf = liveEngine.detect(bmp, t0);
                bmp.recycle();
                PoseFeature f = pf == null ? null : PoseAnalyzer.analyzeFrame(pf);
                // 預測往前看：推論中位數 + 馬達起動延遲（連續 35 / 靜止 ~140~210）
                boolean moving = livePlanner.anyMoving(t0);
                long horizon = (long) Math.min(400, Math.max(80, liveEngine.inferMs.median()
                        + (moving ? KebbiHardware.CONTINUOUS_DELAY_MS : KebbiHardware.ALL_MOTORS_START_MS)));
                MotionMatcher.Result r = livePipeline.step(f, t0, horizon, moving);
                List<RobotCommand> cmds = livePlanner.commandsFor(r, nowMs(), cfg.frameIntervalMs + horizon,
                        cfg.liveSpeedCap);
                if (state == State.INTERACTIVE && !cancel) {
                    for (RobotCommand c : cmds) {
                        robot.sendMotorCommand(c);
                    }
                }
                loopMs.add(nowMs() - t0);
                if (nowMs() - lastStatsUiMs > 1000) {
                    lastStatsUiMs = nowMs();
                    setStatus(String.format(Locale.US,
                            "互動中｜推論 %.0f ms (p95 %.0f)｜配對 %.2f ms (p95 %.2f)｜一拍 %.0f ms｜比較 %d/%d｜攔截 %d｜無把握 %d",
                            liveEngine.inferMs.median(), liveEngine.inferMs.percentile(95),
                            livePipeline.decisionMs.median(), livePipeline.decisionMs.percentile(95),
                            loopMs.median(), r.evaluated, r.librarySize, livePipeline.gate.rejectedCount,
                            livePipeline.fallbackCount));
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "live tick", e);
        }
        long elapsed = nowMs() - t0;
        if (camera != null) {
            camera.postDelayed(this::liveTick, Math.max(0, cfg.frameIntervalMs - elapsed));
        }
    }

    private void stopInteractive() {
        cancel = true;
        CameraController c = camera;
        camera = null;
        if (c != null) {
            final PoseEngine e = liveEngine;
            liveEngine = null;
            c.postDelayed(() -> {
                if (e != null) {
                    e.close();
                }
            }, 0);
            c.close();
        }
        if (livePipeline != null) {
            log(String.format(Locale.US, "互動統計：一拍 %s；配對 %s；攔截 %d（恢復 %d）",
                    loopMs.summary("ms"), livePipeline.decisionMs.summary("ms"),
                    livePipeline.gate.rejectedCount, livePipeline.gate.recoveredCount));
        }
        cameraView.setVisibility(View.GONE);
        videoView.setVisibility(View.VISIBLE);
    }

    // ==================================================================
    // 效能量測（實機可行性）
    // ==================================================================

    private void startBench() {
        if (state != State.IDLE) {
            log("忙碌中（" + state + "），先按停止");
            return;
        }
        if (library == null) {
            log("動作庫還在建立");
            return;
        }
        state = State.BENCH;
        cancel = false;
        final Uri uri = videoUri;
        final boolean gpu = gpuBox.isChecked();
        log("== 效能量測 ==" + (uri == null ? "（沒選影片：用空白畫面，只量得到偵測器，數字會偏低）" : ""));
        worker.execute(() -> {
            StringBuilder json = new StringBuilder("{\n  \"device\": ").append(deviceJson()).append(",\n  \"pose\": [\n");
            try {
                int[] sizes = {256, 320, 480};
                boolean first = true;
                for (boolean useGpu : gpu ? new boolean[]{false, true} : new boolean[]{false}) {
                    for (int size : sizes) {
                        if (cancel) {
                            break;
                        }
                        String row = benchPose(uri, size, useGpu);
                        json.append(first ? "" : ",\n").append("    ").append(row);
                        first = false;
                    }
                }
                json.append("\n  ],\n");
                json.append("  \"matching\": ").append(benchMatching()).append("\n}\n");
                writeFile("ondevice_bench.json", json.toString());
                Log.i("OnDeviceBench", json.toString());
                finishState("效能量測完成（ondevice_bench.json）");
            } catch (Exception e) {
                Log.e(TAG, "bench", e);
                finishState("效能量測失敗：" + e);
            }
        });
    }

    private String benchPose(Uri uri, int size, boolean gpu) throws Exception {
        final int n = 20;
        LatencyStats decode = new LatencyStats();
        PoseEngine engine = new PoseEngine(this, size, gpu);
        MediaMetadataRetriever mmr = null;
        try {
            long duration = 0;
            if (uri != null) {
                mmr = new MediaMetadataRetriever();
                mmr.setDataSource(this, uri);
                String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                duration = d == null ? 0 : Math.min(10_000, Long.parseLong(d));
            }
            Bitmap blank = uri == null ? Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888) : null;
            for (int i = 0; i < n && !cancel; i++) {
                long t = duration * i / n;
                long t0 = System.nanoTime();
                Bitmap frame = mmr != null ? mmr.getFrameAtTime(t * 1000L, MediaMetadataRetriever.OPTION_CLOSEST) : blank;
                decode.add((System.nanoTime() - t0) / 1e6);
                if (frame == null) {
                    continue;
                }
                engine.detect(frame, i * 200L);
                if (frame != blank) {
                    frame.recycle();
                }
                setStatus(String.format(Locale.US, "量測 %dpx %s %d/%d", size, engine.delegate, i + 1, n));
            }
            if (blank != null) {
                blank.recycle();
            }
            String row = String.format(Locale.US,
                    "{\"inputMaxSide\": %d, \"delegate\": \"%s\", \"frames\": %d, \"detected\": %d, \"decodeFullResMs\": %s, \"prepMs\": %s, \"inferMs\": %s}",
                    size, engine.delegate, n, engine.detected, decode.json(), engine.prepMs.json(), engine.inferMs.json());
            log(String.format(Locale.US, "%dpx %s：推論 %s；解碼 %s", size, engine.delegate,
                    engine.inferMs.summary("ms"), decode.summary("ms")));
            return row;
        } finally {
            engine.close();
            if (mmr != null) {
                mmr.release();
            }
        }
    }

    private String benchMatching() {
        StringBuilder sb = new StringBuilder("[");
        Random rnd = new Random(1);
        for (boolean prune : new boolean[]{false, true}) {
            OnDevicePipeline p = new OnDevicePipeline(ModeConfig.interactive(), library);
            p.matcher.prune = prune;
            long evaluated = 0;
            int n = 1000;
            float out = 0.2f, up = -0.9f;
            for (int i = 0; i < n; i++) {
                PoseFeature f = new PoseFeature();
                f.hasArmDirection = true;
                f.headConfident = f.leftArmConfident = f.rightArmConfident = true;
                out += (rnd.nextFloat() - 0.5f) * 0.2f;
                up += (rnd.nextFloat() - 0.5f) * 0.2f;
                f.leftArmForward = 0.3f;
                f.leftArmOut = out;
                f.leftArmUp = up;
                f.rightArmForward = rnd.nextFloat() * 0.3f;
                f.rightArmOut = 0.5f;
                f.rightArmUp = -0.5f;
                f.leftElbowAngle = 120 + rnd.nextFloat() * 40;
                f.rightElbowAngle = 170;
                f.headYaw = rnd.nextFloat() * 10;
                evaluated += p.step(f, i * 150L, 250, i % 2 == 0).evaluated;
            }
            log(String.format(Locale.US, "配對（剪枝=%s）：%s，每次比較 %.0f / %d",
                    prune, p.decisionMs.summary("ms"), evaluated / (double) n, library.size()));
            sb.append(prune ? ", " : "").append(String.format(Locale.US,
                    "{\"prune\": %s, \"decisionMs\": %s, \"evaluatedPerDecision\": %.1f, \"librarySize\": %d}",
                    prune, p.decisionMs.json(), evaluated / (double) n, library.size()));
        }
        return sb.append("]").toString();
    }

    // ==================================================================
    // 共用
    // ==================================================================

    private void stopAll(boolean freeze) {
        cancel = true;
        player.stop();
        if (state == State.INTERACTIVE) {
            stopInteractive();
        }
        if (freeze) {
            robot.emergencyStop();
        }
        try {
            videoView.pause();
        } catch (Exception ignored) {
        }
        if (state != State.ANALYZING && state != State.BENCH) {
            finishState("已停止（停在原地；要歸位請按歸位）");
        } else {
            log("停止中…（等目前這一幀處理完）");
        }
    }

    private void finishState(String msg) {
        state = State.IDLE;
        log(msg);
        setStatus("單機模式：待機｜" + msg);
    }

    private void showVideoPane() {
        cameraView.setVisibility(View.GONE);
        videoView.setVisibility(View.VISIBLE);
    }

    private static long nowMs() {
        // 和 DanceScriptPlayer 同一個時鐘
        return System.nanoTime() / 1_000_000L;
    }

    private String deviceJson() {
        Runtime rt = Runtime.getRuntime();
        return String.format(Locale.US,
                "{\"model\": \"%s\", \"hardware\": \"%s\", \"board\": \"%s\", \"sdk\": %d, \"abis\": \"%s\", \"cpus\": %d, \"maxHeapMB\": %d}",
                Build.MODEL, Build.HARDWARE, Build.BOARD, Build.VERSION.SDK_INT,
                android.text.TextUtils.join(",", Build.SUPPORTED_ABIS), rt.availableProcessors(), rt.maxMemory() / (1024 * 1024));
    }

    private void writeFile(String name, String content) {
        File dir = getExternalFilesDir(null);
        if (dir == null) {
            dir = getFilesDir();
        }
        File f = new File(dir, name);
        try (FileWriter w = new FileWriter(f)) {
            w.write(content);
            log("已寫入 " + f.getAbsolutePath());
        } catch (Exception e) {
            log("寫檔失敗 " + name + "：" + e.getMessage());
        }
    }

    private void setStatus(String s) {
        ui.post(() -> statusView.setText(s));
    }

    private void log(String s) {
        Log.i(TAG, s);
        ui.post(() -> {
            CharSequence old = logView.getText();
            String text = s + "\n" + old;
            logView.setText(text.length() > 6000 ? text.substring(0, 6000) : text);
        });
    }

    @Override
    protected void onDestroy() {
        stopAll(false);
        player.shutdown();
        worker.shutdownNow();
        RobotController.releaseShared();
        super.onDestroy();
    }
}
