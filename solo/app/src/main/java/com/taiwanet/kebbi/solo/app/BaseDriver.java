package com.taiwanet.kebbi.solo.app;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.util.Log;

import com.nuwarobotics.lib.action.manager.NuwaRobotManager;
import com.nuwarobotics.service.agent.NuwaRobotAPI;
import com.nuwarobotics.service.agent.RobotEventCallback;
import com.taiwanet.kebbi.solo.BaseGuard;
import com.taiwanet.kebbi.solo.BaseSim;
import com.taiwanet.kebbi.solo.BaseSpec;

/**
 * 底盤的最小封裝與安全機制（FR-15）。和 {@link KebbiDriver} 分開，底盤沒開時完全不碰輪子。
 *
 * <ul>
 *   <li>每個指令都經過 {@link BaseGuard}（速度上限、移動範圍、煞車距離）。</li>
 *   <li>看門狗：超過 {@link BaseSpec#watchdogMs} 沒有新指令就停。女媧 SDK 的 move/turn 會不會自己停沒有寫，所以不依賴它。</li>
 *   <li>離地（drop 感測器）或摸頭、摸手 → 立刻停，這一場不再動。</li>
 *   <li>插著電源時 Kebbi 會自己鎖輪（SDK 文件），這時不解鎖、不動。</li>
 *   <li>開始時 unlockWheel，結束時停車並 lockWheel。</li>
 * </ul>
 */
final class BaseDriver {

    private static final String TAG = "BaseDriver";

    interface Listener {
        void onStop(String reason);
    }

    private final Context context;
    private BaseSpec spec;
    private BaseGuard guard;
    private final long origin = System.nanoTime();
    private final Object lock = new Object();
    private volatile boolean active;
    private volatile long lastDriveMs;
    private float sentV, sentW;
    private Thread watchdog;
    private Listener listener = r -> { };
    /** 上一場結束時推算的位置；「回休息姿勢」用它開回原點。 */
    private BaseSim lastPose;

    private final RobotEventCallback events = new RobotEventCallback() {
        @Override
        public void onDropSensorEvent(int value) {
            if (value != 0) {
                emergency("離地或前方懸空（drop 感測器）");
            }
        }

        @Override
        public void onTouchEvent(int type, int touch) {
            if (touch == 1) {
                emergency("被摸了一下（觸碰感測器）");
            }
        }
    };

    BaseDriver(Context context, BaseSpec spec) {
        this.context = context.getApplicationContext();
        this.spec = spec.copy().sane();
        this.guard = new BaseGuard(this.spec);
    }

    static boolean sdkReady() {
        try {
            return NuwaRobotAPI.getInst() != null;
        } catch (RuntimeException | LinkageError e) {
            return false;
        }
    }

    /** 為什麼現在不能動；null = 可以。 */
    String blocked() {
        if (!sdkReady()) {
            return "沒有連到 Kebbi";
        }
        if (charging()) {
            return "插著電源（Kebbi 會鎖輪），拔掉電源線才能用底盤";
        }
        return null;
    }

    private boolean charging() {
        Intent battery = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        return battery != null && battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
    }

    /** 毫秒，和指令時間同一個時鐘（從建立這個物件起算）。 */
    long nowMs() {
        return (System.nanoTime() - origin) / 1_000_000L;
    }

    /** 開始一場：解鎖輪子、開感測器、啟動看門狗。之後的指令以 spec 檢查。 @return 不能動的原因，null = 已開始 */
    String begin(BaseSpec forShow, Listener onStop) {
        String why = blocked();
        if (why != null) {
            return why;
        }
        synchronized (lock) {
            spec = forShow.copy().sane();
            BaseGuard g = new BaseGuard(spec);
            if (lastPose != null) {
                g.resume(at(lastPose));
            }
            guard = g;
            listener = onStop == null ? r -> { } : onStop;
            active = true;
            lastDriveMs = nowMs();
        }
        NuwaRobotAPI api = NuwaRobotAPI.getInst();
        try {
            NuwaRobotManager.getInstance().registerListener(events);
        } catch (RuntimeException e) {
            Log.w(TAG, "註冊感測器事件失敗", e);
        }
        api.requestSensor(NuwaRobotAPI.SENSOR_DROP | NuwaRobotAPI.SENSOR_TOUCH);
        api.unlockWheel();
        startWatchdog();
        return null;
    }

    /** 把上一場推算的位置搬到現在的時鐘。 */
    private BaseSim at(BaseSim p) {
        BaseSim s = new BaseSim(spec);
        s.tMs = nowMs();
        s.x = p.x;
        s.y = p.y;
        s.heading = p.heading;
        return s;
    }

