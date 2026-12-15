package com.ljone.car3d.traffic;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.location.Location;
import android.location.LocationManager;
import android.os.Handler;
import android.os.Looper;

import com.ljone.car3d.R;
import com.xlsyn.light.LightHandler;
import com.xlsyn.light.NativeUtils;
import com.xlsyn.light.bean.CrossTli;
import com.xlsyn.light.bean.LightInfoResult;
import com.xlsyn.light.bean.LightPhase;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 红绿灯引擎（参照发行版 com.x3card.car3d.traffic.TrafficEngine 完整重写）。
 * 职责：主进程内初始化摩尔星 SDK（liblight.so）→ 定时取灯态 → 筛选出要显示的路口 →
 *       广播给壁纸进程 + 供车况页 HUD 读取 + 2D 绘制牌面。
 * 壁纸进程不会启动本引擎，只接收 TRAFFIC 广播（见 WallTrafficReceiver）。
 */
public final class TrafficEngine {
    private static final String TOKEN = "nO74sTQW4wB5FEymbZao34MR";
    public static final String ACTION_TRAFFIC = "com.x3card.car3d.TRAFFIC";
    public static final String EXTRA_JSON = "json";
    private static final int RANGE = 2000;     // SDK 搜索半径（米）
    private static final long TICK_MS = 1000;  // 轮询周期
    private static final String PREFS = "traffic_light";

    private static final TrafficEngine I = new TrafficEngine();

    private Context ctx;
    private Handler handler;
    private volatile boolean running, sdkOk, wallOnly;
    private long seq;                 // 秒计数，用于 SDK 未就绪重试日志
    private final Object lock = new Object();
    private volatile LightDisp[] picks;   // 当前要显示的灯态
    private volatile int crossDist = -1;  // 当前路口距离
    private Location location;
    private LocationManager lm;
    private float density = 1f;

    /** 壁纸进程调用：只标记自己不启动 SDK，设置密度用于绘制 */
    public static void prepare(Context c) {
        synchronized (I.lock) {
            I.wallOnly = true;
            I.ctx = c.getApplicationContext();
            I.density = c.getResources().getDisplayMetrics().density;
        }
    }

    public static TrafficEngine get() { return I; }

    public static void inject(LightDisp[] picks, int dist) {
        synchronized (I.lock) { I.picks = picks; I.crossDist = dist; }
    }

    public static LightDisp[] snapshot() { return I.picks; }
    public static int crossDist() { return I.crossDist; }
    public static boolean hasData() { LightDisp[] p = I.picks; return p != null && p.length > 0; }
    public static boolean isWallProcess() {
        String p = android.app.Application.getProcessName();
        return p != null && p.endsWith(":wall");
    }

    /** 由 TrafficService 在主进程 :traffic 调用启动 */
    public synchronized void start(Context c) {
        if (running) return;
        this.ctx = c.getApplicationContext();
        this.density = c.getResources().getDisplayMetrics().density;
        this.lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        this.handler = new Handler(Looper.getMainLooper());
        this.running = true;
        this.seq = 0;
        handler.post(this::step);
    }

    public synchronized void stop() {
        running = false;
        if (handler != null) handler.removeCallbacksAndMessages(null);
        try { LightHandler.getInstance().nativeDestroy(); } catch (Throwable ignored) { }
        sdkOk = false;
    }

    public boolean running() { return running; }

    /** 主循环：SDK 初始化、定位刷新、取灯态、筛选、广播 */
    private void step() {
        if (!running) return;
        seq++;
        try {
            if (!sdkOk) {
                if (initSdk()) {
                    sdkOk = true;
                    watchLocation();
                }
            }
            if (!sdkOk) {
                TrafficLog.i(ctx, "红绿灯 SDK 未就绪，继续重试（第 " + seq + " 秒）");
                show(null, -1);
                schedule();
                return;
            }
            Location loc = current();
            if (loc == null && lm != null) {
                loc = best(lm);
                if (loc != null) { synchronized (lock) { location = loc; } }
            }
            if (loc == null) {
                TrafficLog.i(ctx, "暂无可用定位，等待系统位置");
                show(null, -1);
                schedule();
                return;
            }
            // 上报位置给 SDK（毫秒时间戳 + 整数经纬度缩放 1e6）
            try {
                LightHandler.getInstance().nativeUpdateGeoPos(
                        loc.getTime() > 0 ? loc.getTime() : System.currentTimeMillis(),
                        (int) (loc.getLatitude() * 1e6), (int) (loc.getLongitude() * 1e6),
                        0, 0, 0, 0);
            } catch (Throwable ignored) { }

            LightInfoResult res = LightHandler.getInstance().nativeGetLightInfo();
            CrossTli[] tlis = res == null ? null : res.crossTlis;
            if (tlis == null || tlis.length == 0) {
                show(null, -1);
            } else {
                CrossTli best = null;
                int bestDist = Integer.MAX_VALUE;
                for (CrossTli t : tlis) {
                    if (!navValid(t) || t.dist < 0 || t.dist > RANGE) continue;
                    if (t.dist < bestDist) { bestDist = t.dist; best = t; }
                }
                if (best == null) show(null, -1);
                else show(pick(best, System.currentTimeMillis()), best.dist);
            }
        } catch (Throwable t) {
            TrafficLog.e(ctx, "step 异常", t);
        }
        schedule();
    }

    private void schedule() {
        if (running && handler != null) handler.postDelayed(this::step, TICK_MS);
    }

