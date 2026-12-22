package com.taiwanet.kebbi.solo.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

/**
 * App 開著時的前景服務。Kebbi 的臉是另一個 Activity，叫出來時我們的畫面會退到背景；
 * 沒有前景服務的話，Android 會把背景 App 的相機關掉、CPU 也會被降級。
 * 從開啟到關閉只啟動一次：啟動後太快停止，系統會讓 App 當掉。
 */
public final class KeepAlive extends Service {

    private static final String CHANNEL = "work";

    static void start(Context context) {
        try {
            context.startForegroundService(new Intent(context, KeepAlive.class));
        } catch (RuntimeException e) {      // 新版 Android 在背景時不允許啟動；工作照做，只是沒有保護
            Log.w("KeepAlive", "前景服務無法啟動：" + e);
        }
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, KeepAlive.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "執行中", NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(getString(R.string.app_name)).setContentText("執行中").build();
        startForeground(1, n);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
