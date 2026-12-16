package com.ljone.car3d;

import android.graphics.Canvas;

import com.ljone.car3d.traffic.LightDisp;
import com.ljone.car3d.traffic.TrafficView;

/**
 * 前方红绿灯浮窗的数据接缝 + 位置适配（绘制本身在 traffic.TrafficView，系统字体 + 固定槽位）：
 * 数据由 WallTrafficReceiver 从 :traffic 广播解析成 LightDisp[] + 距离。
 * 位置按发行版壁纸：左上区域（左 2%、顶 8.5%，块宽 26.45% 屏宽，块内 480x140、scale 40、最大宽 468）。
 */
public final class TrafficLights {
    /** 一份前方路口快照：各方向灯态 + 到路口距离（米，<0 无） */
    public static final class Snap {
        public final LightDisp[] lights;
        public final int dist;
        public Snap(LightDisp[] lights, int dist) { this.lights = lights; this.dist = dist; }
    }

    public interface Source { Snap get(); }

    private static volatile Source source;
    /** 收到新一帧灯态时通知界面立刻重画（壁纸进程里由 CarWallpaper 注册；主进程不注册，靠每秒时钟重绘） */
    private static volatile Runnable listener;

    public static void setListener(Runnable r) { listener = r; }

    public static void setSource(Source s) {
        source = s;
        Runnable r = listener;
        if (r != null) try { r.run(); } catch (Throwable ignored) { }
    }

    public static Snap current() {
        Source s = source;
        return s == null ? null : s.get();
    }
    public static boolean available() { return source != null; }

    /** 按发行版壁纸的位置/大小画：左上角（左 2%、顶 8.5%），块宽 26.45% 屏宽，居中排布 */
    public static void drawWall(Canvas c, int w, int h, boolean dark, float dens) {
        Snap s = current();
        if (c == null || s == null || s.lights == null || s.lights.length == 0) return;
        float bw = w * 0.2645f;
        float bh = bw * 140f / 480f;
        float cx = w * 0.02f + bw * 0.5f;
        float cy = h * 0.085f + bh * 0.5f;
        float scale = bw / 480f * 40f;
        float maxW = bw * 468f / 480f;
        TrafficView.draw(c, cx, cy, shrink(s.lights, scale, s.dist, maxW), s.lights, dark, dens, false, null, s.dist);
    }

    /**
     * 应用内顶栏：从 (x, y) 左对齐绘制，字号基准 scale；整体超过 maxW 自动等比缩小。
     * 各元素固定槽位，读秒 2 位变 1 位时组宽不变，后面的元素不会移动。
     */
    public static void drawHud(Canvas c, float x, float y, float scale, boolean dark, float dens, float maxW) {
        Snap s = current();
        if (c == null || s == null || s.lights == null || s.lights.length == 0) return;
        float sc = scale;
        if (maxW > 0) sc = shrink(s.lights, scale, s.dist, maxW);
        TrafficView.draw(c, x, y, sc, s.lights, dark, dens, true, null, s.dist);
    }

    /** 同原版 drawHud：整组超过可用宽度就按比例缩，最小 0.62 倍 */
    private static float shrink(LightDisp[] lights, float scale, int dist, float maxW) {
        float w0 = TrafficView.groupWidth(lights, scale, dist);
        if (w0 > maxW && w0 > 0 && maxW > 0) return Math.max(0.62f * scale, maxW / w0 * scale);
        return scale;
    }

    /** 供变脏比较的指纹 */
    public static String key(Snap s) {
        if (s == null || s.lights == null) return "-";
        StringBuilder sb = new StringBuilder();
        for (LightDisp d : s.lights) {
            if (d == null) continue;
            sb.append(d.dir).append('/').append(d.state).append('/').append(d.seconds).append('/').append(d.label).append('|');
        }
        return sb.append('#').append(s.dist).toString();
    }
}
