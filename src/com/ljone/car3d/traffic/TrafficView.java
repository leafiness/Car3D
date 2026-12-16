package com.ljone.car3d.traffic;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;

/**
 * 红绿灯牌面绘制：系统字体 + 固定槽位。
 * 每个方向一个「状态色圆盘 + 白色方向箭头」，右侧是倒计时/相位文字；左边是先到路口距离「N米」。
 * 距离按 3 位数字占位、倒计时按 2 位占位，各元素间距固定；数字位数变化（如 18→9）或日期变化都不会让其它元素左右移动。
 */
public final class TrafficView {
    private static final Paint FILL = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint ARROW = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint TXT = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Path PATH = new Path();
    /** 距离数字固定占位位数（99 / 137 都不影响后面灯组位置） */
    private static final int DIST_DIGITS = 3;
    /** 倒计时固定占位位数（9 与 18 占同样宽度） */
    private static final int COUNT_DIGITS = 2;
    /** 全部用系统字体（不依赖 assets 字体） */
    private static final Typeface SYS = Typeface.DEFAULT;

    static {
        ARROW.setColor(Color.WHITE);
        ARROW.setStyle(Paint.Style.STROKE);
        ARROW.setStrokeCap(Paint.Cap.ROUND);
        ARROW.setStrokeJoin(Paint.Join.ROUND);
        TXT.setTypeface(SYS);
    }

    private TrafficView() { }

    static float discFor(float scale) { return scale * 1.15f; }

    static boolean valid(LightDisp d) {
        return d != null && d.dir >= 1 && d.dir <= 4 && d.state >= 1 && d.state <= 4;
    }

    static String text(LightDisp d) {
        if (d.label != null) return d.label;
        return String.valueOf(Math.max(0, d.seconds));
    }

    static String distNum(int dist) { return dist > 0 ? String.valueOf(dist) : null; }

