package com.taiwanet.kebbi.solo.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.taiwanet.kebbi.solo.BaseTimeline;
import com.taiwanet.kebbi.solo.BeatTracker;
import com.taiwanet.kebbi.solo.Choreographer;
import com.taiwanet.kebbi.solo.DancePlanner;
import com.taiwanet.kebbi.solo.Library;
import com.taiwanet.kebbi.solo.PoseFile;
import com.taiwanet.kebbi.solo.Timeline;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 唯一的畫面：選模式、看進度、停止。所有工作都在同一條背景執行緒依序執行，
 * 開始新工作前先取消舊的，所以不會有兩段程式同時指揮馬達。
 */
public final class MainActivity extends Activity {

    private static final String TAG = "KebbiSolo";
    private static final int PICK_VIDEO = 1, PICK_MUSIC = 2, ASK_CAMERA = 3;
    private static final int MANUAL_TEST_SECONDS = 300, NUWA_TEST_SECONDS = 20;
    /** 離線分析時可以吃滿 CPU；互動時留核心給相機與系統。 */
    private static final int OFFLINE_THREADS = 4, LIVE_THREADS = 3;

    private interface Job {
        void run(AtomicBoolean cancel) throws Exception;
    }

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private AtomicBoolean current = new AtomicBoolean(true);
    private Library lib;
    private KebbiDriver driver;
    private BaseMode base;
    private SharedPreferences prefs;
    private TextView status;
    private SurfaceView video;
    private VisionView vision;
    /** 正在播放的影音；和 release 之間用 playerLock 互斥。 */
    private MediaPlayer playing;
    private final Object playerLock = new Object();
    private Runnable afterPermission;
    private Button rateButton, syncButton, cameraButton, baseRangeButton;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        buildUi();
        KeepAlive.start(this);
        try (InputStream in = getAssets().open("kebbi_motion_library.json")) {
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            byte[] b = new byte[65536];
            for (int n; (n = in.read(b)) > 0; ) {
                all.write(b, 0, n);
            }
            lib = Library.parse(new String(all.toByteArray(), StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            throw new IllegalStateException("動作庫讀取失敗", e);
        }
        driver = new KebbiDriver(getApplicationContext(), lib);
        base = new BaseMode(getApplicationContext(), prefs);
        say("選一個模式開始。影片和音樂可以先放到\n" + mediaFolder());
        handle(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handle(intent);
    }

    @Override
    protected void onDestroy() {
        current.set(true);
        base.halt();
        worker.execute(base::release);
        worker.execute(driver::release);
        worker.shutdown();
        KeepAlive.stop(this);
        super.onDestroy();
    }

    /** adb shell am start -n com.taiwanet.kebbisolo/com.taiwanet.kebbi.solo.app.MainActivity --es mode dance --es file a.mp4 */
    private void handle(Intent intent) {
        String mode = intent.getStringExtra("mode");
        if (mode == null) {
            return;
        }
        String name = intent.getStringExtra("file");
        // 只取檔名：其他 App 不能藉這個入口叫我們讀別的路徑
        File file = name == null ? null : new File(mediaFolder(), new File(name).getName());
        boolean exists = file != null && file.isFile();
        switch (mode) {
            case "dance":
            case "music":
                if (!exists) {
                    say("找不到檔案：" + file);
                } else if (mode.equals("dance")) {
                    dance(Uri.fromFile(file));
                } else {
                    music(Uri.fromFile(file));
                }
                break;
            case "live":
                live();
                break;
            case "show":
                showcase();
                break;
            case "bench":
                benchmark();
                break;
            case "test":
                test(intent);
                break;
            case "stop":
                stop();
                break;
            case "basetest":
                baseTest();
                break;
            default:
                say("不認得的模式：" + mode);
        }
    }

    // ------------------------------------------------------------------ 四種模式

    private void dance(Uri uri) {
        start("分析影片", cancel -> {
            PoseFile poses;
            VideoAnalyzer analyzer = new VideoAnalyzer(this);
            try (PoseEngine engine = openEngine(OFFLINE_THREADS)) {
                long[] shown = {0};
                poses = analyzer.analyze(uri, analyzer.cacheFile(key(uri), engine), engine, cancel, (done, total) -> {
                    if (done - shown[0] >= 500 || done == 0) {
                        shown[0] = done;
                        say(String.format(Locale.US, "分析影片 %.0f / %.0f 秒（%s）", done / 1000f, total / 1000f, engine.name()));
                    }
                });
            }
            if (poses == null) {
                return;
            }
            long t0 = System.nanoTime();
            DancePlanner.Options opt = new DancePlanner.Options();
            opt.rate = rate();
            opt.useMoves = on("moves", true);
            opt.mirror = on("mirror", false);
            DancePlanner.Result r = new DancePlanner(lib).plan(poses.frames, poses.faces, opt);
            BaseTimeline moves = base.forDance(poses.frames, r.timeline.durationMs, r.timeline.rate, opt.mirror);
            JSONObject report = new JSONObject().put("mode", "dance").put("source", key(uri))
                    .put("analysis", analyzer.stats == null ? "快取" : analyzer.stats)
                    .put("planMs", (System.nanoTime() - t0) / 1_000_000);
            perform(r, moves, uri, r.timeline.rate, report, cancel);
        });
    }

    private void music(Uri uri) {
        start("找節拍", cancel -> {
            long t0 = System.nanoTime();
            BeatTracker.Result beats = Media.beats(this, uri, cancel::get);
            if (cancel.get()) {
                return;
            }
            if (beats == null) {
                say("這首找不到穩定的節拍，換一首試試");
                return;
            }
            say(String.format(Locale.US, "每分鐘 %.0f 拍，編舞中", beats.bpm));
            Choreographer.Dance d = new Choreographer(lib, System.currentTimeMillis()).compose(beats);
            JSONObject report = new JSONObject().put("mode", "music").put("source", key(uri)).put("bpm", beats.bpm);
            DancePlanner.Result r = new DancePlanner(lib).fromTrack(d.track, d.actions, d.faces);
            BaseTimeline moves = base.forMusic(beats, r.timeline.durationMs);
            report.put("prepareMs", (System.nanoTime() - t0) / 1_000_000);
            perform(r, moves, uri, 1f, report, cancel);
        });
    }

    private void showcase() {
        start("準備舞步展示", cancel -> {
            Choreographer.Dance d = Choreographer.showcase(lib, 110f);
            perform(new DancePlanner(lib).fromTrack(d.track, d.actions, d.faces), null, null, 1f,
                    new JSONObject().put("mode", "show"), cancel);
        });
    }

    private void live() {
        if (!hasCamera()) {
            askCamera(this::live);
            return;
        }
        int display = displayDegrees();
        start("開啟相機", cancel -> {
            if (!moveTo(Library.restPose(), cancel)) {
                return;
            }
            driver.showFace(on("face", true));
            try (PoseEngine engine = openEngine(LIVE_THREADS)) {
                JSONObject report = new LiveSession(lib, driver).withBase(base, base.beginLive(this::say))
                        .run(this, engine, display, prefs.getInt("camera", 0),
                        cancel, (fps, pose, age, seen) -> say(String.format(Locale.US,
                                "%s　每秒 %.1f 幀，姿態 %.0f ms，拍到畫面到下指令 %.0f ms",
                                seen ? "看到你了" : "沒看到人，請站到鏡頭前", fps, pose, age)));
                save(report.put("mode", "live"));
            } finally {
                driver.showFace(false);
                base.end();
            }
        });
    }

    private boolean hasCamera() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void askCamera(Runnable then) {
        afterPermission = then;
        requestPermissions(new String[]{Manifest.permission.CAMERA}, ASK_CAMERA);
    }

    private int displayDegrees() {
        int turned = getWindowManager().getDefaultDisplay().getRotation();
        return turned == Surface.ROTATION_90 ? 90 : turned == Surface.ROTATION_180 ? 180
                : turned == Surface.ROTATION_270 ? 270 : 0;
    }

    // ------------------------------------------------------------------ 測試（馬達不動）

    private void manualTest(String name, int seconds) {
        if (!hasCamera()) {
            askCamera(() -> manualTest(name, seconds));
            return;
        }
        test(new Intent().putExtra("case", name).putExtra("seconds", seconds)
                .putExtra("id", "manual_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date())));
    }

    /**
     * 電腦端測試工具（solo/testing/kebbi_test.py）的入口。結果寫在 {@link TestRun} 的資料夾，
     * 失敗也會寫 report.json，讓電腦知道不用再等。
     */
    private void test(Intent intent) {
        String name = String.valueOf(intent.getStringExtra("case")), id = String.valueOf(intent.getStringExtra("id"));
        int seconds = Math.max(1, intent.getIntExtra("seconds", 20)), display = displayDegrees();
        start("測試：" + name, cancel -> {
            try (TestRun run = new TestRun(this, id)) {
                JSONObject report = new JSONObject();
                try {
                    report = runTest(name, intent, run, seconds, display, cancel);
                    if (cancel.get()) {
                        report.put("error", "已取消");
                    }
                } catch (Exception | LinkageError e) {
                    Log.e(TAG, name, e);
                    report.put("error", e.toString());
                } finally {
                    runOnUiThread(() -> vision.setVisibility(View.GONE));
                }
                run.finish(report.put("case", name));
                say((report.has("error") ? "測試失敗：" + report.getString("error") : "測試完成") + "\n結果：" + run.dir);
            }
        });
    }

    private JSONObject runTest(String name, Intent intent, TestRun run, int seconds, int display, AtomicBoolean cancel)
            throws Exception {
        switch (name) {
            case "info":
                driver.awaitReady();
                return DeviceInfo.read(this, driver, lib);
            case "bench":
                return new Benchmark(cancel, this::say).run(this, lib, driver);
            case "images":
                try (PoseEngine engine = openEngine(OFFLINE_THREADS)) {
                    return new VisionTest(this, run, engine, cancel).images();
                }
            case "video":
                File[] files = run.input.listFiles(File::isFile);
                if (files == null || files.length != 1) {
                    throw new IOException("需要剛好一支影片：" + run.input);
                }
                try (PoseEngine engine = openEngine(OFFLINE_THREADS)) {
                    long[] shown = {0};
                    return new VisionTest(this, run, engine, cancel).video(files[0], (done, total) -> {
                        if (done - shown[0] >= 1000) {
                            shown[0] = done;
                            say(String.format(Locale.US, "測試影片 %.0f / %.0f 秒", done / 1000f, total / 1000f));
                        }
                    });
                }
            case "camera":
                runOnUiThread(() -> vision.setVisibility(View.VISIBLE));
                try (PoseEngine engine = openEngine(LIVE_THREADS)) {
                    return new VisionTest(this, run, engine, cancel).camera(display, prefs.getInt("camera", 0), seconds,
                            v -> runOnUiThread(() -> {
                                vision.show(v);
                                status.setText(v.text);
                            }));
                }
            case "nuwa":
                return NuwaCameraTest.run(this, run, seconds, intent.getBooleanExtra("recognition", false),
                        intent.getBooleanExtra("together", false), cancel, this::say);
            case "faces":
                return FaceAnimationTest.run(driver, run, lib, intent.getStringExtra("names"),
                        intent.getIntExtra("holdMs", 3000), cancel);
            default:
                throw new IllegalArgumentException("不認得的測試：" + name);
        }
    }

    /** 底盤實機量測（不受「底盤移動」設定影響，但一樣有安全限制）。 */
    private void baseTest() {
        start("底盤測試", cancel -> {
            say("底盤測試：Kebbi 會左右轉最多 20°、前後走 10 cm，約 22 秒。周圍半徑 0.5 m 請淨空，摸頭可以立刻停");
            Thread.sleep(3000);
            if (cancel.get()) {
                return;
            }
            JSONObject r = base.test(this, cancel, this::say);
            String file = save(r);
            JSONObject rec = r.optJSONObject("recommend");
            say((r.has("error") ? "底盤測試失敗：" + r.getString("error") : "底盤測試完成")
                    + (rec == null ? "" : "\n建議值：" + rec) + "\n報告：" + file);
        });
    }

    private void benchmark() {
        start("量測中", cancel -> {
            StringBuilder text = new StringBuilder("效能量測（機器人不會動）\n");
            JSONObject report = new Benchmark(cancel, line -> say(text.append(line).append('\n').toString()))
                    .run(this, lib, driver);
            if (!cancel.get()) {
                say(text + "已存檔：" + save(report.put("mode", "bench")));
            }
        });
    }

    // ------------------------------------------------------------------ 演出

    /** 就位 → 影音與馬達（與底盤）同步播放 → 回休息姿勢。media 為 null 時只有動作；moves 為 null 時底盤不動。 */
    private void perform(DancePlanner.Result r, BaseTimeline moves, Uri media, float rate, JSONObject report,
                         AtomicBoolean cancel) throws Exception {
        Timeline t = r.timeline;
        JSONObject saved = new JSONObject(t.toJson());
        if (moves != null) {
            saved.put("base", moves.toJsonObject());
        }
        save("last_timeline.json", saved.toString());
        MediaPlayer player = media == null ? null : open(media);
        TimelinePlayer timeline = new TimelinePlayer(driver);
        boolean wheels = base.begin(moves, this::say);
        try {
            say("就位");
            if (!moveTo(t.start, cancel)) {
                return;
            }
            driver.showFace(on("face", true) && !t.faces.isEmpty());
            say(String.format(Locale.US, "演出中：%.0f 秒，%d 個指令，%d 段舞步%s", t.durationMs / 1000f, t.cmds.size(),
                    t.actions.size(), driver.ready() ? "" : "\n沒有連到 Kebbi，馬達不會動"));
            TimelinePlayer.Clock clock = TimelinePlayer.systemClock();
            if (player != null) {
                if (rate != 1f) {
                    player.setPlaybackParams(new PlaybackParams().setSpeed(rate));
                }
                player.start();
                clock = TimelinePlayer.mediaClock(player, rate);
            }
            BasePlayer wheel = null;
            if (wheels) {
                clock = BasePlayer.shared(clock);
                wheel = base.play(moves, clock, prefs.getInt("sync", 0), cancel);
            }
            boolean done = timeline.run(t, clock, prefs.getInt("sync", 0), cancel);
            base.finish(wheel, moves, done, cancel, report);
            report.put("finished", done).put("robot", driver.ready()).put("commands", t.cmds.size())
                    .put("rate", t.rate).put("syncMs", prefs.getInt("sync", 0))
                    .put("shapeDeg", r.shapeDeg).put("predictedErrorDeg", r.errorDeg)
                    .put("minClearanceMm", r.minClearanceMm).put("armSeen", r.armSeen)
                    .put("lateMs", timeline.lateMs.json()).put("ctlMotorMs", timeline.callMs.json());
            String file = save(report);
            if (done) {
                driver.showFace(false);
                moveTo(Library.restPose(), cancel);
                say("演出完成。報告：" + file);
            }
        } finally {
            base.end();
            driver.showFace(false);
            synchronized (playerLock) {
                playing = null;
                if (player != null) {
                    player.release();
                }
            }
        }
    }

    /** 從現在的姿勢慢慢轉過去，路上不會撞到自己。 */
    private boolean moveTo(float[] pose, AtomicBoolean cancel) throws InterruptedException {
        driver.awaitReady();
        return new TimelinePlayer(driver).run(new DancePlanner(lib).transition(driver.present(), pose),
                TimelinePlayer.systemClock(), 0, cancel);
    }

    private MediaPlayer open(Uri uri) throws IOException, InterruptedException {
        MediaPlayer p = new MediaPlayer();
        p.setDataSource(this, uri);
        Semaphore attached = new Semaphore(0);
        runOnUiThread(() -> {
            synchronized (playerLock) {
                playing = p;
            }
            display(video.getHolder());
            attached.release();
        });
        attached.tryAcquire(1, TimeUnit.SECONDS);
        p.prepare();
        int w = p.getVideoWidth(), h = p.getVideoHeight();
        runOnUiThread(() -> fitVideo(w, h));
        return p;
    }

    /** Kebbi 的臉蓋上來時畫面會被收走，先讓播放器放開它，只播聲音；回來再接上。 */
    private void display(SurfaceHolder holder) {
        synchronized (playerLock) {
            if (playing != null) {
                Surface s = holder == null ? null : holder.getSurface();
                playing.setDisplay(s != null && s.isValid() ? holder : null);
            }
        }
    }

    private void fitVideo(int w, int h) {
        View box = (View) video.getParent();
        if (w <= 0 || h <= 0 || box.getWidth() == 0) {
            return;
        }
        float s = Math.min(box.getWidth() / (float) w, box.getHeight() / (float) h);
        video.setLayoutParams(new FrameLayout.LayoutParams(Math.round(w * s), Math.round(h * s), Gravity.CENTER));
    }

    // ------------------------------------------------------------------ 工作管理

    /** 取消進行中的工作，接著執行新的。 */
    private void start(String title, Job job) {
        current.set(true);
        AtomicBoolean cancel = new AtomicBoolean();
        current = cancel;
        worker.execute(() -> {
            if (cancel.get()) {
                return;
            }
            say(title);
            try {
                job.run(cancel);
                if (cancel.get()) {
                    say("已停止");
                }
            } catch (Exception e) {
                Log.e(TAG, title, e);
                driver.hold();
                say("失敗：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        });
    }

    private void stop() {
        current.set(true);      // 工作迴圈最慢 20 ms 內看到，並把馬達停在現在的角度
        base.halt();            // 底盤不等工作迴圈，直接停
        say("停止中");
    }

    private void home() {
        start("回休息姿勢", cancel -> {
            if (moveTo(Library.restPose(), cancel)) {
                say("已回到休息姿勢");
                String wheels = base.home(cancel);
                if (wheels != null) {
                    say("已回到休息姿勢\n" + wheels);
                }
            }
        });
    }

    private PoseEngine openEngine(int threads) {
        MoveNetEngine e = MoveNetEngine.open(this, threads);
        return e != null ? e : new BlazePoseEngine(this);
    }

    private void say(String text) {
        Log.i(TAG, text);
        runOnUiThread(() -> status.setText(text));
    }

    private String save(JSONObject report) throws IOException, JSONException {
        String name = "report_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + "_"
                + report.optString("mode") + ".json";
        return save(name, report.toString(2));
    }

    private String save(String name, String text) throws IOException {
        File f = new File(VideoAnalyzer.folder(this, "reports"), name);
        Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
        return f.getPath();
    }

    /** 檔名加大小，當作分析快取的識別。 */
    private String key(Uri uri) {
        if ("file".equals(uri.getScheme())) {
            File f = new File(uri.getPath());
            return f.getName() + "_" + f.length();
        }
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int name = c.getColumnIndex(OpenableColumns.DISPLAY_NAME), size = c.getColumnIndex(OpenableColumns.SIZE);
                return (name < 0 ? "video" : c.getString(name)) + "_" + (size < 0 ? 0 : c.getLong(size));
            }
        }
        return Integer.toHexString(uri.toString().hashCode());
    }

    private File mediaFolder() {
        File dir = new File(getExternalFilesDir(null), "media");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            Log.w(TAG, "無法建立 " + dir);
        }
        return dir;
    }

    // ------------------------------------------------------------------ 選檔與畫面

    private void pick(int request) {
        File[] found = mediaFolder().listFiles(File::isFile);
        File[] files = found == null ? new File[0] : found;
        Arrays.sort(files);
        String[] names = new String[files.length + 1];
        for (int i = 0; i < files.length; i++) {
            names[i] = files[i].getName();
        }
        names[files.length] = "其他檔案…";
        new AlertDialog.Builder(this).setTitle(request == PICK_VIDEO ? "選影片" : "選音樂").setItems(names, (d, i) -> {
            if (i < files.length) {
                picked(request, Uri.fromFile(files[i]));
                return;
            }
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/*", "audio/*"});
            try {
                startActivityForResult(intent, request);
            } catch (ActivityNotFoundException e) {
                say("這台沒有檔案選擇器，請把檔案放到 " + mediaFolder());
            }
        }).show();
    }

    private void picked(int request, Uri uri) {
        if (request == PICK_VIDEO) {
            dance(uri);
        } else {
            music(uri);
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result == RESULT_OK && data != null && data.getData() != null) {
            picked(request, data.getData());
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == ASK_CAMERA && afterPermission != null && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            afterPermission.run();
        } else {
            say("這個功能需要相機權限");
        }
    }

    private boolean on(String key, boolean normal) {
        return prefs.getBoolean(key, normal);
    }

    private float rate() {
        return prefs.getInt("rate", 100) / 100f;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setBackgroundColor(Color.BLACK);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        Button stop = button(panel, "停止", this::stop);
        stop.setBackgroundColor(Color.rgb(200, 40, 40));
        stop.setTextSize(24);
        button(panel, "跟影片跳舞", () -> pick(PICK_VIDEO));
        button(panel, "模仿鏡頭前的人", this::live);
        button(panel, "聽音樂編舞", () -> pick(PICK_MUSIC));
        button(panel, "舞步展示", this::showcase);
        button(panel, "回休息姿勢", this::home);
        check(panel, "左右鏡像", "mirror", false);
        check(panel, "使用動作庫舞步", "moves", true);
        check(panel, "顯示 Kebbi 的臉", "face", true);
        check(panel, "底盤移動（地面先淨空）", BaseMode.ON, false);
        baseRangeButton = button(panel, "", () -> cycle(BaseMode.RANGE, 20, 10, 10, 30));
        rateButton = button(panel, "", () -> cycle("rate", 100, -10, 80, 100));
        syncButton = button(panel, "", () -> cycle("sync", 0, 20, -100, 200));
        cameraButton = button(panel, "", () -> cycle("camera", 0, 90, 0, 270));
        button(panel, "效能量測", this::benchmark);
        button(panel, "鏡頭與表情測試", () -> manualTest("camera", MANUAL_TEST_SECONDS));
        button(panel, "女媧相機測試", () -> manualTest("nuwa", NUWA_TEST_SECONDS));
        button(panel, "底盤測試", this::baseTest);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(panel);
        root.addView(scroll, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1));

        FrameLayout stage = new FrameLayout(this);
        video = new SurfaceView(this);
        stage.addView(video, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        video.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                display(holder);
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                display(null);
            }
        });
        vision = new VisionView(this);
        vision.setVisibility(View.GONE);
        stage.addView(vision, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setTextSize(20);
        status.setPadding(24, 16, 24, 16);
        status.setBackgroundColor(0x99000000);
        stage.addView(status, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        root.addView(stage, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 3));
        setContentView(root);
        showSettings();
    }

    private Button button(LinearLayout panel, String text, Runnable action) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(v -> action.run());
        panel.addView(b);
        return b;
    }

    private void check(LinearLayout panel, String text, String key, boolean normal) {
        CheckBox c = new CheckBox(this);
        c.setText(text);
        c.setChecked(on(key, normal));
        c.setOnCheckedChangeListener((v, value) -> prefs.edit().putBoolean(key, value).apply());
        panel.addView(c);
    }

    /** 按一下換下一個值，超出範圍就繞回另一頭。 */
    private void cycle(String key, int normal, int step, int min, int max) {
        int v = prefs.getInt(key, normal) + step;
        prefs.edit().putInt(key, v > max ? min : v < min ? max : v).apply();
        showSettings();
    }

    private void showSettings() {
        rateButton.setText(String.format(Locale.US, "播放速度 %d%%", prefs.getInt("rate", 100)));
        syncButton.setText(String.format(Locale.US, "動作提早 %d ms", prefs.getInt("sync", 0)));
        cameraButton.setText(String.format(Locale.US, "相機轉 %d 度", prefs.getInt("camera", 0)));
        baseRangeButton.setText(BaseMode.rangeLabel(prefs));
    }
}
