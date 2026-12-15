package com.ljone.car3d.traffic;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;

import com.ljone.car3d.TrafficLights;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 壁纸进程里的红绿灯接收器：收主进程 :traffic 广播的牌面 JSON，转成浮窗 Snap。
 * 壁纸进程绝不启动 SDK，只接收。动态注册（跟随 Engine 生命周期）。
 */
public final class WallTrafficReceiver extends BroadcastReceiver {
    static final String ACTION = TrafficEngine.ACTION_TRAFFIC;

    public static IntentFilter filter() { return new IntentFilter(ACTION); }

    @Override public void onReceive(Context c, Intent i) {
        try {
            String json = i.getStringExtra(TrafficEngine.EXTRA_JSON);
            if (json == null) return;
            JSONObject o = new JSONObject(json);
            JSONArray p = o.optJSONArray("p");
            if (p == null || p.length() == 0) { TrafficLights.setSource(null); return; }
            JSONArray one = p.optJSONArray(0);
            if (one == null || one.length() < 2) { TrafficLights.setSource(null); return; }
            final int state = one.optInt(1, 1);
            final int sec = one.optInt(2, -1);
            final String label = one.optString(3, null);
            // 映射到浮窗 Snap：state 用 SDK 口径（1等待/2通行/3注意/4黄闪）→ 红/绿/黄
            final int snapState = state == 2 ? TrafficLights.GREEN : state == 3 || state == 4 ? TrafficLights.YELLOW : TrafficLights.RED;
            final int dist = o.optInt("d", -1);
            TrafficLights.setSource(() -> {
                TrafficLights.Snap s = new TrafficLights.Snap();
                s.state = snapState;
                s.remainSec = sec;
                s.distanceM = dist;
                s.turn = label;
                return s;
            });
        } catch (Throwable ignored) { }
    }
}
