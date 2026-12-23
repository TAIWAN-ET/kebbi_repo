package com.taiwanet.kebbi.solo.app;

import android.util.Log;

import com.taiwanet.kebbi.solo.BasePlanner;
import com.taiwanet.kebbi.solo.BaseSpec;
import com.taiwanet.kebbi.solo.BaseTimeline;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 在另一條執行緒照 {@link BaseTimeline} 送底盤指令，和 {@link TimelinePlayer} 共用同一個時鐘。
 * 每 {@link BaseSpec#KEEPALIVE_MS} 重送目前的速度，讓看門狗知道播放端還活著。
 */
final class BasePlayer {

    private static final String TAG = "BasePlayer";

    private final BaseDriver driver;
    private Thread thread;
    private volatile Throwable error;
    /** 實際送出比預定晚多少。 */
    final Samples lateMs = new Samples();

    BasePlayer(BaseDriver driver) {
        this.driver = driver;
    }

    /** 兩條執行緒一起讀同一個時鐘時要包一層：mediaClock 會在讀的時候更新自己的狀態。 */
    static TimelinePlayer.Clock shared(TimelinePlayer.Clock clock) {
        return new TimelinePlayer.Clock() {
            @Override
            public synchronized double nowMs() {
                return clock.nowMs();
            }
        };
    }

    /** 開始播放（立刻返回）。 */
    void start(BaseTimeline t, TimelinePlayer.Clock clock, int advanceMs, AtomicBoolean cancel) {
        thread = new Thread(() -> {
            try {
                play(t, clock, advanceMs, cancel);
            } catch (Throwable e) {
                error = e;
                Log.e(TAG, "底盤播放失敗", e);
            } finally {
                driver.halt();
            }
        }, "base-player");
        thread.start();
    }

    /** 等播完。 */
    void join() throws InterruptedException {
        if (thread != null) {
            thread.join();
        }
        if (error != null) {
            Log.w(TAG, "底盤播放中斷：" + error);
        }
    }

    private void play(BaseTimeline t, TimelinePlayer.Clock clock, int advanceMs, AtomicBoolean cancel)
            throws InterruptedException {
        int c = 0;
        float v = 0f, w = 0f;
        long lastSent = 0;
        while (!cancel.get() && driver.tripped() == null) {
            double now = clock.nowMs() + advanceMs;
            boolean changed = false;
            while (c < t.cmds.size() && t.cmds.get(c).tMs <= now) {
                BaseTimeline.Cmd x = t.cmds.get(c++);
                lateMs.add(now - x.tMs);
                v = x.v;
                w = x.w;
                changed = true;
            }
            long wall = System.nanoTime() / 1_000_000L;
            if (changed || ((v != 0f || w != 0f) && wall - lastSent >= BaseSpec.KEEPALIVE_MS)) {
                driver.drive(v, w);
                lastSent = wall;
            }
            if (c >= t.cmds.size() && now - advanceMs >= t.durationMs) {
                return;
            }
            Thread.sleep(20);
        }
    }

    /** 從推算的位置開回原點（佔用呼叫的執行緒）。 @return false = 被取消或緊急停止 */
    static boolean home(BaseDriver driver, AtomicBoolean cancel) throws InterruptedException {
        BaseSpec show = driver.spec();
        BaseTimeline h = BasePlanner.home(driver.pose(), show);
        if (!h.moves()) {
            return true;
        }
        driver.useSpec(BasePlanner.homeSpec(show));
        try {
            BasePlayer p = new BasePlayer(driver);
            p.start(h, TimelinePlayer.systemClock(), 0, cancel);
            p.join();
        } finally {
            driver.useSpec(show);
        }
        return !cancel.get() && driver.tripped() == null;
    }
}
