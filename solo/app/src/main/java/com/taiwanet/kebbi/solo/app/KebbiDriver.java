package com.taiwanet.kebbi.solo.app;

import android.content.Context;
import android.util.Log;

import com.nuwarobotics.lib.action.ApiManager;
import com.nuwarobotics.lib.action.manager.NuwaRobotManager;
import com.nuwarobotics.service.agent.NuwaRobotAPI;
import com.nuwarobotics.service.facecontrol.IonCompleteListener;
import com.nuwarobotics.service.facecontrol.UnityFaceManager;
import com.taiwanet.kebbi.solo.Library;
import com.taiwanet.kebbi.solo.Motors;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Nuwa SDK 的最小封裝：下馬達指令、讀角度、換臉。
 * 不在 Kebbi 上執行時 {@link #ready()} 為 false，其他方法什麼都不做，方便在一般平板上試流程。
 */
final class KebbiDriver {

    private static final String TAG = "KebbiDriver";
    private static final float HOLD_SPEED = 200f;

    private final Library lib;
    private ApiManager api;
    private NuwaRobotManager robot;
    /** 換臉的 AIDL 呼叫放在另一條執行緒，不拖慢馬達。 */
    private final ExecutorService faceThread = Executors.newSingleThreadExecutor();
    private boolean faceShown, waited;
    private final float[] last = Library.restPose();
    private final IonCompleteListener.Stub faceDone = new IonCompleteListener.Stub() {
        @Override
        public void onComplete(String name) {
        }
    };

    KebbiDriver(Context context, Library lib) {
        this.lib = lib;
        try {
            // 順序固定：先 ApiManager，再 NuwaRobotManager
            api = ApiManager.getInstance().init(context, context.getPackageName());
            robot = NuwaRobotManager.getInstance().init(context);
        } catch (RuntimeException | LinkageError e) {
            Log.w(TAG, "不是 Kebbi，或 Nuwa 服務無法使用：" + e);
        }
    }

    boolean ready() {
        return robot != null && robot.isInit() && NuwaRobotAPI.getInst() != null;
    }

    /** Nuwa 服務在背景連線；剛開 App 時等它一下，只等一次。 */
    void awaitReady() throws InterruptedException {
        for (int i = 0; i < 30 && !waited && !ready(); i++) {
            Thread.sleep(100);
        }
        waited = true;
    }

    /** @param speed 度/秒 */
    void motor(int motor, float deg, float speed) {
        last[motor] = lib.motors.get(motor).clamp(deg);
        if (ready()) {
            NuwaRobotAPI.getInst().ctlMotor(motor, last[motor], speed);
        }
    }

    /** 現在的馬達角度；讀不到的用最後一次下令的角度。每顆一次 AIDL 來回，不要在播放中呼叫。 */
    float[] present() {
        float[] q = last.clone();
        if (ready()) {
            for (int m = 1; m <= Motors.COUNT; m++) {
                float deg = NuwaRobotAPI.getInst().getMotorPresentPositionInDegree(m);
                if (!Float.isNaN(deg)) {
                    q[m] = lib.motors.get(m).clamp(deg);
                }
            }
        }
        return q;
    }

    /** 立刻停住：馬達會一路轉到目標才停，所以把目標改成現在的角度。 */
    void hold() {
        for (int m = 1; m <= Motors.COUNT && ready(); m++) {
            float deg = NuwaRobotAPI.getInst().getMotorPresentPositionInDegree(m);
            if (!Float.isNaN(deg)) {
                motor(m, deg, HOLD_SPEED);
            }
        }
    }

    /** @param expression {@link com.taiwanet.kebbi.solo.FaceTrack#NAMES} 之一；neutral 回到預設臉 */
    void face(String expression) {
        String animation = lib.faces.get(expression);
        faceThread.execute(() -> {
            UnityFaceManager f = UnityFaceManager.getInstance();
            if (!ready() || f == null || !f.isServiceConnected()) {
                return;
            }
            if (animation == null || animation.isEmpty()) {
                f.stopMotion();
            } else {
                f.playMotion(animation, faceDone);
            }
        });
    }

    /** 把 Kebbi 的臉叫到最上層（會蓋住 App 畫面），或收起來。 */
    void showFace(boolean show) {
        faceThread.execute(() -> {
            UnityFaceManager f = UnityFaceManager.getInstance();
            if (show == faceShown || !ready() || f == null || !f.isServiceConnected()) {
                return;
            }
            faceShown = show;
            if (show) {
                f.showUnity();
            } else {
                f.stopMotion();
                f.hideUnity();
            }
        });
    }

    void release() {
        showFace(false);
        faceThread.shutdown();
        if (api != null && api.isInit()) {
            api.release();
        }
    }
}
