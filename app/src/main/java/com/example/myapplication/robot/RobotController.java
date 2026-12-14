package com.example.myapplication.robot;

import android.content.Context;

import com.example.myapplication.model.RobotCommand;
import com.nuwarobotics.lib.action.ApiManager;
import com.nuwarobotics.lib.action.manager.NuwaRobotManager;
import com.nuwarobotics.lib.action.manager.NuwaVoiceManager;
import com.nuwarobotics.service.agent.NuwaRobotAPI;
import com.nuwarobotics.service.facecontrol.IonCompleteListener;
import com.nuwarobotics.service.facecontrol.UnityFaceManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Kebbi 機器人控制封裝。
 *
 * <p>用途：把「Nuwa SDK 初始化、motion 播放/停止、TTS、歸位、
 * 頭部/手部極限測試、跳舞時馬達範圍追蹤」全部集中在這裡，
 * 讓 {@link com.example.myapplication.MainActivity} 只負責 UI 與流程編排。
 *
 * <p>誰會呼叫它：
 * {@link com.example.myapplication.MainActivity} 在初始化、歸位、測試極限、播放舞蹈、停止動作時呼叫。
 *
 * <p>不負責什麼：
 * 不處理影片分析（由 {@link com.example.myapplication.analysis.PoseAnalyzer} / MediaPipe 負責），
 * 不做資料序列化（由 {@link com.example.myapplication.io.PoseIO} 負責），
 * 不知道任何人體姿勢資料（只有機器人動作指令）。
 */
public class RobotController {

    /**
     * 狀態更新回呼，供 UI 顯示進度。
     */
    public interface StatusListener {
        void onStatus(String message);
    }

    /** 歸位動作名稱關鍵字。 */
    private static final String HOME_MOTION_KEYWORD = "home";
    // 直接馬達控制測試參數
    private static final float HEAD_STEP_DEG = 5f;
    private static final float HEAD_YAW_MAX_DEG = 90f;
    private static final float HEAD_PITCH_MAX_DEG = 30f;
    /**
     * 直接馬達控制的預設速度（度/秒）。
     *
     * <p><b>單位是速度，不是時間。</b>官方 API 是
     * {@code ctlMotor(int motor, float degree, float speed)}，
     * SDK 內部呼叫 {@code setSpeedInDegreePerSec}。
     * 舊版這裡叫 {@code MOTOR_DURATION_S = 1.5f} 並當成「花 1.5 秒移動」傳入，
     * 實際意思是「每秒 1.5 度」—— 轉 90 度要 60 秒，
     * 但迴圈只等 2 秒就讀角度，於是每一步都被誤判成「卡住」。
     * 之前量到的頭部極限值（yaw 90 / pitch 30）因此並不可信，需要重測。
     */
    private static final float MOTOR_SPEED_DEG_PER_SEC = 45f;
    /** 馬達抵達後的額外安定時間（毫秒），涵蓋 AIDL 往返與機構回彈。 */
    private static final long MOTOR_SETTLE_MS = 400L;
    /** 單一姿勢最長等待時間（毫秒），避免估算失準時卡住播放迴圈。 */
    private static final long MAX_POSE_WAIT_MS = 1500L;
    private static final float MOTOR_STALL_THRESHOLD_DEG = 0.5f;
    // 跳舞播放時追蹤範圍的馬達
    private static final int[] TRACKED_MOTORS = {
            RobotMotor.NECK_Y,
            RobotMotor.NECK_Z,
            RobotMotor.RIGHT_SHOULDER_Z,
            RobotMotor.RIGHT_SHOULDER_Y,
            RobotMotor.RIGHT_SHOULDER_X,
            RobotMotor.RIGHT_ELBOW_Y,
            RobotMotor.LEFT_SHOULDER_Z,
            RobotMotor.LEFT_SHOULDER_Y,
            RobotMotor.LEFT_SHOULDER_X,
            RobotMotor.LEFT_ELBOW_Y,
    };

    private final ApiManager apiManager;
    private final NuwaRobotManager robotManager;
    private final NuwaVoiceManager voiceManager;
    // 不是 final：emergencyStop() 會把跑到一半的測試整個丟掉，換一個新的執行緒池
    private volatile ExecutorService executorService;
    /** measureMotorResponse 的輪詢迴圈看這個旗標提早結束（它跑在 ScriptServer 的執行緒上）。 */
    private volatile boolean motorTestAbort;
    /** 跳舞播放時追蹤的馬達範圍。 */
    private List<MotorExtremes> extremes;
    /**
     * 每顆馬達最後一次下令的角度。
     *
     * <p>用來估算「這次要轉多少度、需要等多久」。
     * 不用 {@code getMotorPresentPositionInDegree} 是因為那是同步 AIDL 呼叫，
     * 一個姿勢六顆馬達就要六次 IPC 往返，會拖慢逐幀模仿。
     */
    // 腳本播放執行緒和 UI 觸發的測試可能同時寫入，用 ConcurrentHashMap
    private final java.util.Map<Integer, Float> lastCommandedDegree =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 這次播放是否已經把 Kebbi 的臉（Unity 畫面）叫到最上層。 */
    private volatile boolean faceShown;
    /** 臉部動畫播完的回呼；不需要做事，但不傳 null 給 AIDL。 */
    private final IonCompleteListener.Stub faceDoneListener = new IonCompleteListener.Stub() {
        @Override
        public void onComplete(String face) {
        }
    };
    /** 動作播放間隔（毫秒），由 UI 調整。 */
    private int motionStepMs = 1200;

