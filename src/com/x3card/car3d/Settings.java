package com.ljone.car3d;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 设置（照网页版 demo3d/settings.js，去掉唱片机那几项）：存在 SharedPreferences（d3 / settings，JSON），按白名单校验，坏了回到默认。
 * 车漆 / 轮毂 / 卡钳的选项、车漆质感、画质、底部数据的可选项同网页版。主线程改、GL 线程读：读写都加锁。
 * 改了通知订阅的人（主线程上），按钮类操作（act:名字）也走这里
 */
final class Settings {
    interface Listener { void on(String k); }

    /** 车漆 / 轮毂 / 卡钳的一个选项 */
    static final class Opt {
        final String id, name, color, hex, acc; final float metal, rough; final boolean model;
        Opt(String id, String name, String color, String hex, float metal, float rough, String acc, boolean model) { this.id = id; this.name = name; this.color = color; this.hex = hex; this.metal = metal; this.rough = rough; this.acc = acc; this.model = model; }
    }
    static final Map<String, List<Opt>> OPTS = new LinkedHashMap<>();
    static {
        OPTS.put("paint", Arrays.asList(
            new Opt("model", "原车颜色", null, null, Float.NaN, Float.NaN, null, true),
            new Opt("red", "赤焰红", "#9a0c13", null, 0.3f, 0.34f, "#ff4b55", false),
            new Opt("white", "珍珠白", "#e6e4df", null, 0.12f, 0.3f, "#9fd0ff", false),
            new Opt("black", "午夜黑", "#0f1013", null, 0.5f, 0.28f, "#b9c2d0", false),
            new Opt("blue", "电光蓝", "#1a44c4", null, 0.45f, 0.3f, "#5b8cff", false),
            new Opt("green", "极光绿", "#13705a", null, 0.45f, 0.3f, "#3fd9a6", false),
            new Opt("orange", "落日橙", "#e0571a", null, 0.25f, 0.32f, "#ff8a3d", false),
            new Opt("custom", "自定义", null, "paintHex", 0.3f, 0.32f, null, false)));
        OPTS.put("rim", Arrays.asList(
            new Opt("model", "原车颜色", null, null, Float.NaN, Float.NaN, null, true),
            new Opt("silver", "亮银", "#d9dce1", null, 1, 0.22f, null, false),
            new Opt("black", "亮黑", "#1a1b1e", null, 0.7f, 0.25f, null, false),
            new Opt("gold", "香槟金", "#c9a96a", null, 1, 0.28f, null, false),
            new Opt("gun", "枪灰", "#5a5f67", null, 0.9f, 0.3f, null, false),
            new Opt("custom", "自定义", null, "rimHex", 0.9f, 0.25f, null, false)));
        OPTS.put("caliper", Arrays.asList(
            new Opt("model", "原车颜色", null, null, Float.NaN, Float.NaN, null, true),
            new Opt("red", "红", "#c8141b", null, Float.NaN, Float.NaN, null, false),
            new Opt("yellow", "黄", "#e8b20e", null, Float.NaN, Float.NaN, null, false),
            new Opt("blue", "蓝", "#1f5fd6", null, Float.NaN, Float.NaN, null, false),
            new Opt("black", "黑", "#1a1a1c", null, Float.NaN, Float.NaN, null, false),
            new Opt("custom", "自定义", null, "calHex", Float.NaN, Float.NaN, null, false)));
    }
    static final List<String> FINISHES = Arrays.asList("preset", "gloss", "metal", "pearl", "satin", "matte", "frost", "candy", "chrome", "flip");
    static final String[] FINISH_NAMES = { "原厂", "亮面", "金属", "珠光", "缎面", "哑光", "磨砂金属", "糖果", "电镀", "变色龙" };
    /** 车漆质感：metal、rough、coat、ccr、iri、thick、flake（NaN = 没写） */
    static final Map<String, float[]> FINISH = new LinkedHashMap<>();
    static {
        // { metal, rough, coat, ccr, iri, thickLo, thickHi, flake }
        FINISH.put("gloss", new float[] { 0.15f, 0.28f, 1, Float.NaN, 0, Float.NaN, Float.NaN, 0 });
        FINISH.put("metal", new float[] { 0.62f, 0.3f, 1, Float.NaN, 0, Float.NaN, Float.NaN, 0.08f });
        FINISH.put("pearl", new float[] { 0.22f, 0.24f, 1, Float.NaN, 0.8f, 120, 380, 0.05f });
        FINISH.put("satin", new float[] { 0.35f, 0.46f, 0.4f, 0.35f, 0, Float.NaN, Float.NaN, 0.04f });
        FINISH.put("matte", new float[] { 0.08f, 0.72f, 0, Float.NaN, 0, Float.NaN, Float.NaN, 0 });
        FINISH.put("frost", new float[] { 0.78f, 0.52f, 0, Float.NaN, 0, Float.NaN, Float.NaN, 0.06f });
        FINISH.put("candy", new float[] { 0.5f, 0.14f, 1, Float.NaN, 0, Float.NaN, Float.NaN, 0.06f });
        FINISH.put("chrome", new float[] { 1, 0.06f, 1, Float.NaN, 0, Float.NaN, Float.NaN, 0 });
        FINISH.put("flip", new float[] { 0.55f, 0.24f, 1, Float.NaN, 1, 250, 900, 0.06f });
    }
    /** 画质：ratio 像素比上限、shadow 阴影贴图大小、flake 车漆闪点、lowp 中精度光照、reflect 地面反射、bloom 辉光、ao 环境光遮蔽、dof 景深 */
    static final class Qual {
        final float ratio; final int shadow; final boolean flake, lowp, reflect, bloom, ao, dof; final String note;
        Qual(float r, int s, boolean f, boolean l, boolean re, boolean b, boolean a, boolean d, String n) { ratio = r; shadow = s; flake = f; lowp = l; reflect = re; bloom = b; ao = a; dof = d; note = n; }
    }
    static final Map<String, Qual> QUAL = new LinkedHashMap<>();
    static {
        QUAL.put("eco", new Qual(1, 0, false, true, false, false, false, false, "像素比 1，不画真实阴影、车漆闪点，最省显卡"));
        QUAL.put("std", new Qual(1.5f, 1024, true, true, false, false, false, false, "真实影棚反射、车身阴影、金属漆闪点和清漆纹理"));
        QUAL.put("high", new Qual(1.5f, 2048, true, false, true, true, false, false, "在标准上加地面反射、灯光辉光，转车时更费显卡"));
        QUAL.put("ultra", new Qual(2, 2048, true, false, true, true, true, true, "再加环境光遮蔽、景深、像素比 2，最费显卡，车机上转车可能会卡"));
    }
    static final List<String> THEMES = Arrays.asList("auto", "light", "dark"), BGS = Arrays.asList("wild", "autumn", "winter", "scene", "studio", "warm", "cool", "image"), FPS = Arrays.asList("30", "60");
    /** 滑块：最小、最大、步长、默认 */
    static final Map<String, float[]> NUM = new LinkedHashMap<>();
    static {
        NUM.put("bgDim", new float[] { 0, 0.7f, 0.05f, 0.25f });
        NUM.put("wallLineSize", new float[] { 0.35f, 2f, 0.05f, 1f });
        NUM.put("viewAz", new float[] { -3.15f, 3.15f, 0.01f, -0.72f });
        NUM.put("viewEl", new float[] { 0.04f, 0.62f, 0.01f, 0.2f });
        NUM.put("viewZoom", new float[] { 0.7f, 1.4f, 0.05f, 1 });
        NUM.put("viewFov", new float[] { 18, 50, 1, 27 });
        // 挂 D 挡后的视角：默认是车顶视角（车后正中、俯视 62°）
        NUM.put("dAz", new float[] { -3.15f, 3.15f, 0.01f, (float) Math.PI });
        NUM.put("dEl", new float[] { 0.04f, 1.3f, 0.01f, 1.08f });
        NUM.put("dZoom", new float[] { 0.7f, 1.4f, 0.05f, 1 });
        // 音乐卡片歌词：窄屏/宽屏各自记行数与字号（同网页版 lyricLines / lyricSize，绝对值，不再单独设行间距）
    }
    /** 歌词行数 / 字号的可选档位（步进器用）。字号是绝对值：数值即百分之一 rem（同网页版 lyricSize，14~52），行高 = 字号 × 1.42 固定（网页版 line-height，不再单独设行间距） */
    static final List<String> LYR_ROWS = Arrays.asList("1", "2", "3", "4", "5", "6", "7", "8"); // 歌词最多 8 行
    static final List<String> LYR_SIZE = Arrays.asList("14", "16", "18", "20", "22", "23", "24", "26", "27", "30", "34", "38", "42", "46", "50", "52");
    // 音乐卡片背景（参考网页版车机音乐卡片：两级——先选大类，再选那一类里的具体项）
    static final List<String> MBG_MODE = Arrays.asList("theme", "fixed", "cover");
    static final String[] MBG_MODE_NAMES = { "深浅模式", "固定色", "跟随封面" };
    static final List<String> MBG_COVER = Arrays.asList("solid", "blend", "breath", "flow", "glow");
    static final String[] MBG_COVER_NAMES = { "纯色", "模糊+主色", "模糊呼吸", "双色流动", "主色光晕" };
    /** 固定背景色的预设色板（同网页版，给的是最终底色，不再被压暗）：{ hex, 名称 } */
    static final List<String[]> MBG_COLORS = Arrays.asList(
        new String[] { "#2b4a7d", "深蓝" }, new String[] { "#22262e", "墨黑" }, new String[] { "#1e5540", "墨绿" },
        new String[] { "#6b2a41", "酒红" }, new String[] { "#14576b", "青蓝" }, new String[] { "#5c3d1e", "暖棕" },
        new String[] { "#16202e", "夜蓝" }, new String[] { "#dfe6ef", "月白" }, new String[] { "#8a5cc4", "紫罗兰" });
    static final List<String> VIEW = Arrays.asList("viewAz", "viewEl", "viewZoom", "viewFov"), DVIEW = Arrays.asList("dAz", "dEl", "dZoom");
    static final List<String> BOOL = Arrays.asList("labels", "intro", "aa", "fsBar", "hour24", "showSec", "secHideNarrow", "testBuild", "wallLine", "wallLight", "hudLight", "bgDynamic", "traffic");
    /** 壁纸状态条颜色：auto 跟随深浅色，其余是 #rrggbb */
    static final List<String> WALL_LINE_COLOR = Arrays.asList("auto", "light", "dark");
    static final Map<String, String> HEX = new LinkedHashMap<>();
    static { HEX.put("paintHex", "#3a7bd5"); HEX.put("rimHex", "#b8bcc4"); HEX.put("calHex", "#2bb673"); }

