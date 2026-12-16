package com.ljone.car3d.traffic;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;

import com.ljone.car3d.TrafficLights;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Arrays;

/**
 * 壁纸/主进程里的红绿灯接收器：收 :traffic 广播的牌面 JSON（p: [[dir,state,seconds,label],...]，d: 距离），
 * 转成 LightDisp[] + 距离交给 TrafficLights。壁纸进程绝不启动 SDK，只接收。动态注册（跟随 Engine/Activity 生命周期）。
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
            LightDisp[] ds = new LightDisp[p.length()];
            int n = 0;
            for (int k = 0; k < p.length(); k++) {
                JSONArray one = p.optJSONArray(k);
                if (one == null || one.length() < 2) continue;
                int dir = one.optInt(0, 0), state = one.optInt(1, 0), sec = one.optInt(2, -1);
                String label = one.optString(3, null);
                ds[n++] = new LightDisp(dir, state, sec, label);
            }
            if (n == 0) { TrafficLights.setSource(null); return; }
            if (n != ds.length) ds = Arrays.copyOf(ds, n);
            final LightDisp[] fds = ds;
            final int dist = o.optInt("d", -1);
            final TrafficLights.Snap snap = new TrafficLights.Snap(fds, dist);
            TrafficLights.setSource(() -> snap);
        } catch (Throwable ignored) { }
    }
}
