package com.ljone.car3d;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;

/**
 * 桌面壁纸上的「前方红绿灯」浮窗：只做界面与数据接缝。
 * 发行版里这块的数据来自第三方 native SDK（liblight.so + com.xlsyn.light，云端 + 定位权限），
 * 本项目暂未接入，所以 Source 现在是 null（浮窗不画）。等 SDK 到位后实现 Source 并 setSource 即可，
 * 绘制样式不用再改。
 */
public final class TrafficLights {
    public static final int RED = 1, YELLOW = 2, GREEN = 3;

    /** 一份前方路口快照 */
    public static final class Snap {
        public int state;              // RED / YELLOW / GREEN
        public int remainSec = -1;     // 倒计时秒数，<0 不显示
        public int distanceM = -1;     // 到路口距离（米），<0 不显示
        public String turn = null;     // 直行/左转/右转，可为空
    }

    public interface Source { Snap get(); }

    private static volatile Source source;
    public static void setSource(Source s) { source = s; }
    public static Snap current() {
        Source s = source;
        return s == null ? null : s.get();
    }
    public static boolean available() { return source != null; }

    /** 画到浮层画布上：顶部居中一颗三色灯 + 倒计时 + 距离。w/h 是浮层位图尺寸，dens 是屏幕密度 */
    static void draw(Canvas c, int w, int h, Snap s, float scale, boolean dark, float dens) {
        if (c == null || s == null) return;
        float r = 8f * dens * scale;                   // 灯泡半径：按密度算，跟屏宽脱钩
        float gap = r * 2.9f;                          // 灯组内间距
        float cy = h * 0.075f;                         // 灯组中心高度
        float cx = w * 0.5f;

        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        // 底板：半透明圆角底，避免压在浅色背景上看不清
        p.setColor(dark ? 0x33000000 : 0x33FFFFFF);
        c.drawRoundRect(cx - gap, cy - r * 1.9f, cx + gap, cy + r * 1.9f, r, r, p);

        int[] cols = { 0xFFFF3B30, 0xFFFFC107, 0xFF34C759 };
        int[] order = { RED, YELLOW, GREEN };
        for (int i = 0; i < 3; i++) {
            boolean on = s.state == order[i];
            p.setColor(on ? cols[i] : (dark ? 0xFF2A2F38 : 0xFFD8DDE6));
            p.setAlpha(on ? 255 : 110);
            float x = cx + (i - 1) * gap;
            c.drawCircle(x, cy, r, p);
            if (on) { // 点亮的加一圈柔和外晕
                p.setColor(cols[i]);
                p.setAlpha(70);
                c.drawCircle(x, cy, r * 1.55f, p);
            }
            p.setAlpha(255);
        }

        Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
        t.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        t.setTextAlign(Paint.Align.CENTER);
        t.setColor(dark ? 0xFFF2F5F9 : 0xFF14171C);

        // 有倒计时（>0）显示秒数；否则显示相位文字（等待/通行/注意/黄闪），没有就退回灯色名
        boolean turnInBig = s.remainSec <= 0 && s.turn != null && !s.turn.isEmpty();
        String big = s.remainSec > 0 ? String.valueOf(s.remainSec)
                : (turnInBig ? s.turn : (s.state == RED ? "红灯" : s.state == YELLOW ? "黄灯" : "绿灯"));
        t.setTextSize(r * 2.2f);
        float ty = cy + r * 4.2f;
        c.drawText(big, cx, ty, t);

        StringBuilder sb = new StringBuilder();
        if (!turnInBig && s.turn != null && !s.turn.isEmpty()) sb.append(s.turn);
        if (s.distanceM >= 0) { if (sb.length() > 0) sb.append(" · "); sb.append(s.distanceM).append(" 米"); }
        if (sb.length() > 0) {
            t.setTextSize(r * 1.05f);
            t.setColor(dark ? 0xB3F2F5F9 : 0xB314171C);
            c.drawText(sb.toString(), cx, ty + r * 1.55f, t);
        }
        p.setColor(Color.TRANSPARENT);
    }
}