    private final Map<String, Object> s = new LinkedHashMap<>();
    private final List<Listener> fns = new ArrayList<>();
    private final SharedPreferences prefs;
    /** 磁盘上的同一份 JSON（原子写）：SharedPreferences 按进程各自缓存，:wall 壁纸进程读不到主进程后来的修改；
     *  文件由两边都直接读，跨进程为准。prefs 继续双写，Updater 等读 prefs 的地方不受影响 */
    private final java.io.File file;
    /** 车模自己的车漆 { color, css, metal, rough, coat }（没标出车身时 null）；轮毂、卡钳显示什么颜色 */
    private String[] modelPaint; // color, css
    private float mpMetal, mpRough, mpCoat;
    private final Map<String, String> modelPart = new LinkedHashMap<>();
    final Map<String, Float> hueKeep = new LinkedHashMap<>();

    private final Context app;
    Settings(Context c) {
        app = c.getApplicationContext();
        prefs = c.getSharedPreferences("d3", Context.MODE_PRIVATE);
        file = new java.io.File(c.getApplicationContext().getFilesDir(), "settings.json");
        load();
        inst = this; // 全局实例：Updater 要读「测试版更新」开关的生效值
    }
    /** 当前实例（全局单例）：Updater 读开关要用「生效值」（含默认值），
     *  直接读 prefs 原始 JSON 会漏掉默认值（prefs 里没这个键时 optBoolean 给 false），
     *  导致测试版 APK 覆盖安装后仍走正式通道。 */
    private static Settings inst;
    static Settings inst() { return inst; }
    private static Map<String, Object> defs() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("paint", "red"); d.put("rim", "silver"); d.put("caliper", "red"); d.put("finish", "preset");
        for (Map.Entry<String, String> e : HEX.entrySet()) d.put(e.getKey(), e.getValue());
        d.put("theme", "auto"); d.put("bg", "studio"); d.put("bgDim", 0.25f); d.put("bgDynamic", true);
        d.put("viewAz", -0.72f); d.put("viewEl", 0.2f); d.put("viewZoom", 1f); d.put("viewFov", 27f);
        d.put("dAz", (float) Math.PI); d.put("dEl", 1.08f); d.put("dZoom", 1f);
        d.put("lyricLinesP", "5"); d.put("lyricLinesL", "8"); d.put("lyricSizeP", "23"); d.put("lyricSizeL", "27");
        // 音乐卡片背景（与车模卡片背景 bg 分开记）：两级——大类 mBgMode，再选具体项 mBgCover / mBgColor
        d.put("mBgMode", "cover"); d.put("mBgCover", "solid"); d.put("mBgColor", "#16202e");
        d.put("stats", Arrays.asList("bat", "fuel", "range", "eRange", "temp", "odo"));
        d.put("tells", Arrays.asList("belt", "heat", "vent", "ac", "defF", "defR", "mute", "modes", "regen", "sim", "save", "wc", "rpm", "pm", "slope", "high", "fogF", "fogR", "hazard", "brake", "lowV", "key"));
        d.put("labels", true); d.put("intro", true); d.put("quality", "eco"); d.put("fps", "60"); d.put("aa", false); d.put("fsBar", false);
        d.put("hour24", true); d.put("showSec", false); d.put("secHideNarrow", true);
        d.put("testBuild", false); // 正式分支默认关：APK 默认走正式更新通道、显示正式日志；设置里仍可手动打开「测试版更新」开关切到测试通道
        // 桌面壁纸：状态条（车况摘要一行）、颜色、字号倍率；红绿灯浮窗开关
        d.put("wallLine", true); d.put("wallLineColor", "auto"); d.put("wallLineSize", 1f); d.put("wallLight", true);
        d.put("hudLight", true); // 车况页顶栏红绿灯开关：与壁纸红绿灯开关各自独立
        d.put("traffic", false); // 红绿灯服务开关：SDK 需要定位权限，默认关，车主按需开
        return d;
    }
    private static boolean ok(String k, Object v) {
        if (BOOL.contains(k)) return v instanceof Boolean;
        if (NUM.containsKey(k)) { if (!(v instanceof Number)) return false; float f = ((Number) v).floatValue(); return f >= NUM.get(k)[0] && f <= NUM.get(k)[1]; }
        if (HEX.containsKey(k)) return v instanceof String && ((String) v).matches("^#[0-9a-f]{6}$");
        if ("stats".equals(k)) {
            if (!(v instanceof List)) return false;
            List<?> l = (List<?>) v;
            if (l.isEmpty() || l.size() > 6) return false;
            for (int i = 0; i < l.size(); i++)             if (l.indexOf(l.get(i)) != i || CarStat.byId(String.valueOf(l.get(i))) == null) return false;
            return true;
        }
        if ("tells".equals(k)) {
            if (!(v instanceof List)) return false;
            List<?> l = (List<?>) v;
            if (l.size() > CarStat.TELLS.length) return false;
            for (Object o : l) if (!CarStat.tellsId(String.valueOf(o))) return false;
            return true;
        }
        if (OPTS.containsKey(k)) { for (Opt o : OPTS.get(k)) if (o.id.equals(v)) return true; return false; }
        if ("finish".equals(k)) return FINISHES.contains(v);
        if ("theme".equals(k)) return THEMES.contains(v);
        if ("bg".equals(k)) return BGS.contains(v);
        if ("quality".equals(k)) return QUAL.containsKey(v);
        if ("fps".equals(k)) return FPS.contains(v);
        if ("lyricLinesP".equals(k) || "lyricLinesL".equals(k)) return LYR_ROWS.contains(v);
        if ("lyricSizeP".equals(k) || "lyricSizeL".equals(k)) return LYR_SIZE.contains(v);
        if ("mBgMode".equals(k)) return MBG_MODE.contains(v);
        if ("mBgCover".equals(k)) return MBG_COVER.contains(v);
        if ("mBgColor".equals(k)) return v instanceof String && ((String) v).matches("^#[0-9a-f]{6}$");
        if ("wallLineColor".equals(k)) return WALL_LINE_COLOR.contains(v) || (v instanceof String && ((String) v).matches("^#[0-9a-f]{6}$"));
        return false;
    }
    /** 上次读到（apply）的盘上原文，用来判断跨进程有没有新写入 */
    private String lastRaw;

    /** 读盘原文：文件优先；没有文件则读 prefs XML（绕开本进程缓存）；再不行用本进程缓存 */
    private String readRaw() {
        String txt = null;
        if (file.isFile()) {
            try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
                byte[] b = new byte[(int) file.length()];
                int off = 0, n;
                while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
                txt = new String(b, 0, off, "UTF-8");
            } catch (Exception ignored) { txt = null; }
        }
        if (txt == null || txt.isEmpty()) { // 老版本还没有文件：直接读磁盘上的 prefs XML（绕开本进程缓存），再不行才用本进程缓存
            txt = prefsFromDisk();
            if (txt == null || txt.isEmpty()) {
                try { txt = prefs.getString("settings", "{}"); } catch (Exception ignored) { txt = "{}"; }
            }
        }
        return txt;
    }

    private void applyRaw(String txt) {
        JSONObject raw = null;
        try { raw = new JSONObject(txt); } catch (Exception ignored) {}
        if (raw == null) raw = new JSONObject();
        s.clear();
        for (Map.Entry<String, Object> e : defs().entrySet()) {
            Object v = raw.opt(e.getKey());
            if (v instanceof JSONArray) { List<String> l = new ArrayList<>(); for (int i = 0; i < ((JSONArray) v).length(); i++) l.add(String.valueOf(((JSONArray) v).opt(i))); v = l; }
            if (v instanceof Number && NUM.containsKey(e.getKey())) v = ((Number) v).floatValue();
            s.put(e.getKey(), v != null && ok(e.getKey(), v) ? v : e.getValue());
        }
    }

    synchronized void load() {
        String txt = readRaw();
        lastRaw = txt;
        applyRaw(txt);
    }

    /** 壁纸进程轮询用：盘上有新写入才重读，返回值变了的键；没变返回 null */
    synchronized List<String> pollChanges() {
        String txt = readRaw();
        if (txt == null || txt.equals(lastRaw)) return null;
        lastRaw = txt;
        Map<String, Object> old = new LinkedHashMap<>(s);
        applyRaw(txt);
        List<String> ch = new ArrayList<>();
        for (Map.Entry<String, Object> e : s.entrySet())
            if (!java.util.Objects.equals(old.get(e.getKey()), e.getValue())) ch.add(e.getKey());
        return ch;
    }
    /** 共享偏好（d3.xml）里 settings 这一项的原文：跨进程拿最新值，不经过本进程的 SharedPreferences 缓存 */
    private String prefsFromDisk() {
        try {
            java.io.File xml = new java.io.File(file.getParentFile().getParentFile(), "shared_prefs/d3.xml");
            if (!xml.isFile()) return null;
            byte[] b = new byte[(int) xml.length()];
            try (java.io.FileInputStream in = new java.io.FileInputStream(xml)) {
                int off = 0, n;
                while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
                if (off <= 0) return null;
                String x = new String(b, 0, off, "UTF-8");
                String open = "<string name=\"settings\">";
                int i = x.indexOf(open);
                if (i < 0) return null;
                int s0 = i + open.length(), e = x.indexOf("</string>", s0);
                if (e < 0) return null;
                String v = x.substring(s0, e);
                return v.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
            }
        } catch (Exception ignored) { return null; }
    }
    private void save() {
        JSONObject o = new JSONObject();
        try { for (Map.Entry<String, Object> e : s.entrySet()) o.put(e.getKey(), e.getValue() instanceof List ? new JSONArray((List<?>) e.getValue()) : e.getValue()); } catch (Exception ignored) {}
        String txt = o.toString();
        prefs.edit().putString("settings", txt).apply();
        AtomicFile af = new AtomicFile(file);
        java.io.FileOutputStream out = null;
        try {
            out = af.startWrite();
            out.write(txt.getBytes("UTF-8"));
            af.finishWrite(out);
        } catch (Exception e) {
            if (out != null) af.failWrite(out);
        }
    }
    synchronized Object get(String k) { return s.get(k); }
    String str(String k) { return String.valueOf(get(k)); }
    boolean bool(String k) { return Boolean.TRUE.equals(get(k)); }
    float num(String k) { Object v = get(k); return v instanceof Number ? ((Number) v).floatValue() : 0; }
    @SuppressWarnings("unchecked") synchronized List<String> stats() { return new ArrayList<>((List<String>) s.get("stats")); }
    @SuppressWarnings("unchecked") synchronized List<String> tells() { return new ArrayList<>((List<String>) s.get("tells")); }

    /** 改一项（不合法、没变就不动）；通知订阅的人 */
    void set(String k, Object v) {
        synchronized (this) {
            if (NUM.containsKey(k) && v instanceof Number) { float st = NUM.get(k)[2]; v = Math.round(Math.round(((Number) v).floatValue() / st) * st * 100) / 100f; }
            if (!ok(k, v) || String.valueOf(s.get(k)).equals(String.valueOf(v))) return;
            s.put(k, v);
            save();
        }
        emit(k);
        // 红绿灯总开关：切换时立即启停 :traffic 服务（壁纸进程内 isMainProcess 会拦截，不会误启动）
        if ("traffic".equals(k) && v instanceof Boolean && app != null) {
            com.ljone.car3d.traffic.TrafficBridge.setEnabled(app, (Boolean) v);
            if (!((Boolean) v)) com.ljone.car3d.TrafficLights.setSource(null); // 关服务立即清掉残留灯态
        }
    }

    // ================= 配置备份 / 导入导出：所有设置项 + 成就记录 =================

    /**
     * 导出全部配置为一段 JSON 文本：
     * {"app":"3D车况","format":1,"settings":{...全部设置项...},"ach":{...成就记录 stats / stats-pending 等...}}
     */
    String exportAll() {
        JSONObject settings = new JSONObject();
        synchronized (this) {
            for (Map.Entry<String, Object> e : s.entrySet()) {
                try {
                    Object v = e.getValue();
                    settings.put(e.getKey(), v instanceof List ? new JSONArray((List<?>) v) : v);
                } catch (Exception ignored) { }
            }
        }
        JSONObject ach = new JSONObject();
        try {
            // 成就记录在同包的 SharedPreferences("ach")：stats / stats-pending / dragHint 等
            SharedPreferences ap = app.getSharedPreferences("ach", Context.MODE_PRIVATE);
            for (Map.Entry<String, ?> e : ap.getAll().entrySet()) {
                Object v = e.getValue();
                if (v instanceof String || v instanceof Boolean || v instanceof Number) ach.put(e.getKey(), v);
            }
        } catch (Throwable ignored) { }
        JSONObject root = new JSONObject();
        try { root.put("app", "3D车况"); root.put("format", 1); root.put("settings", settings); root.put("ach", ach); }
        catch (Exception ignored) { }
        return root.toString();
    }

    /**
     * 导入配置：设置项按白名单校验恢复，成就记录写回 ach 偏好（由 Trophies.reload 重新读入）。
     * 兼容三类文本：新格式（含 settings/ach 的包装）、仅含 settings 的包装、以及旧的纯设置对象。
     * @return 解析失败返回 -1；否则返回实际生效的键数（设置项 + 成就记录条数）
     */
    int importAll(String json) {
        if (json == null) return -1;
        String txt = json.trim();
        if (txt.startsWith("\uFEFF")) txt = txt.substring(1).trim(); // 去掉部分编辑器保存的 BOM
        JSONObject root;
        try { root = new JSONObject(txt); } catch (Exception e) { return -1; }

        JSONObject setObj = root;
        JSONObject achObj = null;
        if (root.optJSONObject("settings") != null || root.optJSONObject("ach") != null) {
            JSONObject st = root.optJSONObject("settings");
            setObj = st != null ? st : new JSONObject();
            achObj = root.optJSONObject("ach");
        }
        List<String> changed = new ArrayList<>();
        int applied = 0;
        synchronized (this) {
            Map<String, Object> before = new LinkedHashMap<>(s);
            for (Map.Entry<String, Object> e : defs().entrySet()) {
                String k = e.getKey();
                if (!setObj.has(k)) continue;
                Object v = setObj.opt(k);
                if (v instanceof JSONArray) {
                    List<String> l = new ArrayList<>();
                    JSONArray a = (JSONArray) v;
                    for (int i = 0; i < a.length(); i++) l.add(String.valueOf(a.opt(i)));
                    v = l;
                }
                if (v instanceof Number && NUM.containsKey(k)) v = ((Number) v).floatValue();
                if (v != null && ok(k, v)) { s.put(k, v); applied++; }
            }
            if (applied > 0) save();
            for (Map.Entry<String, Object> e : s.entrySet())
                if (!java.util.Objects.equals(before.get(e.getKey()), e.getValue())) changed.add(e.getKey());
        }
        int achCount = 0;
        if (achObj != null) {
            try {
                SharedPreferences ap = app.getSharedPreferences("ach", Context.MODE_PRIVATE);
                SharedPreferences.Editor ed = ap.edit();
                java.util.Iterator<String> it = achObj.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    Object v = achObj.opt(k);
                    if (v instanceof String) { ed.putString(k, (String) v); achCount++; }
                    else if (v instanceof Boolean) { ed.putBoolean(k, (Boolean) v); achCount++; }
                    else if (v instanceof Number) { ed.putInt(k, ((Number) v).intValue()); achCount++; }
                }
                if (achCount > 0) ed.apply();
            } catch (Throwable ignored) { }
        }
        for (String k : changed) {
            emit(k);
            if ("traffic".equals(k) && app != null) {
                com.ljone.car3d.traffic.TrafficBridge.setEnabled(app, bool("traffic"));
                if (!bool("traffic")) com.ljone.car3d.TrafficLights.setSource(null);
            }
        }
        if (achCount > 0) emit("ach"); // MainActivity.setting("ach") → Trophies.reload() 让成就记录立即生效
        return applied + achCount;
    }

    void on(Listener l) { synchronized (fns) { fns.add(l); } }
    void emit(String k) { List<Listener> l; synchronized (fns) { l = new ArrayList<>(fns); } for (Listener f : l) f.on(k); }
    synchronized Qual fx() { return QUAL.get(str0("quality")); }
    private String str0(String k) { return String.valueOf(s.get(k)); }

    /** 车漆 / 轮毂 / 卡钳选中的那一项（同 pick） */
    static final class Pick { String id, name, color, acc; float metal = Float.NaN, rough = Float.NaN, coat = 1, ccr = 0.03f, iri, flake; float[] thick = { 250, 900 }; boolean model; }
    synchronized Pick pick(String k) {
        Opt o = find(k, str0(k));
        Pick r = new Pick();
        r.id = o.id; r.name = o.name; r.color = o.hex != null ? str0(o.hex) : o.color; r.metal = o.metal; r.rough = o.rough; r.acc = o.acc; r.coat = 1;
        if (o.model && !"paint".equals(k)) { r.model = true; String c = modelPart.get(k); r.color = c != null ? c : "#9a9da3"; }
        if (o.model && "paint".equals(k)) {
            String[] mp = modelPaint != null ? modelPaint : new String[] { "#9a0c13", "#9a0c13" };
            float mm = modelPaint != null ? mpMetal : 0.3f;
            r.model = true; r.color = mp[0]; r.acc = accOf(mp[1]);
            r.metal = mm >= 0.5f ? 0.6f : 0.3f; r.rough = 0.34f; r.coat = 1;
        }
        if (o.hex != null && "paint".equals(k)) r.acc = accOf(r.color);
        if ("paint".equals(k)) {
            float[] f = FINISH.get(str0("finish"));
            if (f != null) { r.metal = f[0]; r.rough = f[1]; r.coat = f[2]; }
            r.ccr = f != null && !Float.isNaN(f[3]) ? f[3] : 0.03f;
            r.iri = f != null ? f[4] : 0;
            r.thick = f != null && !Float.isNaN(f[5]) ? new float[] { f[5], f[6] } : new float[] { 250, 900 };
            r.flake = f != null ? f[7] : r.metal >= 0.4f ? 0.06f : 0;
        }
        return r;
    }
    private static Opt find(String k, String id) { for (Opt o : OPTS.get(k)) if (o.id.equals(id)) return o; return OPTS.get(k).get(0); }
    /** 车模自己的车漆（null：没标出车身） */
    void modelPaint(String color, String css, float metal, float rough, float coat) {
        synchronized (this) { modelPaint = color == null ? null : new String[] { color, css }; mpMetal = metal; mpRough = rough; mpCoat = coat; }
        emit("model");
    }
    void modelPart(String k, String css) { synchronized (this) { if (css == null) modelPart.remove(k); else modelPart.put(k, css); } emit("model"); }
    synchronized String modelPaintCss() { return modelPaint == null ? null : modelPaint[1]; }
    synchronized String modelPartCss(String k) { return modelPart.get(k); }

    // ================= 颜色换算（同 settings.js） =================
    static int[] hex2hsl(String h) {
        float r = Integer.parseInt(h.substring(1, 3), 16) / 255f, g = Integer.parseInt(h.substring(3, 5), 16) / 255f, b = Integer.parseInt(h.substring(5, 7), 16) / 255f;
        float mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b)), l = (mx + mn) / 2, d = mx - mn, hh = 0, ss = 0;
        if (d != 0) {
            ss = d / (1 - Math.abs(2 * l - 1));
            hh = mx == r ? ((g - b) / d) % 6 : mx == g ? (b - r) / d + 2 : (r - g) / d + 4;
            hh = (hh * 60 + 360) % 360;
        }
        return new int[] { Math.round(hh), Math.round(ss * 100), Math.round(l * 100) };
    }
    static String hsl2hex(float h, float sat, float l) {
        sat /= 100; l /= 100;
        float c = (1 - Math.abs(2 * l - 1)) * sat, x = c * (1 - Math.abs((h / 60) % 2 - 1)), m = l - c / 2;
        float[] rgb = h < 60 ? new float[] { c, x, 0 } : h < 120 ? new float[] { x, c, 0 } : h < 180 ? new float[] { 0, c, x } : h < 240 ? new float[] { 0, x, c } : h < 300 ? new float[] { x, 0, c } : new float[] { c, 0, x };
        StringBuilder sb = new StringBuilder("#");
        for (float v : rgb) { int n = Math.round((v + m) * 255); sb.append(n < 16 ? "0" : "").append(Integer.toHexString(n)); }
        return sb.toString();
    }
    static String accOf(String h) { int[] a = hex2hsl(h); return a[1] < 12 ? "#b9c2d0" : hsl2hex(a[0], Math.max(60, a[1]), Math.max(58, Math.min(70, a[2] + 20))); }
}
