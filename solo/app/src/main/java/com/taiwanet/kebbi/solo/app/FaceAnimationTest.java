package com.taiwanet.kebbi.solo.app;

import com.taiwanet.kebbi.solo.Library;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collection;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 逐一播放臉部動畫，兩種 API 各一次。動畫不存在時 Nuwa 不會回報錯誤，
 * 所以電腦端照事件的時間截圖，比對臉有沒有變。
 */
final class FaceAnimationTest {

    private static final int SETTLE_MS = 1500, BASELINE_MS = 2500;

    private FaceAnimationTest() {
    }

    /** @param names 逗號分隔；null 時用動作庫裡的名稱 */
    static JSONObject run(KebbiDriver driver, TestRun run, Library lib, String names, int holdMs, AtomicBoolean cancel)
            throws InterruptedException, JSONException {
        driver.awaitReady();
        if (!driver.faceConnected()) {
            throw new IllegalStateException("沒有連到 Kebbi 的臉部服務");
        }
        Collection<String> list = names == null ? lib.faces.values() : java.util.Arrays.asList(names.split(","));
        int played = 0;
        driver.showFace(true);
        try {
            Thread.sleep(SETTLE_MS);
            for (String name : list) {
                for (boolean faceApi : new boolean[]{true, false}) {
                    if (cancel.get() || name.isEmpty()) {
                        continue;
                    }
                    String api = faceApi ? "playFaceAnimation" : "playMotion";
                    driver.play("", faceApi, n -> { });
                    Thread.sleep(SETTLE_MS);
                    run.event("face_neutral", event(name, api));        // 電腦在這段時間拍預設臉
                    Thread.sleep(BASELINE_MS);
                    run.event("face_start", event(name, api));
                    driver.play(name, faceApi, n -> {
                        try {
                            run.event("face_complete", event(n, api));
                        } catch (JSONException e) {
                            throw new IllegalStateException(e);
                        }
                    });
                    Thread.sleep(holdMs);
                    run.event("face_end", event(name, api));
                    played++;
                }
            }
            driver.play("", true, n -> { });
        } finally {
            driver.showFace(false);
        }
        return new JSONObject().put("played", played);
    }

    private static JSONObject event(String name, String api) throws JSONException {
        return new JSONObject().put("name", name).put("api", api);
    }
}
