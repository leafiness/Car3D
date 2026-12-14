package com.ljone.car3d;

import com.ljone.car3d.gl.Attr;
import com.ljone.car3d.gl.Camera;
import com.ljone.car3d.gl.Geo;
import com.ljone.car3d.gl.Mat;
import com.ljone.car3d.gl.Mesh;
import com.ljone.car3d.gl.Obj3D;

import java.nio.FloatBuffer;
import java.util.Random;

/**
 * 背景动效：金秋沙原飘落叶、雪境极光飘雪（简化版，照发行版 bgDynamic 的观感）。
 * 一对小四边形挂在场景里，逐帧按相机基向量摆成面向镜头的片（billboard），CPU 算位置、改顶点缓冲版本号重传。
 * 不做原版的「落叶堆积在车身/地面」和在线天气（雨/雪/雾切换）。
 */
final class Falling {
    private static final int LEAF_N = 160, SNOW_N = 450;
    /** true = 雪，false = 落叶 */
    final boolean snow;
    final Obj3D obj = new Obj3D();
    private final int n;
    private final float[] px, py, pz, vy, swayA, swayF, phase, size, spin, ang;
    private final Attr pos;
    private final FloatBuffer fb;
    private final float[] quad;
    /** 相机基向量（右 / 上 / 前）与位置，每帧从相机矩阵取 */
    private final float[] cr = new float[3], cu = new float[3], cf = new float[3], cp = new float[3];
    private float t;

    // 只声明 varying：position / uv 由 Programs 的前缀统一注入（自己再声明一遍会重复定义、编译失败，就什么都不画）
    private static final String VS = "varying vec2 vUv;\nvoid main() { vUv = uv; gl_Position = projectionMatrix * modelViewMatrix * vec4(position, 1.0); }";
    private static final String FS = "uniform float uSnow;\nuniform vec3 uCol;\nvarying vec2 vUv;\nvoid main() {\n" +
        "  if (uSnow > 0.5) { float d = length(vUv - vec2(0.5)); float a = 1.0 - smoothstep(0.26, 0.5, d); if (a <= 0.01) discard; gl_FragColor = vec4(uCol, a * 0.80); }\n" +
        "  else { float d = length((vUv - vec2(0.5)) * vec2(1.0, 2.2)); float a = 1.0 - smoothstep(0.26, 0.5, d); if (a <= 0.01) discard; vec3 c = mix(uCol * 0.60, uCol, vUv.y); gl_FragColor = vec4(c, a * 0.95); }\n" +
        "}";

    Falling(boolean snow) {
        this.snow = snow;
        this.n = snow ? SNOW_N : LEAF_N;
        px = new float[n]; py = new float[n]; pz = new float[n];
        vy = new float[n]; swayA = new float[n]; swayF = new float[n]; phase = new float[n];
        size = new float[n]; spin = new float[n]; ang = new float[n];
        quad = new float[n * 12];
        Random r = new Random(snow ? 7 : 3);
        for (int i = 0; i < n; i++) reset(i, r, true);
        float[] uv = new float[n * 8];
        int[] idx = new int[n * 6];
        for (int i = 0; i < n; i++) {
            int o = i * 8;
            uv[o] = 0; uv[o + 1] = 0; uv[o + 2] = 1; uv[o + 3] = 0; uv[o + 4] = 1; uv[o + 5] = 1; uv[o + 6] = 0; uv[o + 7] = 1;
            int q = i * 6, b = i * 4;
            idx[q] = b; idx[q + 1] = b + 1; idx[q + 2] = b + 2; idx[q + 3] = b; idx[q + 4] = b + 2; idx[q + 5] = b + 3;
        }
        Geo g = new Geo();
        pos = Attr.floats(quad, 3);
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
        m.put("uCol", snow ? new float[] { 0.96f, 0.97f, 1f } : new float[] { 0.86f, 0.50f, 0.14f });
        Mesh mesh = new Mesh(g, m);
        mesh.frustumCulled = false;
        obj.add(mesh);
        cr[0] = 1; cu[1] = 1; cf[2] = -1; // 相机还没就位时先按默认朝向摆，等第一帧 update 纠正
        write();
    }

