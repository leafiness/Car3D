package com.ljone.car3d.traffic;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 唤醒接收器：车机开机/解锁时拉起红绿灯服务（主进程）。 */
public final class TrafficWakeReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        try {
            TrafficBridge.wake(c.getApplicationContext());
        } catch (Throwable t) {
            TrafficLog.e(c, "唤醒红绿灯服务失败：" + t, t);
        }
    }
}
