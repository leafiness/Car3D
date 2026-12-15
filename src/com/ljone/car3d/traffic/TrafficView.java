package com.ljone.car3d.traffic;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;

/** 红绿灯牌面的 2D 绘制（车况页 HUD 与壁纸浮层共用）。参照发行版 TrafficView 的配色与布局。 */
final class TrafficView {
    static final int RED = 1, YELLOW = 2, GREEN = 3;

    /** 壁纸浮层用：顶部居中一组三色灯 + 倒计时 + 距离 */
    static void draw(Canvas c, int w, int h, LightDisp[] ds, int dist, float scale, boolean dark, float dens) {
        if (c == null || ds == null || ds.length == 0) return;
        LightDisp d = ds[0];
        float r = 8f * dens * Math.max(0.35f, scale);
        float gap = r * 2.9f;
        float cy = h * 0.075f;
        float cx = w * 0.5f;

        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(dark ? 0x33000000 : 0x33FFFFFF);
        c.drawRoundRect(new RectF(cx - gap, cy - r * 1.9f, cx + gap + r * 0.5f, cy + r * 1.9f), r, r, p);

        int[] cols = { 0xFFFF3B30, 0xFFFFC107, 0xFF34C759 };
        int[] order = { RED, YELLOW, GREEN };
        int col = stateColor(d.state, dark);
        for (int i = 0; i < 3; i++) {
            boolean on = d.state == order[i];
            p.setColor(on ? col : (dark ? 0xFF2A2F38 : 0xFFD8DDE6));
            p.setAlpha(on ? 255 : 110);
            c.drawCircle(cx + (i - 1) * gap, cy, r, p);
        }
        p.setAlpha(255);

        Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
        t.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        t.setTextAlign(Paint.Align.CENTER);
        t.setColor(dark ? 0xFFF2F5F9 : 0xFF14171C);
        String big = d.seconds > 0 ? String.valueOf(d.seconds) : d.label;
        if (big == null || big.length() == 0) big = "红绿灯";
        t.setTextSize(r * 2.0f);
        float ty = cy + r * 3.6f;
        c.drawText(big, cx, ty, t);
        if (dist >= 0) {
            t.setTextSize(r * 1.05f);
            t.setColor(dark ? 0xB3F2F5F9 : 0xB314171C);
            c.drawText(dist + " 米", cx, ty + r * 1.5f, t);
        }
    }

    static int stateColor(int state, boolean dark) {
        switch (state) {
            case RED: return Color.parseColor(dark ? "#FF5B5B" : "#E53935");
            case GREEN: return Color.parseColor(dark ? "#4ADE80" : "#00A64F");
            case YELLOW: return Color.parseColor(dark ? "#FFC53D" : "#E08A00");
            default: return Color.WHITE;
        }
    }
}
