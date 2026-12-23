package com.taiwanet.kebbi.solo.app;

import android.content.Context;
import android.content.SharedPreferences;

import com.taiwanet.kebbi.solo.BasePlanner;
import com.taiwanet.kebbi.solo.BaseSim;
import com.taiwanet.kebbi.solo.BaseSpec;
import com.taiwanet.kebbi.solo.BaseTimeline;
import com.taiwanet.kebbi.solo.BeatTracker;
import com.taiwanet.kebbi.solo.LiveBase;
import com.taiwanet.kebbi.solo.PoseFrame;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 畫面和底盤之間的接線：設定、規劃、開始與結束一場、回原點、實機量測。
 * 底盤預設關閉；設定裡打勾才會動輪子。
 */
final class BaseMode {

    /** 設定的鍵：是否使用底盤、移動半徑（公分）、轉向正負號、反應延遲（ms）、鏡頭水平視角、鏡頭畫面是否鏡像。 */
    static final String ON = "base", RANGE = "baseRange", TURN_SIGN = "baseTurnSign", LATENCY = "baseLatency",
            HFOV = "cameraHfov", MIRRORED = "cameraMirrored";

    private final SharedPreferences prefs;
    private final BaseDriver driver;
    private Consumer<String> say = s -> { };

    BaseMode(Context context, SharedPreferences prefs) {
        this.prefs = prefs;
        this.driver = new BaseDriver(context, spec());
    }

    boolean on() {
        return prefs.getBoolean(ON, false);
    }

    BaseSpec spec() {
        BaseSpec s = new BaseSpec();
        s.radius = prefs.getInt(RANGE, Math.round(s.radius * 100)) / 100f;
        s.angularSign = prefs.getInt(TURN_SIGN, s.angularSign);
        s.latencyMs = prefs.getInt(LATENCY, s.latencyMs);
        return s.sane();
    }

    static String rangeLabel(SharedPreferences prefs) {
        return String.format(Locale.US, "底盤範圍 %d cm", prefs.getInt(RANGE, Math.round(new BaseSpec().radius * 100)));
    }

    // ------------------------------------------------------------------ 規劃

    BaseTimeline forDance(List<PoseFrame> frames, int durationMs, float rate, boolean mirror) {
        return on() ? new BasePlanner(spec()).fromDance(frames, durationMs, rate, mirror) : null;
    }

    BaseTimeline forMusic(BeatTracker.Result beats, int durationMs) {
        return on() ? new BasePlanner(spec()).fromBeats(beats, durationMs) : null;
    }

    // ------------------------------------------------------------------ 演出

    /** 開演前呼叫：解鎖輪子、開感測器。 @return 可以用底盤 */
    boolean begin(BaseTimeline t, Consumer<String> say) {
        if (t == null || !t.moves()) {
            return false;
        }
        this.say = say;
        String why = driver.begin(t.spec, reason -> say.accept("底盤已停止：" + reason + "\n這一場不再移動，按「回休息姿勢」前請先把 Kebbi 放回原位"));
        if (why != null) {
            say.accept("底盤不動：" + why);
            return false;
        }
        return true;
    }

    /** clock 要先用 {@link BasePlayer#shared} 包過，和手臂共用。 */
    BasePlayer play(BaseTimeline t, TimelinePlayer.Clock clock, int advanceMs, AtomicBoolean cancel) {
        BasePlayer p = new BasePlayer(driver);
        p.start(t, clock, advanceMs, cancel);
        return p;
    }

    /** 等底盤播完；正常結束就開回原點。結果寫進 report。 */
    void finish(BasePlayer p, BaseTimeline t, boolean done, AtomicBoolean cancel, JSONObject report)
            throws InterruptedException, JSONException {
        if (p == null) {
            return;
        }
        p.join();
        BaseSim end = driver.pose();
        boolean home = done && driver.tripped() == null && BasePlayer.home(driver, cancel);
        report.put("base", new JSONObject().put("commands", t.cmds.size()).put("lateMs", p.lateMs.json())
                .put("plannedMaxDistance", t.maxDistance).put("plannedMaxHeading", t.maxHeading)
                .put("endDistance", end.distance()).put("endHeading", end.heading)
                .put("homed", home).put("tripped", driver.tripped()));
        end();
        if (home) {
            driver.forgetPose();
        }
    }

    /** 可重複呼叫。 */
    void end() {
        driver.end();
    }

    void halt() {
        driver.halt();
    }

    // ------------------------------------------------------------------ 互動模式

    /** @return null = 不用底盤 */
    LiveBase beginLive(Consumer<String> say) {
        if (!on()) {
            return null;
        }
        BaseSpec s = spec();
        String why = driver.begin(s, reason -> say.accept("底盤已停止：" + reason));
        if (why != null) {
            say.accept("底盤不動：" + why);
            return null;
        }
        return new LiveBase(s, prefs.getInt(HFOV, 60), prefs.getBoolean(MIRRORED, false));
    }

    /** 互動模式每一幀的底盤指令。 */
    void drive(float[] cmd) {
        if (cmd != null) {
            driver.drive(cmd[0], cmd[1]);
        }
    }

    // ------------------------------------------------------------------ 回原點與量測

    /** 上一場結束後沒回到原點就開回去。 @return 要說給使用者聽的話；null = 不用動 */
    String home(AtomicBoolean cancel) throws InterruptedException {
        BaseSim last = driver.lastPose();
        if (!on() || last == null || (last.distance() < 0.02f && Math.abs(last.heading) < 3f)) {
            return null;
        }
        String why = driver.begin(spec(), reason -> say.accept("底盤已停止：" + reason));
        if (why != null) {
            return "底盤不動：" + why;
        }
        try {
            boolean ok = BasePlayer.home(driver, cancel);
            if (ok) {
                driver.end();
                driver.forgetPose();
                return "底盤已回到原點";
            }
            return "底盤回原點被中斷";
        } finally {
            driver.end();
        }
    }

    /** 實機量測：轉 ±10°/s、±20°/s，前進後退 0.1 m。結果的建議值自動存進設定。 */
    JSONObject test(Context context, AtomicBoolean cancel, Consumer<String> say) throws Exception {
        BaseSpec s = spec();
        s.angularSign = 1;          // 量測時用 SDK 原本的正負號
        s.radius = Math.max(s.radius, 0.2f);   // 量測會前後走 0.1 m，範圍設 10 cm 時也要走得完
        String why = driver.begin(s, reason -> say.accept("底盤已停止：" + reason));
        if (why != null) {
            return new JSONObject().put("mode", "base-test").put("error", why);
        }
        JSONObject r;
        try {
            r = new BaseCalibration(context, driver).run(cancel);
        } finally {
            driver.end();
            driver.forgetPose();
        }
        JSONObject rec = r.optJSONObject("recommend");
        if (rec != null && !cancel.get() && r.isNull("tripped")) {
            SharedPreferences.Editor e = prefs.edit();
            if (rec.has("angularSign")) {
                e.putInt(TURN_SIGN, rec.getInt("angularSign"));
            }
            if (rec.has("latencyMs")) {
                e.putInt(LATENCY, rec.getInt("latencyMs"));
            }
            e.apply();
            r.put("saved", true);
        }
        return r;
    }

    void release() {
        driver.end();
    }
}