    /**
     * 初始化 Nuwa SDK。
     *
     * <p>順序必須固定：先 ApiManager.init，再 NuwaRobotManager / NuwaVoiceManager。
     *
     * @param context Activity 或 Application Context
     */
    public RobotController(Context context) {
        apiManager = ApiManager.getInstance().init(context, context.getPackageName());
        robotManager = NuwaRobotManager.getInstance().init(context);
        voiceManager = NuwaVoiceManager.getInstance().init(context);
        executorService = Executors.newSingleThreadExecutor();
    }

    private static RobotController shared;
    private static int sharedRefs;

    /**
     * 取得 App 內共用的 RobotController（參考計數）。
     *
     * <p>MainActivity 與單機模式（OnDeviceActivity）可能同時存在；Nuwa SDK 的 ApiManager 是單例，
     * 各自 new 一個再各自 release 會把對方的連線也關掉。第一個呼叫者的 context 用來初始化 SDK（和以前一樣）。
     */
    public static synchronized RobotController acquireShared(Context context) {
        if (shared == null) {
            shared = new RobotController(context);
            sharedRefs = 0;
        }
        sharedRefs++;
        return shared;
    }

    /** 對應 {@link #acquireShared}；最後一個使用者離開時才真的 release SDK。 */
    public static synchronized void releaseShared() {
        sharedRefs--;
        if (sharedRefs <= 0 && shared != null) {
            shared.release();
            shared = null;
            sharedRefs = 0;
        }
    }

    /**
     * 檢查 Nuwa 機器人 SDK 是否已初始化完成。
     *
     * @return 已初始化回傳 true
     */
    public boolean isReady() {
        return robotManager != null && robotManager.isInit();
    }

    /**
     * 釋放 Nuwa SDK 資源並關閉內部執行緒池。
     */
    public void release() {
        if (apiManager != null && apiManager.isInit()) {
            apiManager.release();
        }
        executorService.shutdownNow();
    }

    /**
     * 取得機器人內建 motion 清單。
     *
     * @return motion 名稱列表；SDK 未就緒時可能為 null
     */
    public List<String> getMotionList() {
        return robotManager != null ? robotManager.getMotionList() : null;
    }

    /**
     * 設定動作播放間隔（毫秒）。
     *
     * @param motionStepMs UI 上的間隔值
     */
    public void setMotionStepMs(int motionStepMs) {
        this.motionStepMs = motionStepMs;
    }

    /**
     * 播放指定 motion。
     *
     * @param name motion 名稱
     * @param loop 是否循環播放
     */
    public void motionPlay(String name, boolean loop) {
        robotManager.motionPlay(name, loop);
    }

    /**
     * 停止當前 motion 與 TTS。
     */
    public void stopAll() {
        if (robotManager != null && robotManager.isInit()) {
            robotManager.motionStop(true);
        }
        if (voiceManager != null && voiceManager.isInit()) {
            voiceManager.stopTTS();
        }
    }

