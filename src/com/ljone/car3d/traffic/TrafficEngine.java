package com.ljone.car3d.traffic;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.location.Location;
import android.location.LocationManager;
import android.os.Handler;
import android.os.Looper;

import com.xlsyn.light.LightHandler;
import com.xlsyn.light.NativeUtils;
import com.xlsyn.light.bean.CrossTli;
import com.xlsyn.light.bean.LightInfoResult;
import com.xlsyn.light.bean.LightPhase;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/**
 * 红绿灯引擎（严格参照发行版 com.x3card.car3d.traffic.TrafficEngine 重写）。
 * 职责：:traffic 进程初始化摩尔星 SDK（liblight.so）→ 每秒上报 GCJ-02 坐标（×1e7，经度在前）→
 *       取路口灯态 → 选最近有效路口 → 转成 LightDisp → 广播给主进程 HUD 和壁纸进程。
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
    private String lastLog = "";
    private long lastLogAt;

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
        if (lm != null) try { lm.removeUpdates(locationListener); } catch (Throwable ignored) { }
        try { LightHandler.getInstance().nativeDestroy(); } catch (Throwable ignored) { }
        sdkOk = false;
    }

    public boolean running() { return running; }

    /** 主循环：SDK 初始化、定位刷新、上报坐标、取灯态、筛选、广播 */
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
            long now = System.currentTimeMillis();
            long lt = loc.getTime();
            long t = (lt > 0 && Math.abs(now - lt) < 3600000L) ? lt : now;
            // 原版：WGS-84 → GCJ-02，再按 1e7 缩放；参数顺序 (time, 经度, 纬度, 方位, 速度km/h, 精度, 海拔mm)
            double[] g = wgs2gcj(loc.getLatitude(), loc.getLongitude());
            int lon7 = (int) Math.round(g[1] * 1e7);
            int lat7 = (int) Math.round(g[0] * 1e7);
            int bearing = (int) loc.getBearing();
            int speed = (int) (loc.getSpeed() * 3.6f);
            int acc = loc.hasAccuracy() ? (int) loc.getAccuracy() : 0;
            int alt = (int) (loc.getAltitude() * 1000.0);
            boolean up = false;
            try {
                up = LightHandler.getInstance().nativeUpdateGeoPos(t, lon7, lat7, bearing, speed, acc, alt);
            } catch (Throwable ignored) { }

            LightInfoResult res = LightHandler.getInstance().nativeGetLightInfo();
            int status = res == null ? -1 : res.status;
            CrossTli[] tlis = res == null ? null : res.crossTlis;
            int crosses = tlis == null ? -1 : tlis.length;

            CrossTli nearest = null;     // 任意最近（dist > 0）：交叉口距离
            CrossTli best = null;        // navValid 里最近：取相位
            int bestDist = Integer.MAX_VALUE;
            if (tlis != null) {
                for (CrossTli x : tlis) {
                    if (x == null) continue;
                    if (nearest == null || (x.dist > 0 && (nearest.dist <= 0 || x.dist < nearest.dist))) nearest = x;
                    if (!navValid(x)) continue;
                    int d = x.dist > 0 ? x.dist : Integer.MAX_VALUE;
                    if (best == null || d < bestDist) { bestDist = d; best = x; }
                }
            }
            int dist = nearest != null ? nearest.dist : (best != null ? best.dist : -1);
            LightDisp[] ds = best != null ? pick(best, now) : null;
            show(ds, dist);

            // 诊断日志（仿原版）：上报结果/状态/路口数/定位/最近路口/valid/最终显示
            long ageSec = Math.max(0, (now - lt) / 1000);
            StringBuilder sb = new StringBuilder();
            sb.append("up=").append(up)
                    .append(" status=").append(status)
                    .append(" crosses=").append(crosses)
                    .append(" src=").append(loc.getProvider()).append('/').append(ageSec).append('s')
                    .append(" pos=").append(fmt(loc.getLatitude())).append(',').append(fmt(loc.getLongitude()))
                    .append(" gcj=").append(fmt(g[0])).append(',').append(fmt(g[1]));
            sb.append(" req=").append(res == null ? -1 : res.lastReqTime);
            if (nearest != null) {
                sb.append(" dist=").append(nearest.dist).append(" type=").append(nearest.lightType)
                        .append(" clat=").append(nearest.lat).append(" clon=").append(nearest.lon);
                LightPhase[] ps = nearest.phases;
                sb.append(" ph=").append(ps == null ? -1 : ps.length);
                if (ps != null) for (int i = 0; i < ps.length && i < 6; i++) {
                    LightPhase ph = ps[i];
                    if (ph == null) { sb.append(" p").append(i).append("=null"); continue; }
                    sb.append(" p").append(i).append(':')
                            .append(ph.flowDir).append('/').append(ph.curState).append('/').append(ph.nextState)
                            .append('/').append(ph.curEndTime).append('/').append(ph.nextEndTime);
                }
            }
            sb.append(" valid=").append(best != null);
            if (ds != null) sb.append(" show=").append(ds.length).append(' ').append(brief(ds));
            log(sb.toString());
        } catch (Throwable t) {
            TrafficLog.e(ctx, "step 异常", t);
        }
        schedule();
    }

    private void schedule() {
        if (running && handler != null) handler.postDelayed(this::step, TICK_MS);
    }

    /** 诊断日志节流：内容变化才记，且最多 5 秒一条 */
    private void log(String s) {
        if (s.equals(lastLog)) return;
        lastLog = s;
        long now = System.currentTimeMillis();
        if (now - lastLogAt < 5000) return;
        lastLogAt = now;
        TrafficLog.i(ctx, s);
    }

    private static String brief(LightDisp[] ds) {
        if (ds == null || ds.length == 0) return "";
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < ds.length; i++) {
            if (i > 0) b.append('|');
            LightDisp d = ds[i];
            b.append(d.dir).append(':').append(d.state).append(':').append(d.seconds).append(':').append(d.label == null ? "" : d.label);
        }
        return b.append(']').toString();
    }

    private static String fmt(double v) { return String.format(Locale.US, "%.5f", v); }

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

    /** 定位：首选实时 location，其次 lastKnown（>60s 视为过期） */
    private Location current() {
        Location l = location;
        if (l == null) return null;
        long age = System.currentTimeMillis() - (l.getTime() > 0 ? l.getTime() : System.currentTimeMillis());
        return age > 60000 ? null : l;
    }

    private void watchLocation() {
        if (lm == null) return;
        try { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, locationListener); } catch (Throwable ignored) { }
        try { lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000, 0, locationListener); } catch (Throwable ignored) { }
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

    /** 路口是否可用于显示（原版规则）：坐标不全为 0，且至少有一个 flowDir≠0、curState≠0 的相位 */
    private static boolean navValid(CrossTli t) {
        if (t == null) return false;
        if (t.lon == 0 && t.lat == 0) return false;
        LightPhase[] ps = t.phases;
        if (ps == null || ps.length == 0) return false;
        for (LightPhase ph : ps) {
            if (ph != null && ph.flowDir != 0 && ph.curState != 0) return true;
        }
        return false;
    }

    /** 原版 pick：优先给出 dir=2（右转）与另一方向两个牌面，缺一给一 */
    private static LightDisp[] pick(CrossTli t, long now) {
        if (!navValid(t)) return null;
        LightDisp a = null, b = null;
        for (LightPhase ph : t.phases) {
            LightDisp d = disp(ph, now);
            if (d != null) {
                if (d.dir == 2) b = d; else a = d;
            }
        }
        if (a != null && b != null) return new LightDisp[] { a, b };
        if (b != null) return new LightDisp[] { b };
        if (a != null) return new LightDisp[] { a };
        return null;
    }

    /** 原版 disp：只取 flowDir∈{1,2} 的有效相位；过期（curEnd≤now）丢弃；倒计时=(curEnd-now+999)/1000 封顶 254 */
    private static LightDisp disp(LightPhase ph, long now) {
        if (ph == null || ph.curState == 0) return null;
        if (ph.flowDir != 1 && ph.flowDir != 2) return null;
        long curEnd = ms(ph.curEndTime);
        int state = ph.curState;
        if (state <= 0) return null;
        if (curEnd != 0 && curEnd <= now) return null;
        String label = word(state);
        if (label == null || label.isEmpty()) return null;
        if (curEnd == 0) return new LightDisp(ph.flowDir, state, 0, label);
        long sec = Math.max(0, (curEnd - now + 999) / 1000);
        if (sec > 254) sec = 254;
        return new LightDisp(ph.flowDir, state, (int) sec, null);
    }

    /** 原版 ms：秒级时间戳（0 < t < 1e11）×1000 转毫秒，其余原样 */
    private static long ms(long t) {
        if (t > 0 && t < 100000000000L) return t * 1000L;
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

    // ================= WGS-84 → GCJ-02（原版 wgs2gcj，国内偏移修正） =================
    private static boolean inChina(double lat, double lon) {
        return !(lon < 72.004 || lon > 137.8347 || lat < 0.8293 || lat > 55.8271);
    }

    private static double[] wgs2gcj(double lat, double lon) {
        if (!inChina(lat, lon)) return new double[] { lat, lon };
        double dLat = transformLat(lon - 105.0, lat - 35.0);
        double dLon = transformLon(lon - 105.0, lat - 35.0);
        double radLat = lat / 180.0 * Math.PI;
        double magic = Math.sin(radLat);
        magic = 1 - 0.006693421622965943 * magic * magic;
        double sqrtMagic = Math.sqrt(magic);
        dLat = (dLat * 180.0) / ((6378245.0 * (1 - 0.006693421622965943)) / (magic * sqrtMagic) * Math.PI);
        dLon = (dLon * 180.0) / (6378245.0 / sqrtMagic * Math.cos(radLat) * Math.PI);
        return new double[] { lat + dLat, lon + dLon }; // [0]=lat, [1]=lon（与原生 wgs2gcj 返回顺序一致）
    }

    private static double transformLat(double x, double y) {
        double r = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x));
        r += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0;
        r += (20.0 * Math.sin(y * Math.PI) + 40.0 * Math.sin(y / 3.0 * Math.PI)) * 2.0 / 3.0;
        r += (160.0 * Math.sin(y / 12.0 * Math.PI) + 320.0 * Math.sin(y * Math.PI / 30.0)) * 2.0 / 3.0;
        return r;
    }

    private static double transformLon(double x, double y) {
        double r = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x));
        r += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0;
        r += (20.0 * Math.sin(x * Math.PI) + 40.0 * Math.sin(x / 3.0 * Math.PI)) * 2.0 / 3.0;
        r += (150.0 * Math.sin(x / 12.0 * Math.PI) + 300.0 * Math.sin(x / 30.0 * Math.PI)) * 2.0 / 3.0;
        return r;
    }

    /** 更新牌面：存快照 + 序列化广播给主进程和壁纸进程 */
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
