package com.example.myapplication.ondevice;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 兩種模式的參數（FR-12、FR-14）與「為了在 Kebbi CPU 上跑得動而犧牲的項目」（FR-11）。
 *
 * <p>所有預設值都是【建議】，對應規格書附錄 F 的待決事項（#1 抽幀、#2 延遲目標、#4 BPM、#6 犧牲清單）。
 */
public final class ModeConfig {

    public enum Mode { DANCE, INTERACTIVE }

    public final Mode mode;
    /** 抽幀間隔（ms）。舞蹈：離線分析，可以比即時慢；互動：每次決策的週期。 */
    public long frameIntervalMs;
    /** 送進姿態模型前把畫面縮到最長邊幾像素（MediaPipe Pose Lite 內部本來就縮到 256）。 */
    public int inputMaxSide;
    /** 互動模式：是否像照鏡子一樣左右對調。 */
    public boolean mirror;
    /** 舞蹈模式：BPM 目標上限；超過就放慢影片。 */
    public float targetMaxBpm;
    /** 舞蹈模式：最慢放慢到幾倍（1/minRate 就是 NFR-2 的總耗時倍率上限）。 */
    public float minRate;
    /** 互動模式：指令速度上限（°/s），人就在旁邊，比腳本的 200 保守。 */
    public float liveSpeedCap;
    /** 互動模式：預測往前看多久（ms）＝ 姿態推論耗時 + 馬達起動延遲，執行時用實測推論時間更新。 */
    public long predictHorizonMs;

    private ModeConfig(Mode mode) {
        this.mode = mode;
    }

    public static ModeConfig dance() {
        ModeConfig c = new ModeConfig(Mode.DANCE);
        c.frameIntervalMs = 200;     // 現行預設，規格 FR-1；動作庫規範要 1 秒 1 圈時 125 ms
        c.inputMaxSide = 320;
        c.mirror = false;
        c.targetMaxBpm = 110f;
        c.minRate = 0.83f;           // 1/0.83 ≈ 1.2 → NFR-2 建議上限
        c.liveSpeedCap = 200f;
        c.predictHorizonMs = 0;      // 離線：已知未來，不需要預測，直接依實測延遲提前送
        return c;
    }

    public static ModeConfig interactive() {
        ModeConfig c = new ModeConfig(Mode.INTERACTIVE);
        c.frameIntervalMs = 150;     // 規格建議 100~200 ms
        c.inputMaxSide = 256;
        c.mirror = true;
        c.targetMaxBpm = Float.NaN;
        c.minRate = 1f;
        c.liveSpeedCap = 120f;
        c.predictHorizonMs = 250;    // 初值：推論 ~100 ms（待量測）+ 起動 ~150 ms
        return c;
    }

    /** FR-11：這個模式犧牲/降級了什麼。 */
    public List<String> sacrificed() {
        List<String> s = new ArrayList<>();
        s.add("動作精細度：姿勢量化成動作庫格點（手臂 15~25°、頭 ~6°），不是逐幀連續角度");
        s.add("姿態模型：MediaPipe Pose Lite（最小的模型），輸入縮到 " + inputMaxSide + " px");
        s.add("肩 Z 內收只到 -75°、頭最低 -16°（避開模擬碰撞），比硬限位少");
        if (mode == Mode.DANCE) {
            s.add("即時性：影片先在 Kebbi 上離線分析（可能比片長久），分析結果快取，之後播放不用重算");
            s.add(String.format(Locale.US, "節奏：BPM > %.0f 時影片放慢（最慢 %.2f 倍）", targetMaxBpm, minRate));
            s.add("抽幀 " + frameIntervalMs + " ms：比這更快的動作會被平均掉");
        } else {
            s.add("抽幀 " + frameIntervalMs + " ms、只處理最新一幀（處理不完就丟幀，不排隊）");
            s.add("臉部表情、BPM：互動模式不做");
            s.add(String.format(Locale.US, "速度上限 %.0f°/s（人在旁邊）", liveSpeedCap));
            s.add("預測只是等速外推（打折），突然變向時仍會慢一拍");
        }
        return s;
    }

    public String describe() {
        return String.format(Locale.US, "%s interval=%dms input=%dpx mirror=%s targetBpm=%.0f minRate=%.2f cap=%.0f horizon=%dms",
                mode, frameIntervalMs, inputMaxSide, mirror, targetMaxBpm, minRate, liveSpeedCap, predictHorizonMs);
    }
}
