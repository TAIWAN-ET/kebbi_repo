package com.example.myapplication.ondevice.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;

import com.example.myapplication.analysis.PoseAnalyzer;
import com.example.myapplication.model.PoseFeature;
import com.example.myapplication.model.PoseFrame;
import com.example.myapplication.ondevice.LatencyStats;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 舞蹈模式的離線分析：在 Kebbi 上逐個抽幀點解碼影片 → 姿態模型 → PoseFeature。
 *
 * <p>結果會快取成 CSV（每個抽幀點一行，只存配對用得到的欄位，1 分鐘影片 5 Hz 約 300 行 / 40 KB），
 * 同一支影片、同樣的抽幀間隔第二次播放時不用重算——Kebbi CPU 弱，分析可能比片長還久，
 * 但只要做一次（規格「舞蹈模式：輸入可離線先分析」）。
 *
 * <p>解碼：Android 8.1（API 27）以上用 {@code getScaledFrameAtTime} 讓解碼器直接輸出小圖；
 * 更舊的版本只能解出原尺寸再縮。{@code OPTION_CLOSEST} 每次都要從前一個關鍵幀開始解，
 * 是已知的慢點，耗時另外記在 {@link #decodeMs}，實機量出來如果是瓶頸，下一步改用 MediaCodec 循序解碼【待量測】。
 */
public final class VideoPoseExtractor {

    public interface Progress {
        /** @return false 表示要中止 */
        boolean onProgress(long doneMs, long totalMs, PoseFeature latest);
    }

    public static final class Result {
        public final List<PoseFeature> features = new ArrayList<>();
        public final List<Long> timesMs = new ArrayList<>();
        public long durationMs;
        public long wallMs;
        public boolean fromCache;
        public final LatencyStats decodeMs = new LatencyStats();
        public LatencyStats prepMs = new LatencyStats();
        public LatencyStats inferMs = new LatencyStats();
        public int detected, missed;
        public String delegate = "";

        /** 分析耗時 ÷ 影片長度。 */
        public float realtimeFactor() {
            return durationMs <= 0 ? Float.NaN : wallMs / (float) durationMs;
        }
    }

    private final Context context;

    public VideoPoseExtractor(Context context) {
        this.context = context;
    }

    public Result extract(Uri video, long intervalMs, int maxSide, boolean tryGpu, long maxDurationMs,
                          Progress progress) throws IOException {
        File cache = cacheFile(video, intervalMs, maxSide);
        if (cache.exists()) {
            Result cached = readCache(cache);
            if (cached != null) {
                return cached;
            }
        }
        Result r = new Result();
        long wall0 = System.nanoTime();
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        PoseEngine engine = null;
        try {
            mmr.setDataSource(context, video);
            String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            long duration = d == null ? 0 : Long.parseLong(d);
            if (maxDurationMs > 0) {
                duration = Math.min(duration, maxDurationMs);
            }
            r.durationMs = duration;
            int vw = parse(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int vh = parse(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            float scale = vw > 0 && vh > 0 ? Math.min(1f, maxSide / (float) Math.max(vw, vh)) : 1f;
            int sw = Math.max(1, Math.round(vw * scale)), sh = Math.max(1, Math.round(vh * scale));

            engine = new PoseEngine(context, maxSide, tryGpu);
            r.delegate = engine.delegate;
            PoseFeature latest = null;
            for (long t = 0; t <= duration; t += intervalMs) {
                long t0 = System.nanoTime();
                Bitmap frame;
                if (Build.VERSION.SDK_INT >= 27 && vw > 0) {
                    frame = mmr.getScaledFrameAtTime(t * 1000L, MediaMetadataRetriever.OPTION_CLOSEST, sw, sh);
                } else {
                    frame = mmr.getFrameAtTime(t * 1000L, MediaMetadataRetriever.OPTION_CLOSEST);
                }
                r.decodeMs.add((System.nanoTime() - t0) / 1e6);
                PoseFeature f = null;
                if (frame != null) {
                    PoseFrame pf = engine.detect(frame, t);
                    frame.recycle();
                    if (pf != null) {
                        f = PoseAnalyzer.analyzeFrame(pf);
                    }
                }
                r.features.add(f);
                r.timesMs.add(t);
                if (f != null) {
                    latest = f;
                }
                if (progress != null && !progress.onProgress(t, duration, latest)) {
                    return null;
                }
            }
            r.prepMs = engine.prepMs;
            r.inferMs = engine.inferMs;
            r.detected = engine.detected;
            r.missed = engine.missed;
        } finally {
            try {
                mmr.release();
            } catch (Exception ignored) {
            }
            if (engine != null) {
                engine.close();
            }
        }
        r.wallMs = (System.nanoTime() - wall0) / 1_000_000L;
        writeCache(cache, r);
        return r;
    }

    private static int parse(String s) {
        try {
            return s == null ? 0 : Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ------------------------------------------------------------------
    // 快取（只存配對需要的欄位）
    // ------------------------------------------------------------------

    private File cacheFile(Uri video, long intervalMs, int maxSide) {
        File dir = new File(context.getFilesDir(), "pose_cache");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        String key = Integer.toHexString(video.toString().hashCode()) + "_" + intervalMs + "_" + maxSide;
        return new File(dir, key + ".csv");
    }

    private static final String HEADER = "t,valid,hasDir,headC,leftC,rightC,headYaw,headPitch,"
            + "lArm,rArm,lElbow,rElbow,lF,lO,lU,rF,rO,rU";

    private static void writeCache(File file, Result r) {
        try (FileWriter w = new FileWriter(file)) {
            w.write("#duration=" + r.durationMs + ",wall=" + r.wallMs + ",delegate=" + r.delegate + "\n");
            w.write(HEADER + "\n");
            for (int i = 0; i < r.features.size(); i++) {
                PoseFeature f = r.features.get(i);
                long t = r.timesMs.get(i);
                if (f == null) {
                    w.write(t + ",0\n");
                    continue;
                }
                w.write(String.format(Locale.US, "%d,1,%d,%d,%d,%d,%.2f,%.2f,%.2f,%.2f,%.2f,%.2f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f%n",
                        t, f.hasArmDirection ? 1 : 0, f.headConfident ? 1 : 0, f.leftArmConfident ? 1 : 0,
                        f.rightArmConfident ? 1 : 0, f.headYaw, f.headPitch, f.leftArmAngle, f.rightArmAngle,
                        f.leftElbowAngle, f.rightElbowAngle, f.leftArmForward, f.leftArmOut, f.leftArmUp,
                        f.rightArmForward, f.rightArmOut, f.rightArmUp));
            }
        } catch (IOException ignored) {
            // 快取失敗不影響這次結果
        }
    }

    private static Result readCache(File file) {
        Result r = new Result();
        r.fromCache = true;
        try (BufferedReader br = new BufferedReader(new FileReader(file))) {
            String meta = br.readLine();
            if (meta == null || !meta.startsWith("#")) {
                return null;
            }
            for (String kv : meta.substring(1).split(",")) {
                String[] p = kv.split("=");
                if (p.length == 2 && p[0].equals("duration")) {
                    r.durationMs = Long.parseLong(p[1]);
                } else if (p.length == 2 && p[0].equals("delegate")) {
                    r.delegate = p[1];
                }
            }
            br.readLine(); // header
            String line;
            while ((line = br.readLine()) != null) {
                String[] c = line.split(",");
                r.timesMs.add(Long.parseLong(c[0]));
                if (c.length < 18 || c[1].equals("0")) {
                    r.features.add(null);
                    continue;
                }
                PoseFeature f = new PoseFeature();
                f.hasArmDirection = c[2].equals("1");
                f.headConfident = c[3].equals("1");
                f.leftArmConfident = c[4].equals("1");
                f.rightArmConfident = c[5].equals("1");
                f.confident = f.headConfident && f.leftArmConfident && f.rightArmConfident;
                f.headYaw = Float.parseFloat(c[6]);
                f.headPitch = Float.parseFloat(c[7]);
                f.leftArmAngle = Float.parseFloat(c[8]);
                f.rightArmAngle = Float.parseFloat(c[9]);
                f.leftElbowAngle = Float.parseFloat(c[10]);
                f.rightElbowAngle = Float.parseFloat(c[11]);
                f.leftArmForward = Float.parseFloat(c[12]);
                f.leftArmOut = Float.parseFloat(c[13]);
                f.leftArmUp = Float.parseFloat(c[14]);
                f.rightArmForward = Float.parseFloat(c[15]);
                f.rightArmOut = Float.parseFloat(c[16]);
                f.rightArmUp = Float.parseFloat(c[17]);
                r.features.add(f);
                r.detected++;
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
        return r;
    }
}