    /** SDK 初始化：token + 设备 ID + 坐标系(0=GPS原值) + 搜索半径 + 日志缓存目录 */
    private boolean initSdk() {
        long dev = deviceId(ctx);
        int coord = coordType();
        String dir = new java.io.File(ctx.getCacheDir(), "llog").getAbsolutePath();
        try {
            boolean ok = LightHandler.getInstance().nativeInit(TOKEN, dev, coord, RANGE, dir);
            TrafficLog.i(ctx, "nativeInit ok=" + ok + " ver=" + version() + " dev=" + dev + " coord=" + coord);
            if (ok) {
                try { LightHandler.getInstance().nativeSetTTSLevel(0); } catch (Throwable ignored) { }
            }
            return ok;
        } catch (Throwable t) {
            TrafficLog.e(ctx, "nativeInit 异常：", t);
            return false;
        }
    }

    private String version() {
        try { return LightHandler.getInstance().nativeGetVersion(); } catch (Throwable t) { return "?"; }
    }

    private int coordType() { return 0; }

    /** 设备 ID：优先缓存 → IMEI → android_id → 设备属性哈希，缓存到 traffic_light */
    static long deviceId(Context c) {
        SharedPreferences sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long cached = sp.getLong("device_id_cache", -1);
        if (cached > 0) return cached;
        String s = NativeUtils.getDeviceUid(c);
        long id;
        try {
            id = (s != null && s.length() > 0) ? Long.parseLong(s) : 0;
        } catch (NumberFormatException e) {
            id = Math.abs(s == null ? 0 : s.hashCode());
        }
        if (id <= 0) id = Math.abs(NativeUtils.getAppDataDir(c).hashCode());
        sp.edit().putLong("device_id_cache", id).apply();
        return id;
    }

    /** 定位：优先 GPS，其次网络；过滤过期（>60s） */
    private Location current() {
        Location l = location;
        if (l == null) return null;
        long age = System.currentTimeMillis() - (l.getTime() > 0 ? l.getTime() : System.currentTimeMillis());
        return age > 60000 ? null : l;
    }

    private void watchLocation() {
        if (lm == null) return;
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, locationListener);
        } catch (Throwable ignored) { }
        try {
            lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000, 0, locationListener);
        } catch (Throwable ignored) { }
    }

    private final android.location.LocationListener locationListener = new android.location.LocationListener() {
        public void onLocationChanged(Location l) { synchronized (lock) { location = l; } }
        public void onStatusChanged(String p, int s, android.os.Bundle e) { }
        public void onProviderEnabled(String p) { }
        public void onProviderDisabled(String p) { }
    };

    private static Location best(LocationManager lm) {
        Location gps = null, net = null;
        try { gps = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER); } catch (Throwable ignored) { }
        try { net = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER); } catch (Throwable ignored) { }
        if (gps == null) return net;
        if (net == null) return gps;
        return gps.getTime() >= net.getTime() ? gps : net;
    }

    /** 路口是否可用于显示：灯型有效、有相位 */
    private static boolean navValid(CrossTli t) {
        return t != null && t.lightType > 0 && t.phases != null && t.phases.length > 0 && t.dist >= 0;
    }

    /** 从一个路口里挑出要显示的相位（当前有效 + 下一相位） */
    private static LightDisp[] pick(CrossTli t, long now) {
        java.util.List<LightDisp> out = new java.util.ArrayList<>();
        for (LightPhase ph : t.phases) {
            LightDisp d = disp(ph, now);
            if (d != null) out.add(d);
        }
        return out.isEmpty() ? null : out.toArray(new LightDisp[0]);
    }

    /** 相位 → 显示项：忽略无效/直行非导航相位，秒数用结束时间倒推 */
    private static LightDisp disp(LightPhase ph, long now) {
        if (ph == null || ph.curState <= 0) return null;
        if (ph.flowDir != 1 && ph.flowDir != 2) return null; // 只看直行/右转等有效流向
        long curEnd = ms(ph.curEndTime), nextEnd = ms(ph.nextEndTime);
        long sec = Math.max(0, Math.max(curEnd, nextEnd));
        int state = ph.curState;
        String label = word(state);
        if (label == null || label.length() == 0) return null;
        return new LightDisp(ph.flowDir, state, (int) sec, label);
    }

    /** 结束时间是绝对毫秒还是相对秒：原版按阈值判断归一化 */
    private static long ms(long t) {
        if (t <= 0) return 0;
        if (t > 24L * 3600 * 1000) return t - System.currentTimeMillis();
        return t;
    }

    private static String word(int state) {
        switch (state) {
            case 1: return "等待";
            case 2: return "通行";
            case 3: return "注意";
            case 4: return "黄闪";
            default: return "";
        }
    }

    /** 更新牌面：存快照 + 序列化广播给壁纸进程 */
    private void show(LightDisp[] ds, int dist) {
        synchronized (lock) { picks = ds; crossDist = dist; }
        broadcastPicks(ds, dist);
    }

    private void broadcastPicks(LightDisp[] ds, int dist) {
        try {
            JSONArray arr = new JSONArray();
            if (ds != null) for (LightDisp d : ds) {
                JSONArray one = new JSONArray();
                one.put(d.dir).put(d.state).put(d.seconds).put(d.label == null ? "" : d.label);
                arr.put(one);
            }
            JSONObject obj = new JSONObject();
            obj.put("p", arr);
            obj.put("d", dist);
            Intent i = new Intent(ACTION_TRAFFIC);
            i.setPackage(ctx.getPackageName());
            i.putExtra(EXTRA_JSON, obj.toString());
            ctx.sendBroadcast(i);
        } catch (Throwable t) {
            TrafficLog.w(ctx, "broadcast picks failed " + t);
        }
    }

    /** 车况页 / 壁纸共用的牌面 2D 绘制 */
    public static void drawHud(android.graphics.Canvas c, int w, int h, float scale, boolean dark, float dens) {
        TrafficView.draw(c, w, h, snapshot(), crossDist(), scale, dark, dens);
    }
}