    private static boolean isDigits(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < '0' || ch > '9') return false;
        }
        return true;
    }

    /** 当前字号下的数字格宽：取 0～9 里最宽的，保证每个数字占同样宽度 */
    static float digitW(Paint p) {
        float w = 0f;
        for (char ch = '0'; ch <= '9'; ch++) w = Math.max(w, p.measureText(String.valueOf(ch)));
        return w;
    }

    /** 倒计时/相位文字槽宽：数字按至少 2 位固定占位；中文标签（等待/通行…）取实测宽与 2 位中较大者 */
    static float textSlot(String s, float scale) {
        TXT.setTypeface(SYS);
        TXT.setTextSize(scale);
        float dw = digitW(TXT);
        float min = COUNT_DIGITS * dw;
        if (isDigits(s)) return Math.max(COUNT_DIGITS, s.length()) * dw;
        return Math.max(min, TXT.measureText(s));
    }

    /** 距离整块宽度：固定 3 位数字槽 + 间隔 + 小号「米」 */
    static float distWidth(int dist, float scale) {
        String n = distNum(dist);
        if (n == null) return 0f;
        TXT.setTypeface(SYS);
        TXT.setTextSize(scale);
        float dw = digitW(TXT);
        float ns = Math.max(DIST_DIGITS, n.length()) * dw;
        TXT.setTextSize(0.5f * scale);
        float wm = TXT.measureText("米");
        return ns + 0.12f * scale + wm;
    }

    /** 整组宽度（距离 + 各路口的圆盘与固定文字槽），与 draw 的排版完全一致 */
    public static float groupWidth(LightDisp[] ds, float scale, int dist) {
        if (ds == null || ds.length == 0 || scale <= 0) return 0f;
        float gap1 = 0.34f * scale, gap2 = 0.5f * scale;
        float total = 0f;
        int count = 0;
        for (LightDisp d : ds) {
            if (!valid(d)) continue;
            count++;
            total += discFor(scale) + gap1 + textSlot(text(d), scale);
        }
        if (count == 0) return 0f;
        if (count > 1) total += (count - 1) * gap2;
        float dw = distWidth(dist, scale);
        if (dw > 0) total += gap2 + dw;
        return total;
    }

    static int iconColor(int state) {
        if (state == 1) return 0xFFF0443B;
        if (state == 2) return 0xFF00B45A;
        return 0xFFFFB020;
    }

    static int stateColor(int state, boolean dark) {
        if (state == 1) return Color.parseColor(dark ? "#FF5B5B" : "#E53935");
        if (state == 2) return Color.parseColor(dark ? "#4ADE80" : "#00A64F");
        if (state == 3 || state == 4) return Color.parseColor(dark ? "#FFC53D" : "#E08A00");
        return Color.WHITE;
    }

    /** 轻投影：深色底（浅字）才加一点，浅色底深字不加，避免糊成黑团 */
    private static void shadow(Paint p, boolean dark, float sd) {
        if (dark) p.setShadowLayer(1.4f * sd, 0f, 0.5f * sd, 0x66000000);
        else p.clearShadowLayer();
    }

    private static void drawArrow(Canvas c, float cx, float cy, float r, int dir) {
        ARROW.setStrokeWidth(0.24f * r);
        c.save();
        if (dir == 1) c.rotate(-90f, cx, cy);
        else if (dir == 3) c.rotate(90f, cx, cy);
        Path p = PATH;
        if (dir == 4) {
            // 掉头：左竖线向上 → 顶部半圆弧 → 右短竖线，箭头在右侧向下
            p.reset();
            float a = 0.34f * r;
            float x1 = cx - a, x2 = cx + a;
            p.moveTo(x1, cy + 0.5f * r);
            p.lineTo(x1, cy - 0.09f * r);
            p.arcTo(new RectF(x1, cy - 0.42f * r, x2, cy + 0.24f * r), 180f, 180f, false);
            p.lineTo(x2, cy + 0.1f * r);
            c.drawPath(p, ARROW);
            p.reset();
            float h = 0.14f * r;
            p.moveTo(cx + h, cy - 0.1f * r);
            p.lineTo(x2, cy + h);
            p.lineTo(cx + 0.54f * r, cy - 0.1f * r);
            c.drawPath(p, ARROW);
        } else {
            // 直行向上箭头（左右转由 rotate 得到）
            p.reset();
            p.moveTo(cx, cy + 0.48f * r);
            p.lineTo(cx, cy - 0.18f * r);
            c.drawPath(p, ARROW);
            p.reset();
            float w = 0.32f * r;
            p.moveTo(cx - w, cy + 0.04f * r);
            p.lineTo(cx, cy - 0.28f * r);
            p.lineTo(cx + w, cy + 0.04f * r);
            c.drawPath(p, ARROW);
        }
        c.restore();
    }

    /**
     * 画一整组红绿灯 + 距离（系统字体，固定槽位宽）。
     * @param x 对齐点（alignLeft=true 时为左边界，否则为整组中心）
     * @param y 垂直中心
     * @param scale 字号/圆盘基准（圆盘直径 = 1.15*scale）
     * @param dark 深色底（换高亮文字色）
     * @param density 屏幕密度（投影用）
     * @param alignLeft true=左对齐，false=按 x 居中
     * @param tf 忽略，保留签名为兼容（统一用系统字体）
     * @param dist 到路口距离（米），<=0 不显示
     */
    public static void draw(Canvas c, float x, float y, float scale, LightDisp[] ds, boolean dark,
                            float density, boolean alignLeft, Typeface tf, int dist) {
        if (c == null || ds == null || ds.length == 0 || scale <= 0) return;
        int n = ds.length;
        boolean any = false;
        for (LightDisp d : ds) if (valid(d)) { any = true; break; }
        if (!any) return;

        float gap1 = 0.34f * scale;   // 圆盘与倒计时文字固定间距
        float gap2 = 0.5f * scale;    // 灯组之间 / 距离与灯组的固定间距
        float[] slots = new float[n];
        float total = 0f;
        int count = 0;
        for (int i = 0; i < n; i++) {
            LightDisp d = ds[i];
            if (!valid(d)) continue;
            slots[i] = textSlot(text(d), scale);
            total += discFor(scale) + gap1 + slots[i];
            count++;
        }
        if (count > 1) total += (count - 1) * gap2;

        String dn = distNum(dist);
        float dslot = 0f, wu = 0f, wd = 0f;
        if (dn != null) {
            TXT.setTypeface(SYS);
            TXT.setTextSize(scale);
            float dw = digitW(TXT);
            dslot = Math.max(DIST_DIGITS, dn.length()) * dw;
            TXT.setTextSize(0.5f * scale);
            wu = TXT.measureText("米");
            wd = dslot + 0.12f * scale + wu;
            total += gap2 + wd;
        }
        float x0 = alignLeft ? x : x - total / 2f;
        float sd = Math.max(1f, density);

        // ---------- 距离「N米」：数字固定 3 位槽，位数变化不推动灯组 ----------
        if (dn != null) {
            TXT.setTypeface(SYS);
            TXT.setTextSize(scale);
            Paint.FontMetrics fm = TXT.getFontMetrics();
            float base = y - (fm.ascent + fm.descent) / 2f;
            TXT.setColor(dark ? 0xFFEEF1F6 : 0xFF14171C);
            shadow(TXT, dark, sd);
            c.drawText(dn, x0, base, TXT);
            TXT.clearShadowLayer();
            TXT.setTextSize(0.5f * scale);
            c.drawText("米", x0 + dslot + 0.12f * scale, base, TXT);
            x0 += wd + gap2;
        }

        // ---------- 每个方向：圆盘 + 箭头 + 固定槽倒计时/相位文字 ----------
        for (int i = 0; i < n; i++) {
            LightDisp d = ds[i];
            if (!valid(d)) continue;
            float D = discFor(scale), r = D / 2f;
            float cx = x0 + r;
            FILL.setStyle(Paint.Style.FILL);
            FILL.setColor(iconColor(d.state));
            c.drawCircle(cx, y, r, FILL);
            drawArrow(c, cx, y, r, d.dir);
            TXT.setTypeface(SYS);
            TXT.setTextSize(scale);
            Paint.FontMetrics fm = TXT.getFontMetrics();
            float base = y - (fm.ascent + fm.descent) / 2f;
            TXT.setColor(stateColor(d.state, dark));
            shadow(TXT, dark, sd);
            c.drawText(text(d), x0 + D + gap1, base, TXT);
            TXT.clearShadowLayer();
            x0 += D + gap1 + slots[i] + gap2;
        }
    }
}