    /**
     * 緊急停止：馬上停在目前的姿勢，不等上一個動作做完。
     *
     * <p>ctlMotor 下的是「目標角度」，馬達會一路轉到目標才停；只停止送新指令（舊版的停止）
     * 的話，慢速的那一步還是會做完。所以這裡：
     * <ol>
     *   <li>停掉內建 motion / TTS；</li>
     *   <li>中斷跑到一半的極限測試、歸位（丟掉整個執行緒池，換新的）、馬達延遲量測；</li>
     *   <li>讀每顆馬達現在的角度，把目標改成「現在的位置」，用最快速度送出 —— 馬達就停在原地。</li>
     * </ol>
     * 立刻返回，第 3 步在背景執行緒做（AIDL 讀角度是同步呼叫，不放在 UI 執行緒）。
     */
    public void emergencyStop() {
        stopAll();
        motorTestAbort = true;
        ExecutorService old = executorService;
        executorService = Executors.newSingleThreadExecutor();
        old.shutdownNow();
        Thread freezer = new Thread(() -> {
            try {
                // 等被中斷的任務真的結束，免得它在凍結之後又送出一個指令
                old.awaitTermination(300, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            holdCurrentPosition();
        }, "EmergencyStop");
        freezer.start();
    }

    /** 把每顆馬達的目標改成目前角度（最快速度），讓轉到一半的馬達停在原地。 */
    public void holdCurrentPosition() {
        NuwaRobotAPI api = isReady() ? NuwaRobotAPI.getInst() : null;
        if (api == null) {
            return;
        }
        for (int motorId : TRACKED_MOTORS) {
            try {
                float deg = api.getMotorPresentPositionInDegree(motorId);
                if (Float.isNaN(deg)) {
                    continue;
                }
                api.ctlMotor(motorId, deg, RobotMapper.maxSpeedFor(motorId));
                lastCommandedDegree.put(motorId, deg);
            } catch (Exception ignored) {
                // 單顆讀不到就跳過，其他馬達照樣停
            }
        }
    }

    /**
     * 讓機器人回到歸位（中性姿勢）。
     *
     * <p>優先尋找名稱包含 "home" 的 motion 播放；若找不到，
     * 則用直接馬達控制把 {@link #TRACKED_MOTORS} 全部移回 0°，確保一定能歸位
     * （可作為關機前的結尾動作）。一律先停止當前動作。
     *
     * @param onStatus 狀態回呼
     */
    public void home(StatusListener onStatus) {
        if (!isReady()) {
            onStatus.onStatus("Nuwa robot SDK is not ready");
            return;
        }

        // Step1：停止當前動作
        robotManager.motionStop(true);

        // Step2：尋找歸位 motion
        List<String> motions = getMotionList();
        String homeMotion = null;
        if (motions != null) {
            for (String motion : motions) {
                if (motion.toLowerCase().contains(HOME_MOTION_KEYWORD)) {
                    homeMotion = motion;
                    break;
                }
            }
        }

        // Step3：有 home motion 就播放它
        if (homeMotion != null) {
            onStatus.onStatus("Returning to home: " + homeMotion);
            try {
                robotManager.motionPlay(homeMotion, false);
                Thread.sleep(motionStepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            onStatus.onStatus("Home done");
            return;
        }

        // Step4：沒有 home motion，改用直接馬達控制全部歸 0°
        NuwaRobotAPI api = NuwaRobotAPI.getInst();
        if (api == null) {
            onStatus.onStatus("No home motion found, stopped");
            return;
        }
        onStatus.onStatus("Returning all motors to 0 deg");
        executorService.execute(() -> {
            for (int motorId : TRACKED_MOTORS) {
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                try {
                    // 全部先送出（ctlMotor 是非同步），再一起等，馬達才會同時歸位
                    api.ctlMotor(motorId, 0f, MOTOR_SPEED_DEG_PER_SEC);
                    lastCommandedDegree.put(motorId, 0f);
                } catch (Exception e) {
                    onStatus.onStatus("Motor " + motorId + " failed: " + e.getMessage());
                }
            }
            try {
                // 最壞情況是從最大角度歸零，用 90 度估上限
                Thread.sleep(travelMs(90f, MOTOR_SPEED_DEG_PER_SEC) + MOTOR_SETTLE_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            onStatus.onStatus("Home done (all motors to 0 deg)");
        });
    }

    /**
     * 測試機器人頭部轉動極限（直接馬達控制）。
     *
     * <p>用 NuwaRobotAPI 直接以 ctlMotor 逐度移動頭部 yaw（MOTOR_NECK_Z）
     * 從 0° 每次 +5° 到 90°，再測 pitch（MOTOR_NECK_Y）到 30°。
     * 刻意掃過官方範圍（NECK_Z ±31°、NECK_Y ±20°），用「卡住」確認實機極限。
     * 每一步讀回實際角度（getMotorPresentPositionInDegree）記錄誤差與卡住情形，
     * 最後回到 0°。若取不到 NuwaRobotAPI 實例則退回內建 head motion 測試。
     *
     * @param onStatus 狀態回呼
     */
    public void testHeadTurningLimits(StatusListener onStatus) {
        if (!isReady()) {
            onStatus.onStatus("Nuwa robot SDK is not ready");
            return;
        }

        NuwaRobotAPI api = NuwaRobotAPI.getInst();
        if (api == null) {
            testHeadMotionsFallback(onStatus);
            return;
        }

        onStatus.onStatus("Testing head limits (direct motor)");
        executorService.execute(() -> {
            StringBuilder results = new StringBuilder();
            results.append("=== Head Limits (direct motor) ===\n");

            // Step1：測試頭部 yaw（左右轉，NECK_Z）：0 -> +90，每次 +5
            results.append("-- NECK_Z (yaw) --\n");
            boolean stalled = sweepMotor(api, NuwaRobotAPI.MOTOR_NECK_Z,
                    HEAD_YAW_MAX_DEG, results, onStatus);
            if (stalled) {
                results.append(">> 偵測到卡住（連續 3 步實際角度幾乎沒動）\n");
            }

            if (Thread.currentThread().isInterrupted()) {
                return;  // 被 emergencyStop 中斷：不要再送任何馬達指令
            }
            // Step2：測試頭部 pitch（點頭，NECK_Y）：0 -> +30，每次 +5
            results.append("-- NECK_Y (pitch) --\n");
            sweepMotor(api, NuwaRobotAPI.MOTOR_NECK_Y, HEAD_PITCH_MAX_DEG, results, onStatus);

            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            // Step3：回到原點
            api.ctlMotor(NuwaRobotAPI.MOTOR_NECK_Y, 0f, MOTOR_SPEED_DEG_PER_SEC);
            api.ctlMotor(NuwaRobotAPI.MOTOR_NECK_Z, 0f, MOTOR_SPEED_DEG_PER_SEC);
            lastCommandedDegree.put(NuwaRobotAPI.MOTOR_NECK_Y, 0f);
            lastCommandedDegree.put(NuwaRobotAPI.MOTOR_NECK_Z, 0f);
            results.append("\nReturned to 0 deg");
            String finalResults = results.toString();
            onStatus.onStatus(finalResults);
        });
    }

    /**
     * 以 ctlMotor 從 0° 逐步加到 maxDeg，讀回實際角度記錄誤差與卡住。
     *
     * @param api     NuwaRobotAPI 實例
     * @param motorId 馬達 id（如 MOTOR_NECK_Y）
     * @param maxDeg  最大角度（度）
     * @param results 結果字串累積器
     * @param onStatus 狀態回呼
     * @return 是否發生卡住（連續 3 步實際角度幾乎沒動）
     */
    private boolean sweepMotor(NuwaRobotAPI api, int motorId, float maxDeg,
            StringBuilder results, StatusListener onStatus) {
        boolean stalled = false;
        float prevActual = Float.NaN;
        int noMoveStreak = 0;
        for (float target = 0f; target <= maxDeg + 0.01f; target += HEAD_STEP_DEG) {
            float step = Math.min(target, maxDeg);
            int targetInt = Math.round(step);
            onStatus.onStatus("Head test motor " + motorId + " target " + targetInt + "deg");

            try {
                api.ctlMotor(motorId, step, MOTOR_SPEED_DEG_PER_SEC);
                // 等待時間依「這一步要轉幾度」計算，不再用寫死的 2 秒。
                // 寫死 2 秒配上錯誤的速度單位，正是舊版把「還沒走完」誤判成「卡住」的原因。
                Thread.sleep(travelMs(HEAD_STEP_DEG, MOTOR_SPEED_DEG_PER_SEC) + MOTOR_SETTLE_MS);
                float actual = api.getMotorPresentPositionInDegree(motorId);
                float err = Math.abs(actual - step);
                if (!Float.isNaN(prevActual)
                        && Math.abs(actual - prevActual) < MOTOR_STALL_THRESHOLD_DEG) {
                    noMoveStreak++;
                    if (noMoveStreak >= 3) {
                        stalled = true;
                    }
                } else {
                    noMoveStreak = 0;
                }
                prevActual = actual;
                results.append(String.format(Locale.US,
                        "target=%4.0f actual=%6.1f err=%5.1f%s\n",
                        step, actual, err, stalled ? "  <-- 卡住" : ""));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                results.append(String.format(Locale.US,
                        "target=%4.0f read failed: %s\n", step, e.getMessage()));
            }
        }
        return stalled;
    }

    /**
     * 退回舊方法：找出名稱包含 "head" 的 motion 依序播放並記錄結果。
     *
     * @param onStatus 狀態回呼
     */
    private void testHeadMotionsFallback(StatusListener onStatus) {
        List<String> motions = getMotionList();
        if (motions == null || motions.isEmpty()) {
            onStatus.onStatus("No motion found on this Kebbi");
            return;
        }

        List<String> headMotions = findMotionsByKeyword(motions, "head");
        if (headMotions.isEmpty()) {
            onStatus.onStatus("No head-turning motions found");
            return;
        }

        onStatus.onStatus("Testing head limits: " + headMotions.size() + " motions");
        executorService.execute(() -> {
            StringBuilder results = new StringBuilder();
            results.append("=== Head Turning Limits (motions) ===\n");

            for (int i = 0; i < headMotions.size(); i++) {
                String motionName = headMotions.get(i);
                int stepNumber = i + 1;
                onStatus.onStatus("Head test " + stepNumber + " / " + headMotions.size()
                        + "\nPlaying: " + motionName);

                long startTime = System.currentTimeMillis();
                try {
                    robotManager.motionPlay(motionName, false);
                    Thread.sleep(motionStepMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                long duration = System.currentTimeMillis() - startTime;

                results.append(String.format(Locale.US,
                        "%d. %s — %dms\n", stepNumber, motionName, duration));
            }

            results.append("\nTotal: ").append(headMotions.size()).append(" motions tested");
            String finalResults = results.toString();
            onStatus.onStatus(finalResults);
        });
    }

    /**
     * 測試機器人手部擺動極限。
     *
     * <p>找出所有名稱包含 "hand" 或 "wave" 的 motion，依序播放並記錄結果，
     * 讓使用者觀察手部擺動的最大範圍與時間。
     *
     * @param onStatus 狀態回呼
     */
    public void testHandWavingLimits(StatusListener onStatus) {
        if (!isReady()) {
            onStatus.onStatus("Nuwa robot SDK is not ready");
            return;
        }

        List<String> motions = getMotionList();
        if (motions == null || motions.isEmpty()) {
            onStatus.onStatus("No motion found on this Kebbi");
            return;
        }

        List<String> handMotions = findMotionsByKeyword(motions, "hand");
        List<String> waveMotions = findMotionsByKeyword(motions, "wave");
        List<String> allHandMotions = new ArrayList<>(handMotions);
        for (String m : waveMotions) {
            if (!allHandMotions.contains(m)) {
                allHandMotions.add(m);
            }
        }

        if (allHandMotions.isEmpty()) {
            onStatus.onStatus("No hand/waving motions found");
            return;
        }

        onStatus.onStatus("Testing hand limits: " + allHandMotions.size() + " motions");
        executorService.execute(() -> {
            StringBuilder results = new StringBuilder();
            results.append("=== Hand Waving Limits ===\n");

            for (int i = 0; i < allHandMotions.size(); i++) {
                String motionName = allHandMotions.get(i);
                int stepNumber = i + 1;
                onStatus.onStatus("Hand test " + stepNumber + " / " + allHandMotions.size()
                        + "\nPlaying: " + motionName);

                long startTime = System.currentTimeMillis();
                try {
                    robotManager.motionPlay(motionName, false);
                    Thread.sleep(motionStepMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                long duration = System.currentTimeMillis() - startTime;

                results.append(String.format(Locale.US,
                        "%d. %s — %dms\n", stepNumber, motionName, duration));
            }

            results.append("\nTotal: ").append(allHandMotions.size()).append(" motions tested");
            String finalResults = results.toString();
            onStatus.onStatus(finalResults);
        });
    }

    /**
     * 在 motion 清單中尋找名稱包含關鍵字的 motion。
     *
     * @param motions 機器人內建 motion 清單
     * @param keyword 關鍵字（不區分大小寫）
     * @return 匹配的 motion 名稱列表
     */
    private List<String> findMotionsByKeyword(List<String> motions, String keyword) {
        List<String> result = new ArrayList<>();
        String lowerKeyword = keyword.toLowerCase(Locale.US);
        for (String motion : motions) {
            if (motion.toLowerCase(Locale.US).contains(lowerKeyword)) {
                result.add(motion);
            }
        }
        return result;
    }

    /**
     * 開始追蹤各馬達的角度範圍（在跳舞播放前呼叫）。
     */
    public void beginExtremeTracking() {
        extremes = new ArrayList<>();
        for (int motorId : TRACKED_MOTORS) {
            extremes.add(new MotorExtremes(motorId));
        }
    }

    /**
     * 輪詢所有追蹤馬達的目前角度，記錄各自的最大/最小值。
     *
     * <p>僅在背景執行緒呼叫（播放迴圈內）。
     */
    public void pollExtremes() {
        NuwaRobotAPI api = NuwaRobotAPI.getInst();
        if (api == null || extremes == null) {
            return;
        }
        for (MotorExtremes ex : extremes) {
            try {
                ex.update(api.getMotorPresentPositionInDegree(ex.motorId));
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 擺出一個姿勢（RobotMapper 產出的一組馬達指令）。
     *
     * <p><b>一組指令＝一個姿勢，所以六顆馬達必須同時動。</b>
     * 官方文件明確指出「all functions of Nuwa Robot SDK are async(based on AIDL) design」，
     * {@code ctlMotor} 送出後立刻返回，因此正確做法是
     * <b>先把整組送完，再統一等一次</b>。
     *
     * <p>舊版是「送一顆 → sleep 1.5 秒 → 送下一顆」，
     * 六顆馬達要 9 秒才擺完一個姿勢，而且是先轉脖子、停、再抬左肩、停……
     * 看起來像機械檢測而不是跳舞。
     *
     * <p>等待時間依「這組裡轉最多的那顆馬達」估算：{@code 角度差 / 速度}。
     * 小幅度的動作只等幾十毫秒，逐幀模仿才跟得上。
     *
     * @param commands RobotMapper 產出的指令列表
     * @param onStatus 狀態回呼
     */
    public void executeRobotCommands(List<RobotCommand> commands, StatusListener onStatus) {
        if (!isReady()) {
            onStatus.onStatus("Nuwa robot SDK is not ready");
            return;
        }
        NuwaRobotAPI api = NuwaRobotAPI.getInst();
        if (api == null) {
            onStatus.onStatus("No NuwaRobotAPI instance");
            return;
        }
        if (commands == null || commands.isEmpty()) {
            return;
        }

        // Step1：算出這組裡最慢的那顆馬達需要多久
        long waitMs = 0L;
        StringBuilder summary = new StringBuilder();
        for (RobotCommand cmd : commands) {
            float from = lastCommandedDegree.containsKey(cmd.motorId)
                    ? lastCommandedDegree.get(cmd.motorId)
                    : 0f;
            waitMs = Math.max(waitMs, travelMs(Math.abs(cmd.degree - from), cmd.speedDegPerSec));
            summary.append('M').append(cmd.motorId).append('=')
                    .append(Math.round(cmd.degree)).append("deg ");
        }

        // Step2：整組一次送出，馬達同時開始動
        for (RobotCommand cmd : commands) {
            try {
                api.ctlMotor(cmd.motorId, cmd.degree, cmd.speedDegPerSec);
                lastCommandedDegree.put(cmd.motorId, cmd.degree);
            } catch (Exception e) {
                onStatus.onStatus("Motor " + cmd.motorId + " failed: " + e.getMessage());
            }
        }
        onStatus.onStatus("Pose: " + summary.toString().trim());

        // Step3：整組只等一次
        try {
            Thread.sleep(Math.min(waitMs + MOTOR_SETTLE_MS, MAX_POSE_WAIT_MS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 送出單一馬達指令，立刻返回、不等待。
     *
     * <p>給 {@link DanceScriptPlayer} 用：腳本的時間軸由播放器自己掌控，
     * 這裡只負責把指令交給 SDK（ctlMotor 本身就是非同步的）。
     *
     * @param cmd 馬達指令
     * @return 成功交給 SDK 回傳 true；SDK 未就緒或呼叫失敗回傳 false
     */
    public boolean sendMotorCommand(RobotCommand cmd) {
        if (!isReady()) {
            return false;
        }
        NuwaRobotAPI api = NuwaRobotAPI.getInst();
        if (api == null) {
            return false;
        }
        try {
            api.ctlMotor(cmd.motorId, cmd.degree, cmd.speedDegPerSec);
            lastCommandedDegree.put(cmd.motorId, cmd.degree);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 讓 Kebbi 的臉播放一段表情動畫，立刻返回。
     *
     * <p>給 {@link DanceScriptPlayer} 的換臉事件用（表情來自 PC 端的臉部辨識，名稱見 {@link KebbiFaceMap}）。
     * Kebbi 的臉是 Nuwa 的 Unity 畫面，平常被這個 App 蓋住，所以第一次換臉時先 {@code showUnity()}
     * 把臉叫到前面，播完由 {@link #resetFace()} 收起來。
     *
     * <p>TODO 實機確認：{@code playMotion} 只要臉部服務有連上就回傳 true，名稱錯了也不會報錯，
     * 要在機器人上看臉有沒有變；也要確認 showUnity 會不會擋住播放中的 App 操作。
     *
     * @param face 臉部動畫名稱；空字串＝停掉動畫、回到預設臉
     * @return 成功交給臉部服務回傳 true；SDK 或臉部服務未就緒回傳 false
     */
    public boolean showFace(String face) {
        UnityFaceManager faceManager = UnityFaceManager.getInstance();
        if (!isReady() || faceManager == null || !faceManager.isServiceConnected()) {
            return false;
        }
        try {
            if (!faceShown) {
                faceManager.showUnity();
                faceShown = true;
            }
            if (face == null || face.isEmpty()) {
                return faceManager.stopMotion();
            }
            return faceManager.playMotion(face, faceDoneListener);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 停掉臉部動畫並把臉收起來，回到 App 畫面（腳本播完或被停止時呼叫）。
     */
    public void resetFace() {
        if (!faceShown) {
            return;
        }
        faceShown = false;
        UnityFaceManager faceManager = UnityFaceManager.getInstance();
        if (faceManager == null) {
            return;
        }
        try {
            faceManager.stopMotion();
            faceManager.hideUnity();
        } catch (Exception ignored) {
            // 臉部服務斷線時沒有東西要收
        }
    }

    /**
     * 轉一顆馬達並在機器人端量反應時間（給電腦端 measure_latency.py，經 ScriptServer /motor-test 呼叫）。
     *
     * <p>在機器人上量，而不是讓電腦一直問位置：每次問都多一趟 Wi-Fi，量到的會是網路延遲不是馬達。
     * 會阻塞呼叫的執行緒最多幾秒（ScriptServer 的背景執行緒，可以接受）。
     *
     * <p>回傳 JSON：{@code startDeg}、{@code commandMs}（ctlMotor 本身花多久）、
     * {@code firstMoveMs}（離開起點 1 度）、{@code reachMs}（進到目標 2 度內）、
     * {@code expectedMs}（照速度算的理論時間）、{@code samples}（[毫秒, 角度]，從下指令起算）。
     * 沒動到或沒到位時對應欄位是 null。
     *
     * @return JSON 物件字串
     */
    public String measureMotorResponse(int motorId, float degree, float speedDegPerSec) {
        RobotCommand safe = DanceScriptPlayer.sanitize(new RobotCommand(motorId, degree, speedDegPerSec));
        if (safe == null) {
            return "{\"ok\": false, \"message\": \"motor " + motorId + " is not a mapped motor\"}";
        }
        NuwaRobotAPI api = isReady() ? NuwaRobotAPI.getInst() : null;
        if (api == null) {
            return "{\"ok\": false, \"message\": \"Nuwa robot SDK is not ready\"}";
        }
        final float moveThresholdDeg = 1f;
        final float reachThresholdDeg = 2f;
        final long pollMs = 10L;

        motorTestAbort = false;
        float startDeg = api.getMotorPresentPositionInDegree(motorId);
        long expectedMs = travelMs(Math.abs(safe.degree - startDeg), safe.speedDegPerSec);
        long timeoutMs = expectedMs * 2 + 2000L;

        long t0 = System.nanoTime();
        api.ctlMotor(motorId, safe.degree, safe.speedDegPerSec);
        lastCommandedDegree.put(motorId, safe.degree);
        long commandMs = (System.nanoTime() - t0) / 1_000_000L;

        Long firstMoveMs = null;
        Long reachMs = null;
        StringBuilder samples = new StringBuilder();
        long lastSampleMs = -1000L;
        try {
            while (true) {
                long ms = (System.nanoTime() - t0) / 1_000_000L;
                if (ms > timeoutMs || motorTestAbort) {
                    break;
                }
                float deg = api.getMotorPresentPositionInDegree(motorId);
                if (firstMoveMs == null && Math.abs(deg - startDeg) >= moveThresholdDeg) {
                    firstMoveMs = ms;
                }
                if (reachMs == null && Math.abs(deg - safe.degree) <= reachThresholdDeg) {
                    reachMs = ms;
                }
                // 取樣點最多約每 30ms 一個，回傳不會太大
                if (ms - lastSampleMs >= 30L) {
                    if (samples.length() > 0) {
                        samples.append(", ");
                    }
                    samples.append(String.format(Locale.US, "[%d, %.1f]", ms, deg));
                    lastSampleMs = ms;
                }
                if (reachMs != null && ms - reachMs > 300L) {
                    break;  // 到位後再多看一下有沒有過衝
                }
                Thread.sleep(pollMs);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return String.format(Locale.US,
                "{\"ok\": true, \"motor\": %d, \"targetDeg\": %.1f, \"speed\": %.1f, \"startDeg\": %.1f,"
                        + " \"commandMs\": %d, \"firstMoveMs\": %s, \"reachMs\": %s, \"expectedMs\": %d,"
                        + " \"samples\": [%s]}",
                motorId, safe.degree, safe.speedDegPerSec, startDeg, commandMs,
                firstMoveMs, reachMs, expectedMs, samples);
    }

    // ------------------------------------------------------------------
    // 實機量測：內建 motion 取樣、腳本播放時的角度軌跡（給 PC 端和模擬對照）
    // ------------------------------------------------------------------

    /** 取樣間隔（毫秒）。一次讀 10 顆馬達是 10 次同步 AIDL，實際間隔可能比這長，看回傳的時間戳。 */
    private static final long SAMPLE_INTERVAL_MS = 20L;
    /** 內建 motion 最長取樣多久（毫秒）。 */
    private static final long MOTION_SAMPLE_TIMEOUT_MS = 30_000L;
    /** 軌跡最多存幾筆（約 10 分鐘），避免忘了停把記憶體吃光。 */
    private static final int MAX_TRACE_ROWS = 30_000;

    private final Object traceLock = new Object();
    private final List<float[]> traceRows = new ArrayList<>();
    private volatile Thread traceThread;

    /** @return 每顆馬達（{@link #TRACKED_MOTORS} 的順序，id 1~10）的 id，JSON 陣列字串 */
    public static String trackedMotorsJson() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < TRACKED_MOTORS.length; i++) {
            sb.append(i == 0 ? "" : ", ").append(TRACKED_MOTORS[i]);
        }
        return sb.append(']').toString();
    }

    /** 讀一列：[時間(ms，nanoTime/1e6), 10 顆馬達角度]。讀不到的馬達填 NaN。 */
    private static float[] readRow(NuwaRobotAPI api, long ms) {
        float[] row = new float[TRACKED_MOTORS.length + 1];
        row[0] = ms;
        for (int i = 0; i < TRACKED_MOTORS.length; i++) {
            try {
                row[i + 1] = api.getMotorPresentPositionInDegree(TRACKED_MOTORS[i]);
            } catch (Exception e) {
                row[i + 1] = Float.NaN;
            }
        }
        return row;
    }

    private static void appendRow(StringBuilder sb, float[] row, long originMs) {
        sb.append('[').append((long) row[0] - originMs);
        for (int i = 1; i < row.length; i++) {
            sb.append(", ");
            sb.append(Float.isNaN(row[i]) ? "null" : String.format(Locale.US, "%.1f", row[i]));
        }
        sb.append(']');
    }

    private static long clockMs() {
        return System.nanoTime() / 1_000_000L;
    }

    /**
     * 播放一個內建 motion，播放期間每 {@link #SAMPLE_INTERVAL_MS} 讀一次 10 顆馬達角度，播完回傳。
     *
     * <p>結束判斷（SDK 的播完回呼要註冊一整個 RobotEventListener，這裡用輪詢）：
     * 動過之後連續 {@link #STILL_MS} 毫秒所有馬達都不動，或超過 SDK 報的總長 + 1 秒，或 30 秒上限。
     * 會阻塞呼叫的執行緒（ScriptServer 的背景執行緒）；emergencyStop() 可以中斷。
     *
     * @return JSON：name、durationMs（從下指令到最後一次有動）、reportedDuration（SDK 的 motionTotalDuration 原始值）、
     *         motors、samples [[ms, d1..d10]]（ms 從下指令起算）
     */
    public String playMotionAndSample(String name) {
        NuwaRobotAPI api = isReady() ? NuwaRobotAPI.getInst() : null;
        if (api == null) {
            return "{\"ok\": false, \"message\": \"Nuwa robot SDK is not ready\"}";
        }
        List<String> motions = getMotionList();
        if (motions == null || !motions.contains(name)) {
            return "{\"ok\": false, \"message\": " + quoteJson("unknown motion: " + name) + "}";
        }
        motorTestAbort = false;
        List<float[]> rows = new ArrayList<>();
        float[] start = readRow(api, clockMs());
        long t0 = clockMs();
        robotManager.motionPlay(name, false);
        float reported = Float.NaN;
        long lastMoveMs = -1L;
        float[] prev = start;
        try {
            while (!motorTestAbort) {
                long ms = clockMs() - t0;
                if (ms > MOTION_SAMPLE_TIMEOUT_MS) {
                    break;
                }
                float[] row = readRow(api, clockMs());
                rows.add(row);
                if (moved(prev, row)) {
                    lastMoveMs = ms;
                }
                prev = row;
                if (Float.isNaN(reported)) {
                    try {
                        float d = robotManager.motionTotalDuration();
                        if (d > 0f) {
                            reported = d;
                        }
                    } catch (Exception ignored) {
                    }
                }
                // 單位不確定（秒或毫秒），兩種都當上限看：取比較大的那個解讀
                long reportedMs = Float.isNaN(reported) ? -1L
                        : (long) (reported < 1000f ? reported * 1000f : reported);
                boolean stillLongEnough = lastMoveMs >= 0 && ms - lastMoveMs > STILL_MS;
                boolean pastReported = reportedMs > 0 && ms > reportedMs + 1000L;
                boolean neverMoved = lastMoveMs < 0 && ms > 5000L;  // 只有臉部 / 聲音的 motion
                if (stillLongEnough || pastReported || neverMoved) {
                    break;
                }
                Thread.sleep(SAMPLE_INTERVAL_MS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\": true, \"name\": ").append(quoteJson(name))
                .append(", \"aborted\": ").append(motorTestAbort)
                .append(", \"durationMs\": ").append(lastMoveMs)
                .append(", \"reportedDuration\": ").append(Float.isNaN(reported) ? "null" : String.valueOf(reported))
                .append(", \"motors\": ").append(trackedMotorsJson())
                .append(", \"startDeg\": ");
        appendRow(sb, start, (long) start[0]);
        sb.append(", \"samples\": [");
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            appendRow(sb, rows.get(i), t0);
        }
        return sb.append("]}").toString();
    }

    /** 動過之後連續多久不動算播完（毫秒）。 */
    private static final long STILL_MS = 800L;

    private static boolean moved(float[] a, float[] b) {
        for (int i = 1; i < a.length; i++) {
            if (!Float.isNaN(a[i]) && !Float.isNaN(b[i]) && Math.abs(a[i] - b[i]) >= 0.5f) {
                return true;
            }
        }
        return false;
    }

    /** 開始記錄角度軌跡（清掉上一次的）。已經在記錄就什麼都不做。 */
    public void startTrace() {
        NuwaRobotAPI api = isReady() ? NuwaRobotAPI.getInst() : null;
        if (api == null || traceThread != null) {
            return;
        }
        synchronized (traceLock) {
            traceRows.clear();
        }
        Thread t = new Thread(() -> {
            try {
                while (traceThread == Thread.currentThread()) {
                    float[] row = readRow(api, clockMs());
                    synchronized (traceLock) {
                        if (traceRows.size() >= MAX_TRACE_ROWS) {
                            break;
                        }
                        traceRows.add(row);
                    }
                    Thread.sleep(SAMPLE_INTERVAL_MS);
                }
            } catch (InterruptedException ignored) {
            } finally {
                if (traceThread == Thread.currentThread()) {
                    traceThread = null;
                }
            }
        }, "MotorTrace");
        traceThread = t;
        t.start();
    }

    /** 停止記錄（資料保留到下一次 startTrace）。 */
    public void stopTrace() {
        Thread t = traceThread;
        traceThread = null;
        if (t != null) {
            t.interrupt();
        }
    }

    /**
     * @param sinceMs 只回傳時間（Kebbi 時鐘）大於它的列；Long.MIN_VALUE＝全部。電腦端可以邊播邊拉。
     * @return JSON：running、motors、samples [[kebbiMs, d1..d10]]
     */
    public String traceJson(long sinceMs) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\": true, \"running\": ").append(traceThread != null)
                .append(", \"intervalMs\": ").append(SAMPLE_INTERVAL_MS)
                .append(", \"motors\": ").append(trackedMotorsJson())
                .append(", \"samples\": [");
        boolean first = true;
        synchronized (traceLock) {
            for (float[] row : traceRows) {
                if ((long) row[0] <= sinceMs) {
                    continue;
                }
                if (!first) {
                    sb.append(", ");
                }
                first = false;
                appendRow(sb, row, 0L);
            }
        }
        return sb.append("]}").toString();
    }

    private static String quoteJson(String text) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\').append(c);
            } else if (c < 0x20) {
                sb.append(String.format(Locale.US, "\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    /** @return 內建 motion 清單 JSON：{"ok":true,"motions":[...]} */
    public String motionsJson() {
        List<String> motions = isReady() ? getMotionList() : null;
        if (motions == null) {
            return "{\"ok\": false, \"message\": \"Nuwa robot SDK is not ready\"}";
        }
        StringBuilder sb = new StringBuilder("{\"ok\": true, \"count\": " + motions.size() + ", \"motions\": [");
        for (int i = 0; i < motions.size(); i++) {
            sb.append(i == 0 ? "" : ", ").append(quoteJson(motions.get(i)));
        }
        return sb.append("]}").toString();
    }

    /**
     * 估算馬達轉動需要的時間。
     *
     * @param deltaDeg       要轉的角度差（度，取絕對值）
     * @param speedDegPerSec 速度（度/秒）
     * @return 需要的毫秒數；速度非正時回傳 0
     */
    private static long travelMs(float deltaDeg, float speedDegPerSec) {
        if (speedDegPerSec <= 0f || deltaDeg <= 0f) {
            return 0L;
        }
        return (long) (deltaDeg / speedDegPerSec * 1000f);
    }

    /**
     * 格式化跳舞播放期間各馬達的實際角度範圍摘要。
     *
     * @return 每個馬達的 min ~ max 字串；沒有資料時回傳空字串
     */
    public String getExtremesSummary() {
        if (extremes == null || extremes.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("--- Motor ranges reached ---\n");
        for (MotorExtremes ex : extremes) {
            if (ex.hasData()) {
                sb.append(String.format(Locale.US, "M%d: %.0f ~ %.0f deg\n",
                        ex.motorId, ex.min, ex.max));
            }
        }
        return sb.toString();
    }

    /**
     * 馬達範圍追蹤的內部資料類。
     *
     * <p>記錄單一馬達在播放期間的最小/最大角度。
     */
    private static class MotorExtremes {
        /** 馬達 id（對應 NuwaRobotAPI.MOTOR_*）。 */
        final int motorId;
        /** 觀察到的最小角度。 */
        float min = Float.POSITIVE_INFINITY;
        /** 觀察到的最大角度。 */
        float max = Float.NEGATIVE_INFINITY;

        MotorExtremes(int motorId) {
            this.motorId = motorId;
        }

        void update(float position) {
            if (position < min) {
                min = position;
            }
            if (position > max) {
                max = position;
            }
        }

        boolean hasData() {
            return min <= max;
        }
    }
}
