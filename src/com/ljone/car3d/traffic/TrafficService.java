package com.ljone.car3d.traffic;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/** 红绿灯前台服务：跑在 :traffic 进程，常驻拿定位与灯态。参照发行版 TrafficService。 */
public final class TrafficService extends Service {
    private static final String CHANNEL = "traffic_state";
    private static final int NID = 0x7F11;

    public static void start(Context c) {
        Intent i = new Intent(c, TrafficService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable t) {
            TrafficLog.e(c, "startForeground 失败：", t);
        }
    }

    public static void stop(Context c) {
        try { c.stopService(new Intent(c, TrafficService.class)); } catch (Throwable ignored) { }
    }

    @Override public void onCreate() {
        super.onCreate();
        createChannel();
        try { startForeground(NID, notification()); } catch (Throwable t) {
            TrafficLog.e(this, "startForeground 失败：", t);
        }
        TrafficEngine.get().start(this);
    }

    @Override public int onStartCommand(Intent i, int flags, int startId) {
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onDestroy() {
        TrafficEngine.get().stop();
        super.onDestroy();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(new NotificationChannel(CHANNEL, "红绿灯运行状态", NotificationManager.IMPORTANCE_LOW));
            }
        }
    }

    private Notification notification() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CHANNEL);
        else b = new Notification.Builder(this);
        String title = TrafficEngine.hasData() ? "红绿灯倒计时" : "红绿灯运行状态";
        String text = TrafficEngine.hasData() ? "正在获取路口灯态" : "保持红绿灯定位和路口数据更新";
        return b.setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title).setContentText(text)
                .setOngoing(true).build();
    }
}