    private void reset(int i, Random r, boolean initial) {
        // 水平范围 [±4m] 绕着车，太靠近镜头会把片糊满半屏，所以重试几次换个地方
        for (int k = 0; k < 4; k++) {
            px[i] = (r.nextFloat() - 0.5f) * 8f;
            pz[i] = (r.nextFloat() - 0.5f) * 8f - 1f;
            float dx = px[i] - cp[0], dz = pz[i] - cp[2];
            if (dx * dx + dz * dz > 7f) break;
        }
        py[i] = initial ? (0.15f + r.nextFloat() * 4.6f) : (4.3f + r.nextFloat() * 0.7f);
        vy[i] = snow ? (0.45f + r.nextFloat() * 0.45f) : (0.40f + r.nextFloat() * 0.50f);
        swayA[i] = snow ? (0.05f + r.nextFloat() * 0.10f) : (0.25f + r.nextFloat() * 0.45f);
        swayF[i] = 0.4f + r.nextFloat() * 1.1f;
        phase[i] = r.nextFloat() * 6.283f;
        size[i] = snow ? (0.022f + r.nextFloat() * 0.035f) : (0.060f + r.nextFloat() * 0.050f);
        spin[i] = snow ? (r.nextFloat() - 0.5f) * 1.2f : (r.nextFloat() - 0.5f) * 2.2f;
        ang[i] = r.nextFloat() * 6.283f;
    }

    void update(float dt, Camera cam) {
        if (cam == null) return;
        cam.updateMatrixWorld(true); // place() 刚改过机位，先算准世界矩阵再取基向量
        float[] e = cam.matrixWorld.e;
        cr[0] = e[0]; cr[1] = e[1]; cr[2] = e[2];      // 右
        cu[0] = e[4]; cu[1] = e[5]; cu[2] = e[6];      // 上
        cf[0] = -e[8]; cf[1] = -e[9]; cf[2] = -e[10];  // 前（相机看向 -Z）
        cp[0] = e[12]; cp[1] = e[13]; cp[2] = e[14];
        t += dt;
        for (int i = 0; i < n; i++) {
            py[i] -= vy[i] * dt;
            ang[i] += spin[i] * dt;
            if (py[i] < 0.05f) reset(i, rnd, false);   // 落到底就回到上方（不做堆积）
            else {
                float dx = px[i] - cp[0], dy = py[i] - cp[1], dz = pz[i] - cp[2];
                if (dx * dx + dy * dy + dz * dz < 5f) reset(i, rnd, false); // 飘到镜头前就挪走，别糊住画面
            }
        }
        write();
    }

    private final Random rnd = new Random();

    /** 按相机基向量把每个片摆成面向镜头的四边形（片在屏幕平面内旋转，任何角度都不会退化成一条线） */
    private void write() {
        for (int i = 0; i < n; i++) {
            float x = px[i] + (float) Math.sin(t * swayF[i] + phase[i]) * swayA[i] * 0.6f;
            float y = py[i], z = pz[i];
            float s = size[i], h = snow ? s : s * 0.62f;   // 叶子扁一点
            // 在镜头背后或几乎贴脸的，收成一点（深度测试自然会挡住车后的）
            if ((x - cp[0]) * cf[0] + (y - cp[1]) * cf[1] + (z - cp[2]) * cf[2] < 0.45f) { s = 0; h = 0; }
            float ca = (float) Math.cos(ang[i]), sa = (float) Math.sin(ang[i]);
            float ux = cr[0] * ca + cu[0] * sa, uy = cr[1] * ca + cu[1] * sa, uz = cr[2] * ca + cu[2] * sa;
            float vx = cu[0] * ca - cr[0] * sa, vy2 = cu[1] * ca - cr[1] * sa, vz = cu[2] * ca - cr[2] * sa;
            int o = i * 12;
            put(o, x - ux * s - vx * h, y - uy * s - vy2 * h, z - uz * s - vz * h);
            put(o + 3, x + ux * s - vx * h, y + uy * s - vy2 * h, z + uz * s - vz * h);
            put(o + 6, x + ux * s + vx * h, y + uy * s + vy2 * h, z + uz * s + vz * h);
            put(o + 9, x - ux * s + vx * h, y - uy * s + vy2 * h, z - uz * s + vz * h);
        }
        fb.position(0);
        fb.put(quad);
        pos.buf.version++;
    }

    private void put(int o, float x, float y, float z) {
        quad[o] = x; quad[o + 1] = y; quad[o + 2] = z;
    }

    void dispose() { obj.removeFromParent(); }
}
