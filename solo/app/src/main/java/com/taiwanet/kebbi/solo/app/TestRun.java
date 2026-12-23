package com.taiwanet.kebbi.solo.app;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Build;
import android.os.Debug;
import android.os.Process;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * 一次測試的輸入與輸出，給電腦端的 solo/testing/kebbi_test.py 用 adb 存取。
 *
 * <pre>files/tests/&lt;編號&gt;/in/          電腦放進來的照片或影片
 * files/tests/&lt;編號&gt;/events.jsonl  每筆結果一行，邊跑邊寫
 * files/tests/&lt;編號&gt;/report.json   最後才出現；出現就代表測試結束</pre>
 */
final class TestRun implements Closeable {

    final File dir, input;
    private final Context context;
    private final BufferedWriter events;
    private boolean closed;
    private final long startWall = SystemClock.elapsedRealtime(), startCpu = Process.getElapsedCpuTime();

    /** @param id 只保留英數、底線、減號，不能指到別的資料夾 */
    TestRun(Context context, String id) throws IOException {
        this.context = context;
        String safe = id.replaceAll("[^A-Za-z0-9_-]", "_");
        dir = new File(VideoAnalyzer.folder(context, "tests"), safe);
        input = new File(dir, "in");
        if (!input.isDirectory() && !input.mkdirs()) {
            throw new IOException("無法建立 " + input);
        }
        Files.deleteIfExists(new File(dir, "report.json").toPath());
        events = Files.newBufferedWriter(new File(dir, "events.jsonl").toPath(), StandardCharsets.UTF_8);
    }

    /** 可以從任何執行緒呼叫。t 是開機後毫秒數，和 /proc/uptime 同一個時鐘，電腦端用它對時。
     *  Nuwa 的回呼可能在測試結束後才到，這時直接忽略。 */
    synchronized void event(String type, JSONObject o) {
        if (closed) {
            return;
        }
        try {
            events.write(o.put("type", type).put("t", SystemClock.elapsedRealtime()).toString());
            events.write('\n');
            events.flush();
        } catch (IOException | JSONException e) {
            throw new IllegalStateException("寫入測試結果失敗", e);
        }
    }

    /** 寫完報告；先寫暫存檔再改名，電腦端不會讀到寫一半的內容。 */
    void finish(JSONObject report) throws IOException, JSONException {
        long wall = SystemClock.elapsedRealtime() - startWall;
        Debug.MemoryInfo m = context.getSystemService(ActivityManager.class)
                .getProcessMemoryInfo(new int[]{Process.myPid()})[0];
        report.put("device", Build.MODEL).put("android", Build.VERSION.RELEASE)
                .put("wallMs", wall).put("memoryMb", m.getTotalPss() / 1024)
                // 平均用掉幾顆核心
                .put("cpuCores", Math.round((Process.getElapsedCpuTime() - startCpu) * 100.0 / Math.max(1, wall)) / 100.0);
        File tmp = new File(dir, "report.tmp");
        Files.write(tmp.toPath(), report.toString(2).getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), new File(dir, "report.json").toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    @Override
    public synchronized void close() throws IOException {
        closed = true;
        events.close();
    }
}
