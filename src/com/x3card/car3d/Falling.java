package com.ljone.car3d;

import com.ljone.car3d.gl.Attr;
import com.ljone.car3d.gl.Geo;
import com.ljone.car3d.gl.Mat;
import com.ljone.car3d.gl.Mesh;
import com.ljone.car3d.gl.Obj3D;

import java.util.Random;

/**
 * 背景动效：金秋沙原飘落叶、雪境极光飘雪（简化版，照发行版 bgDynamic 的观感）。
 * 做法：一堆小四边形挂在场景里，逐帧改顶点位置（CPU 算位置，顶点缓冲版本号一变就重传）。
 * 不做原版的「落叶堆积在车身/地面」和在线天气（雨/雪/雾切换）。
 */
final class Falling {
    private static final int LEAF_N = 42, SNOW_N = 150;
    /** true = 雪，false = 落叶 */
    final boolean snow;
    final Obj3D obj = new Obj3D();
    private final int n;
    private final float[] px, py, pz, vy, swayA, swayF, phase, size, spin, ang;
    private final Attr pos;
    private final java.nio.FloatBuffer fb;
    private float t;

    private static final String VS = "attribute vec3 position;\nattribute vec2 uv;\nvarying vec2 vUv;\nvoid main() { vUv = uv; gl_Position = projectionMatrix * modelViewMatrix * vec4(position, 1.0); }";
    private static final String FS = "uniform float uSnow;\nuniform vec3 uCol;\nvarying vec2 vUv;\nvoid main() {\n" +
        "  if (uSnow > 0.5) { float d = length(vUv - vec2(0.5)); float a = smoothstep(0.5, 0.34, d); if (a <= 0.01) discard; gl_FragColor = vec4(uCol, a * 0.85); }\n" +
        "  else { float d = length((vUv - vec2(0.5)) * vec2(1.0, 2.1)); float a = smoothstep(0.5, 0.33, d); if (a <= 0.01) discard; vec3 c = mix(uCol * 0.72, uCol, vUv.y); gl_FragColor = vec4(c, a * 0.95); }\n" +
        "}";

    Falling(boolean snow) {
        this.snow = snow;
        this.n = snow ? SNOW_N : LEAF_N;
        px = new float[n]; py = new float[n]; pz = new float[n];
        vy = new float[n]; swayA = new float[n]; swayF = new float[n]; phase = new float[n];
        size = new float[n]; spin = new float[n]; ang = new float[n];
        Random r = new Random(snow ? 7 : 3);
        for (int i = 0; i < n; i++) {
            reset(i, r, true);
            py[i] = 0.2f + r.nextFloat() * 3.4f; // 一开始就铺满高度
        }
        float[] v = new float[n * 12];   // 4 顶点 × 3 分量
        float[] uv = new float[n * 8];   // 4 顶点 × 2 分量
        int[] idx = new int[n * 6];
        for (int i = 0; i < n; i++) {
            int o = i * 8;
            uv[o] = 0; uv[o + 1] = 0; uv[o + 2] = 1; uv[o + 3] = 0; uv[o + 4] = 1; uv[o + 5] = 1; uv[o + 6] = 0; uv[o + 7] = 1;
            int q = i * 6, b = i * 4;
            idx[q] = b; idx[q + 1] = b + 1; idx[q + 2] = b + 2; idx[q + 3] = b; idx[q + 4] = b + 2; idx[q + 5] = b + 3;
        }
        Geo g = new Geo();
        pos = Attr.floats(v, 3);
        fb = pos.buf.data.asFloatBuffer();
        g.set("position", pos);
        g.set("uv", Attr.floats(uv, 2));
        g.setIndex(Attr.index(idx, n * 4)); // 顶点数 < 65536，内部用 16 位
        Mat m = Mat.shader(VS, FS);
        m.transparent = true;
        m.depthWrite = false;
        m.side = Mat.DOUBLE;
        m.blending = Mat.NORMAL;
        m.toneMapped = false;
        m.put("uSnow", snow ? 1f : 0f);
        m.put("uCol", snow ? new float[] { 0.97f, 0.98f, 1f } : new float[] { 0.82f, 0.46f, 0.13f });
        Mesh mesh = new Mesh(g, m);
        mesh.frustumCulled = false;
        obj.add(mesh);
        write();
    }

    private void reset(int i, Random r, boolean initial) {
        px[i] = (r.nextFloat() - 0.5f) * 10f;
        pz[i] = (r.nextFloat() - 0.5f) * 10f - 1f;
        py[i] = initial ? (0.2f + r.nextFloat() * 3.4f) : (2.8f + r.nextFloat() * 1.2f);
        vy[i] = snow ? (0.22f + r.nextFloat() * 0.22f) : (0.35f + r.nextFloat() * 0.4f);
        swayA[i] = snow ? (0.05f + r.nextFloat() * 0.12f) : (0.25f + r.nextFloat() * 0.5f);
        swayF[i] = 0.4f + r.nextFloat() * 1.1f;
        phase[i] = r.nextFloat() * 6.283f;
        size[i] = snow ? (0.018f + r.nextFloat() * 0.022f) : (0.05f + r.nextFloat() * 0.045f);
        spin[i] = snow ? (r.nextFloat() - 0.5f) * 1.2f : (r.nextFloat() - 0.5f) * 3.2f;
        ang[i] = r.nextFloat() * 6.283f;
    }

    void update(float dt) {
        t += dt;
        Random r = rnd;
        for (int i = 0; i < n; i++) {
            py[i] -= vy[i] * dt;
            if (py[i] < 0.03f) reset(i, r, false); // 落到底就回到上方（不做堆积）
            ang[i] += spin[i] * dt;
        }
        write();
    }

    private final Random rnd = new Random();

    /** 把每个四边形按位置/朝向写进顶点缓冲 */
    private void write() {
        float[] a = new float[n * 12];
        for (int i = 0; i < n; i++) {
            float x = px[i] + (float) Math.sin(t * swayF[i] + phase[i]) * swayA[i] * 0.6f;
            float y = py[i], z = pz[i];
            float s = size[i], ca = (float) Math.cos(ang[i]), sa = (float) Math.sin(ang[i]);
            float h = snow ? s : s * 0.62f;           // 叶子扁一点
            int o = i * 12;
            // 四角：(-1,-1) (1,-1) (1,1) (-1,1)，绕 Y 轴按 ang 转（雪片也转，视觉上更像颗粒在飘）
            put(a, o, x - ca * s, y - h, z - sa * s);
            put(a, o + 3, x + ca * s, y - h, z + sa * s);
            put(a, o + 6, x + ca * s, y + h, z + sa * s);
            put(a, o + 9, x - ca * s, y + h, z - sa * s);
        }
        fb.position(0);
        fb.put(a);
        pos.buf.version++;
    }

    private static void put(float[] a, int o, float x, float y, float z) {
        a[o] = x; a[o + 1] = y; a[o + 2] = z;
    }

    void dispose() {
        obj.removeFromParent();
    }
}