    /**
     * 送速度（經過安全檢查）。同樣的速度重送只更新看門狗。
     *
     * @return 實際送出的 {v, w}
     */
    float[] drive(float v, float w) {
        synchronized (lock) {
            if (!active) {
                return new float[]{0f, 0f};
            }
            long now = nowMs();
            float[] ok = guard.gate(now, v, w);
            lastDriveMs = now;
            send(ok[0], ok[1]);
            return ok;
        }
    }

    private void send(float v, float w) {
        NuwaRobotAPI api = NuwaRobotAPI.getInst();
        if (api == null) {
            return;
        }
        float mv = BaseSpecClamp.linear(v * spec.linearSign), mw = BaseSpecClamp.angular(w * spec.angularSign);
        // move 與 turn 各自獨立；兩個都送才會同時前進加轉向
        if (mv != sentV || mv == 0f) {
            api.move(mv);
        }
        if (mw != sentW || mw == 0f) {
            api.turn(mw);
        }
        sentV = mv;
        sentW = mw;
    }

    /** 停車（不結束這一場）。 */
    void halt() {
        synchronized (lock) {
            if (guard != null && active) {
                guard.gate(nowMs(), 0f, 0f);
            }
            send(0f, 0f);
        }
    }

    /** 緊急停止：停車，這一場不再接受移動。可以從任何執行緒呼叫。 */
    void emergency(String reason) {
        Log.w(TAG, "底盤緊急停止：" + reason);
        Listener l;
        synchronized (lock) {
            if (guard != null) {
                guard.trip(reason);
            }
            send(0f, 0f);
            l = listener;
        }
        l.onStop(reason);
    }

    /** 被緊急停止的原因；null = 沒有。 */
    String tripped() {
        synchronized (lock) {
            return guard == null ? null : guard.tripped();
        }
    }

    /** 推算的現在位置（沒有里程計，只依送出的指令）。 */
    BaseSim pose() {
        synchronized (lock) {
            return guard.at(nowMs()).copy();
        }
    }

    BaseSpec spec() {
        return spec;
    }

    /** 這一場中途換限制（例如回原點時可以轉到任何方向），位置接著算。 */
    void useSpec(BaseSpec next) {
        synchronized (lock) {
            BaseSim here = guard.at(nowMs()).copy();
            String trip = guard.tripped();
            spec = next.copy().sane();
            guard = new BaseGuard(spec);
            guard.resume(here);
            if (trip != null) {
                guard.trip(trip);
            }
        }
    }

    /** 結束這一場：停車、鎖輪、關感測器。被緊急停止過的位置不保留（不知道被移到哪裡）。 */
    void end() {
        synchronized (lock) {
            if (!active) {
                return;
            }
            active = false;
            send(0f, 0f);
            lastPose = guard.tripped() == null ? guard.at(nowMs()).copy() : null;
        }
        if (watchdog != null) {
            watchdog.interrupt();
        }
        NuwaRobotAPI api = NuwaRobotAPI.getInst();
        if (api != null) {
            api.move(0f);
            api.turn(0f);
            api.lockWheel();
            api.stopSensor(NuwaRobotAPI.SENSOR_DROP | NuwaRobotAPI.SENSOR_TOUCH);
        }
        try {
            NuwaRobotManager.getInstance().unregisterListener(events);
        } catch (RuntimeException e) {
            Log.w(TAG, "取消感測器事件失敗", e);
        }
    }

    /** 上一場結束的位置離原點多遠（m）與偏幾度；沒有紀錄是 null。 */
    BaseSim lastPose() {
        return lastPose;
    }

    /** 回到原點後呼叫：之後以這裡為原點。 */
    void forgetPose() {
        lastPose = null;
    }

    boolean active() {
        return active;
    }

    private void startWatchdog() {
        watchdog = new Thread(() -> {
            try {
                while (active) {
                    Thread.sleep(50);
                    if (active && nowMs() - lastDriveMs > spec.watchdogMs && (sentV != 0f || sentW != 0f)) {
                        Log.w(TAG, "看門狗：" + spec.watchdogMs + " ms 沒有新指令，停車");
                        halt();
                    }
                }
            } catch (InterruptedException ignored) {
                // 結束
            }
        }, "base-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }

    /** SDK 的硬上限；即使 spec 被改壞也不會超過。 */
    private static final class BaseSpecClamp {
        static float linear(float v) {
            return Math.max(-BaseSpec.SDK_MAX_LINEAR, Math.min(BaseSpec.SDK_MAX_LINEAR, v));
        }

        static float angular(float w) {
            return Math.max(-BaseSpec.SDK_MAX_ANGULAR, Math.min(BaseSpec.SDK_MAX_ANGULAR, w));
        }
    }
}
