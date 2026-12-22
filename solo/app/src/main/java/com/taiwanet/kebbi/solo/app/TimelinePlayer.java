package com.taiwanet.kebbi.solo.app;

import android.media.MediaPlayer;
import android.media.MediaTimestamp;

import com.taiwanet.kebbi.solo.Timeline;

import java.util.concurrent.atomic.AtomicBoolean;

/** 照時間軸送馬達指令與換臉。{@link #run} 佔用呼叫的執行緒直到播完或取消。 */
final class TimelinePlayer {

    interface Clock {
        /** 時間軸上的現在（ms）。 */
        double nowMs();
    }

    /** 從呼叫的當下開始計時。 */
    static Clock systemClock() {
        long start = System.nanoTime();
        return () -> (System.nanoTime() - start) / 1e6;
    }

    /**
     * 跟著影片或音樂的播放位置走。播放器的時間偶爾會跳，所以平常用系統時鐘推進，
     * 每 200 ms 對一次時：差得少就慢慢修，差超過 80 ms（例如卡頓）才直接跳過去。
     */
    static Clock mediaClock(MediaPlayer player, float rate) {
        return new Clock() {
            private final long created = System.nanoTime();
            private double anchorMedia;
            /** 0 = 還沒真的開始播。 */
            private long anchorNano;
            private long checked;

            @Override
            public double nowMs() {
                long now = System.nanoTime();
                if (anchorNano == 0) {
                    double media = position(player, now);
                    if (media <= 0) {
                        if (now - created > START_TIMEOUT_NS) {
                            throw new IllegalStateException("影音沒有開始播放");
                        }
                        return 0;
                    }
                    anchorMedia = media;
                    anchorNano = checked = now;
                } else if (now - checked > 200_000_000L && player.isPlaying()) {    // 播完之後靠系統時鐘走完剩下的動作
                    checked = now;
                    double media = position(player, now), predicted = predict(now);
                    anchorMedia = Math.abs(media - predicted) > 80 ? media : predicted + 0.2 * (media - predicted);
                    anchorNano = now;
                }
                return predict(now) / rate;
            }

            private double predict(long now) {
                return anchorMedia + (now - anchorNano) / 1e6 * rate;
            }
        };
    }

    private static double position(MediaPlayer p, long now) {
        MediaTimestamp t = p.getTimestamp();
        return t != null && t.getMediaClockRate() > 0f
                ? t.getAnchorMediaTimeUs() / 1000.0 + (now - t.getAnchorSytemNanoTime()) / 1e6 * t.getMediaClockRate()
                : p.getCurrentPosition();
    }

    private static final long START_TIMEOUT_NS = 5_000_000_000L;

    private final KebbiDriver driver;
    /** 指令比預定晚多少、一次 ctlMotor 花多久。 */
    final Samples lateMs = new Samples(), callMs = new Samples();

    TimelinePlayer(KebbiDriver driver) {
        this.driver = driver;
    }

    /** @param advanceMs 整體提早多少送出（正值 = 機器人更早動） @return false = 被取消（馬達已停住） */
    boolean run(Timeline t, Clock clock, int advanceMs, AtomicBoolean cancel) throws InterruptedException {
        int c = 0, f = 0;
        while (!cancel.get()) {
            double now = clock.nowMs() + advanceMs;
            while (c < t.cmds.size() && t.cmds.get(c).tMs <= now) {
                Timeline.Cmd x = t.cmds.get(c++);
                lateMs.add(now - x.tMs);
                long t0 = System.nanoTime();
                driver.motor(x.motor, x.deg, x.speed);
                callMs.since(t0);
            }
            while (f < t.faces.size() && t.faces.get(f).tMs <= now) {
                driver.face(t.faces.get(f++).expression);
            }
            if (now - advanceMs >= t.durationMs) {
                return true;
            }
            double next = t.durationMs + advanceMs;
            if (c < t.cmds.size()) {
                next = Math.min(next, t.cmds.get(c).tMs);
            }
            if (f < t.faces.size()) {
                next = Math.min(next, t.faces.get(f).tMs);
            }
            Thread.sleep((long) Math.max(1, Math.min(20, next - now)));
        }
        driver.hold();
        return false;
    }
}
