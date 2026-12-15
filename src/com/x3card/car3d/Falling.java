package com.ljone.car3d;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.opengl.GLES30;

import com.ljone.car3d.gl.Attr;
import com.ljone.car3d.gl.Camera;
import com.ljone.car3d.gl.Geo;
import com.ljone.car3d.gl.Mat;
import com.ljone.car3d.gl.Mesh;
import com.ljone.car3d.gl.Obj3D;
import com.ljone.car3d.gl.Tex;

import java.nio.FloatBuffer;
import java.util.ArrayDeque;
import java.util.Random;

/**
 * 背景动效：金秋沙原飘落叶、雪境极光飘雪（照发行版 bgDynamic 的观感）。
 * <p>飘落：面向镜头的片（billboard），形状用 Canvas 现画的纹理（雪花=六瓣带分枝，叶子=贝塞尔叶片+叶脉，同原版 y.1 的 0x18 / 0x19 画法）。
 * <p>堆积（同原版「落叶保留：车身/地面」）：飘落点落到地面或车身朝上的表面后保留下来，覆盖量随时间从无到有铺满；
 * 车身点位在车模网格里按面积采样（法线朝上、非透明材质），贴着真实表面放。
 */
final class Falling {
    private static final int FLY_LEAF = 140, FLY_SNOW = 420;
    private static final int GROUND_LEAF = 620, GROUND_SNOW = 900;
    private static final int CAR_LEAF = 260, CAR_SNOW = 420;
    /** 从空到铺满的秒数 */
    private static final float FILL_SEC = 20f;

    final boolean snow;
    final Obj3D obj = new Obj3D();
    private final int nFly, nGround, nCar, nTotal;
    // 飘落
    private final float[] px, py, pz, vy, swayA, swayF, phase, spin, ang, size;
    // 地面堆积
    private final float[] gx, gy, gz, ga, gs;
    // 车身堆积
    private final float[] cx, cy, cz, cnx, cny, cnz, ca, cs;
    private boolean carSampled;
    private float cover;
    private float t;
    private final Attr pos;
    private final FloatBuffer fb;
    private final float[] quad;
    /** 相机基向量（右 / 上 / 前）与位置，每帧从相机矩阵取 */
    private final float[] cr = new float[3], cu = new float[3], cf = new float[3], cp = new float[3];

    // 只声明 varying：position / uv 由 Programs 的前缀统一注入（自己再声明一遍会重复定义、编译失败，就什么都不画）
    private static final String VS = "varying vec2 vUv;\nvoid main() { vUv = uv; gl_Position = projectionMatrix * modelViewMatrix * vec4(position, 1.0); }";
    private static final String FS = "uniform sampler2D tTex;\nuniform float uA;\nvarying vec2 vUv;\nvoid main() {\n" +
        "  vec4 c = texture2D(tTex, vUv);\n" +
        "  float a = c.a * uA;\n" +
        "  if (a < 0.02) discard;\n" +
        "  gl_FragColor = vec4(c.rgb, a);\n" +
        "}";

    Falling(boolean snow) {
        this.snow = snow;
        nFly = snow ? FLY_SNOW : FLY_LEAF;
        nGround = snow ? GROUND_SNOW : GROUND_LEAF;
        nCar = snow ? CAR_SNOW : CAR_LEAF;
        nTotal = nFly + nGround + nCar;

        px = new float[nFly]; py = new float[nFly]; pz = new float[nFly];
        vy = new float[nFly]; swayA = new float[nFly]; swayF = new float[nFly]; phase = new float[nFly];
        spin = new float[nFly]; ang = new float[nFly]; size = new float[nFly];
        gx = new float[nGround]; gy = new float[nGround]; gz = new float[nGround]; ga = new float[nGround]; gs = new float[nGround];
        cx = new float[nCar]; cy = new float[nCar]; cz = new float[nCar];
        cnx = new float[nCar]; cny = new float[nCar]; cnz = new float[nCar];
        ca = new float[nCar]; cs = new float[nCar];

        quad = new float[nTotal * 12];
        Random r = new Random(snow ? 7 : 3);
        for (int i = 0; i < nFly; i++) reset(i, r, true);
        // 地面堆积点：车周围环形区域随机（面积均匀），避开车身矩形
        for (int i = 0; i < nGround; i++) {
            for (int k = 0; k < 6; k++) {
                double a = r.nextDouble() * Math.PI * 2;
                double rad = 0.9 + 5.4 * Math.sqrt(r.nextDouble());
                float x = (float) (Math.cos(a) * rad), z = (float) (Math.sin(a) * rad);
                if (Math.abs(x) < 1.35f && Math.abs(z) < 2.75f) continue; // 车底下不铺
                gx[i] = x; gz[i] = z; break;
            }
            gy[i] = 0.012f + r.nextFloat() * 0.008f;
            ga[i] = r.nextFloat() * 6.283f;
            gs[i] = snow ? (0.055f + r.nextFloat() * 0.105f) : (0.045f + r.nextFloat() * 0.055f);
        }

        float[] uv = new float[nTotal * 8];
        int[] idx = new int[nTotal * 6];
        for (int i = 0; i < nTotal; i++) {
            int o = i * 8;
            // 位图第 0 行在上 → v=0 对应图像顶部（同 WallOverlay）
            uv[o] = 0; uv[o + 1] = 1; uv[o + 2] = 1; uv[o + 3] = 1; uv[o + 4] = 1; uv[o + 5] = 0; uv[o + 6] = 0; uv[o + 7] = 0;
            int q = i * 6, b = i * 4;
            idx[q] = b; idx[q + 1] = b + 1; idx[q + 2] = b + 2; idx[q + 3] = b; idx[q + 4] = b + 2; idx[q + 5] = b + 3;
        }
        Geo g = new Geo();
        pos = Attr.floats(quad, 3);
        fb = pos.buf.data.asFloatBuffer();
        g.set("position", pos);
        g.set("uv", Attr.floats(uv, 2));
        g.setIndex(Attr.index(idx, nTotal * 4));
        Mat m = Mat.shader(VS, FS);
        m.transparent = true;
        m.depthWrite = false;
        m.side = Mat.DOUBLE;
        m.blending = Mat.NORMAL;
        m.toneMapped = false;
        m.put("tTex", makeTex(snow));
        m.put("uA", snow ? 0.95f : 1.0f);
        Mesh mesh = new Mesh(g, m);
        mesh.frustumCulled = false;
        obj.add(mesh);
        cr[0] = 1; cu[1] = 1; cf[2] = -1; // 相机还没就位时先按默认朝向摆，等第一帧 update 纠正
        write();
    }

    /** 程序画粒子纹理（同原版 y.1.on(Canvas) 的思路）：雪花=六瓣主枝+每枝两对分枝+中心圆；落叶=贝塞尔叶片+中脉/侧脉 */
    private static Tex makeTex(boolean snow) {
        int S = 128;
        Bitmap bm = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bm);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        if (snow) {
            p.setColor(0xFFF3F9FF);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(S * 0.030f);
            p.setStrokeCap(Paint.Cap.ROUND);
            float ox = S / 2f, oy = S / 2f, R = S * 0.36f;
            for (int k = 0; k < 6; k++) {
                double a = Math.PI / 3.0 * k;
                float dx = (float) Math.cos(a), dy = (float) Math.sin(a);
                c.drawLine(ox, oy, ox + dx * R, oy + dy * R, p);
                float sx = ox + dx * R * 0.52f, sy = oy + dy * R * 0.52f;
                for (int sgn = -1; sgn <= 1; sgn += 2) {
                    float ex = ox + dx * R * 0.80f - sgn * dy * R * 0.22f;
                    float ey = oy + dy * R * 0.80f + sgn * dx * R * 0.22f;
                    c.drawLine(sx, sy, ex, ey, p);
                }
            }
            p.setStyle(Paint.Style.FILL);
            c.drawCircle(ox, oy, S * 0.035f, p);
        } else {
            float w = S, h = S;
            Path path = new Path();
            path.moveTo(0.50f * w, 0.93f * h);
            path.cubicTo(0.10f * w, 0.74f * h, 0.14f * w, 0.22f * h, 0.50f * w, 0.07f * h);
            path.cubicTo(0.86f * w, 0.22f * h, 0.90f * w, 0.74f * h, 0.50f * w, 0.93f * h);
            path.close();
            p.setShader(new LinearGradient(0, 0, 0, h, 0xFFF0A93A, 0xFFBF681C, Shader.TileMode.CLAMP));
            c.drawPath(path, p);
            p.setShader(null);
            p.setColor(0x7A4A2A10);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeWidth(S * 0.020f);
            c.drawLine(0.50f * w, 0.92f * h, 0.50f * w, 0.10f * h, p);
            p.setStrokeWidth(S * 0.014f);
            c.drawLine(0.50f * w, 0.60f * h, 0.26f * w, 0.46f * h, p);
            c.drawLine(0.50f * w, 0.60f * h, 0.74f * w, 0.46f * h, p);
            c.drawLine(0.50f * w, 0.38f * h, 0.30f * w, 0.26f * h, p);
            c.drawLine(0.50f * w, 0.38f * h, 0.70f * w, 0.26f * h, p);
        }
        Tex t = Tex.fromBitmap(bm);
        bm.recycle();
        t.generateMipmaps = false;
        t.minFilter = t.magFilter = GLES30.GL_LINEAR;
        t.wrapS = t.wrapT = GLES30.GL_CLAMP_TO_EDGE;
        t.srgb = false;
        return t;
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
        size[i] = snow ? (0.032f + r.nextFloat() * 0.040f) : (0.060f + r.nextFloat() * 0.050f);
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
        for (int i = 0; i < nFly; i++) {
            py[i] -= vy[i] * dt;
            ang[i] += spin[i] * dt;
            if (py[i] < 0.05f) reset(i, rnd, false);   // 落到底就回到上方
            else {
                float dx = px[i] - cp[0], dy = py[i] - cp[1], dz = pz[i] - cp[2];
                if (dx * dx + dy * dy + dz * dz < 5f) reset(i, rnd, false); // 飘到镜头前就挪走，别糊住画面
            }
        }
        if (cover < 1f) cover = Math.min(1f, cover + dt / FILL_SEC);
        write();
    }

    /** 车身采样点缓存：同一场景根（换车模后 root 会是新对象）只扫一次，切背景重建 Falling 时直接复用 */
    private static Obj3D sOwner;
    private static float[] sPts; // [x,y,z,nx,ny,nz] 每点 6 个
    private static int sCnt;
    private static final int CAR_PTS_MAX = 420;
    static void clearCarCache() { sOwner = null; sPts = null; sCnt = 0; }

    /** 在场景树里按面积采样车身上朝上的表面（车顶、引擎盖、后备箱盖等），只采一次；需要模型已完成加载。
     *  门、天窗、引擎盖这些部件被 hinge/slider 挂到了 root 下，所以遍历 root；充电桩、反射网格传入跳过 */
    void sampleCar(Obj3D rootObj, Obj3D skipA, Obj3D skipB) {
        if (carSampled || rootObj == null) return;
        carSampled = true;
        if (sOwner != rootObj || sPts == null) { // 换了车模/场景
            sOwner = rootObj;
            buildCarPts(rootObj, skipA, skipB);
        }
        if (sCnt == 0) return;
        Random r = rnd;
        for (int k = 0; k < nCar; k++) {
            int i = k % sCnt, o6 = i * 6;
            cx[k] = sPts[o6]; cy[k] = sPts[o6 + 1]; cz[k] = sPts[o6 + 2];
            cnx[k] = sPts[o6 + 3]; cny[k] = sPts[o6 + 4]; cnz[k] = sPts[o6 + 5];
            ca[k] = r.nextFloat() * 6.283f;
            cs[k] = snow ? (0.040f + r.nextFloat() * 0.070f) : (0.035f + r.nextFloat() * 0.045f);
        }
    }

    private static void buildCarPts(Obj3D rootObj, Obj3D skipA, Obj3D skipB) {
        sPts = null; sCnt = 0;
        rootObj.updateMatrixWorld(true);
        float[] tri = new float[4096 * 12]; // p0,p1,p2,n
        float[] area = new float[4096];
        int tc = 0;
        ArrayDeque<Obj3D> st = new ArrayDeque<>();
        st.push(rootObj);
        while (!st.isEmpty()) {
            Obj3D o = st.pop();
            if (o == skipA || o == skipB) continue;
            for (int i = 0; i < o.children.size(); i++) st.push(o.children.get(i));
            if (!(o instanceof Mesh)) continue;
            Mesh m = (Mesh) o;
            if (m.material == null || m.material.transparent) continue; // 玻璃不积
            Geo g = m.geometry;
            if (g == null) continue;
            Attr pt = g.attr("position");
            if (pt == null) continue;
            Attr ix = g.index;
            int cnt = ix != null ? ix.count : pt.count;
            float[] me = m.matrixWorld.e;
            for (int i = 0; i + 2 < cnt; i += 3) {
                int a = ix != null ? ix.idx(i) : i, b = ix != null ? ix.idx(i + 1) : i + 1, c = ix != null ? ix.idx(i + 2) : i + 2;
                float ax = tx(pt, a, me), ay = ty(pt, a, me), az = tz(pt, a, me);
                float bx = tx(pt, b, me), by = ty(pt, b, me), bz = tz(pt, b, me);
                float dx = tx(pt, c, me), dy = ty(pt, c, me), dz = tz(pt, c, me);
                float e1x = bx - ax, e1y = by - ay, e1z = bz - az;
                float e2x = dx - ax, e2y = dy - ay, e2z = dz - az;
                float nx = e1y * e2z - e1z * e2y, ny = e1z * e2x - e1x * e2z, nz = e1x * e2y - e1y * e2x;
                float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
                if (len < 1e-7f) continue;
                float nyN = ny / len;
                if (nyN < 0.72f) continue;                       // 只算朝上的面
                float cyv = (ay + by + dy) / 3f;
                if (cyv < 0.34f) continue;                       // 排除贴地的底盘/裙边
                if (cyv > 3.2f) continue;                        // 排除车顶以上的东西
                if (tc == area.length) {
                    tri = java.util.Arrays.copyOf(tri, tc * 2 * 12);
                    area = java.util.Arrays.copyOf(area, tc * 2);
                }
                int o12 = tc * 12;
                tri[o12] = ax; tri[o12 + 1] = ay; tri[o12 + 2] = az;
                tri[o12 + 3] = bx; tri[o12 + 4] = by; tri[o12 + 5] = bz;
                tri[o12 + 6] = dx; tri[o12 + 7] = dy; tri[o12 + 8] = dz;
                tri[o12 + 9] = nx / len; tri[o12 + 10] = nyN; tri[o12 + 11] = nz / len;
                area[tc] = len * 0.5f;
                tc++;
            }
        }
        if (tc == 0) return;
        double[] cum = new double[tc];
        double acc = 0;
        for (int i = 0; i < tc; i++) { acc += area[i]; cum[i] = acc; }
        sPts = new float[CAR_PTS_MAX * 6];
        Random r = new Random();
        for (int k = 0; k < CAR_PTS_MAX; k++) {
            double smp = r.nextDouble() * acc;
            int lo = 0, hi = tc - 1;
            while (lo < hi) { int mid = (lo + hi) >>> 1; if (cum[mid] < smp) lo = mid + 1; else hi = mid; }
            int o12 = lo * 12;
            float u = r.nextFloat(), v = r.nextFloat();
            if (u + v > 1f) { u = 1f - u; v = 1f - v; }
            float w0 = 1f - u - v;
            float nxx = tri[o12 + 9], nyy = tri[o12 + 10], nzz = tri[o12 + 11];
            int o6 = k * 6;
            sPts[o6] = tri[o12] * w0 + tri[o12 + 3] * u + tri[o12 + 6] * v + nxx * 0.004f;
            sPts[o6 + 1] = tri[o12 + 1] * w0 + tri[o12 + 4] * u + tri[o12 + 7] * v + nyy * 0.004f;
            sPts[o6 + 2] = tri[o12 + 2] * w0 + tri[o12 + 5] * u + tri[o12 + 8] * v + nzz * 0.004f;
            sPts[o6 + 3] = nxx; sPts[o6 + 4] = nyy; sPts[o6 + 5] = nzz;
        }
        sCnt = CAR_PTS_MAX;
    }

    private static float tx(Attr p, int i, float[] e) { return e[0] * p.getX(i) + e[4] * p.getY(i) + e[8] * p.getZ(i) + e[12]; }
    private static float ty(Attr p, int i, float[] e) { return e[1] * p.getX(i) + e[5] * p.getY(i) + e[9] * p.getZ(i) + e[13]; }
    private static float tz(Attr p, int i, float[] e) { return e[2] * p.getX(i) + e[6] * p.getY(i) + e[10] * p.getZ(i) + e[14]; }

    private final Random rnd = new Random();

    private void write() {
        int showG = (int) (cover * nGround), showC = carSampled ? (int) (cover * nCar) : 0;
        // —— 飘落片：面向镜头 ——
        for (int i = 0; i < nFly; i++) {
            float x = px[i] + (float) Math.sin(t * swayF[i] + phase[i]) * swayA[i] * 0.6f;
            float y = py[i], z = pz[i];
            float s = size[i], h = snow ? s : s * 0.62f;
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
        // —— 地面堆积（法线朝上） ——
        int g0 = nFly;
        for (int i = 0; i < nGround; i++) {
            int o = (g0 + i) * 12;
            if (i >= showG) { zero(o); continue; }
            lay(o, gx[i], gy[i], gz[i], 0f, 1f, 0f, gs[i], ga[i]);
        }
        // —— 车身堆积（贴着表面法线） ——
        int c0 = nFly + nGround;
        for (int i = 0; i < nCar; i++) {
            int o = (c0 + i) * 12;
            if (i >= showC) { zero(o); continue; }
            lay(o, cx[i], cy[i], cz[i], cnx[i], cny[i], cnz[i], cs[i], ca[i]);
        }
        fb.position(0);
        fb.put(quad);
        pos.buf.version++;
    }

    /** 贴在表面上的片：以 n 为法线建切平面，绕法线转 a */
    private void lay(int o, float x, float y, float z, float nx, float ny, float nz, float s, float a) {
        float h = snow ? s : s * 0.62f;
        // 参考向量：法线朝上时取 +X，否则取 +Y
        float rx = Math.abs(ny) > 0.9f ? 1f : 0f, ry = Math.abs(ny) > 0.9f ? 0f : 1f, rz = 0f;
        // t1 = normalize(cross(n, ref))
        float t1x = ny * rz - nz * ry, t1y = nz * rx - nx * rz, t1z = nx * ry - ny * rx;
        float l = (float) Math.sqrt(t1x * t1x + t1y * t1y + t1z * t1z);
        if (l < 1e-5f) { zero(o); return; }
        t1x /= l; t1y /= l; t1z /= l;
        // t2 = cross(n, t1)（均为单位向量，不必再归一）
        float t2x = ny * t1z - nz * t1y, t2y = nz * t1x - nx * t1z, t2z = nx * t1y - ny * t1x;
        float ca = (float) Math.cos(a), sa = (float) Math.sin(a);
        float bx = t1x * ca + t2x * sa, by = t1y * ca + t2y * sa, bz = t1z * ca + t2z * sa;
        float vx = -t1x * sa + t2x * ca, vy2 = -t1y * sa + t2y * ca, vz = -t1z * sa + t2z * ca;
        put(o, x - bx * s - vx * h, y - by * s - vy2 * h, z - bz * s - vz * h);
        put(o + 3, x + bx * s - vx * h, y + by * s - vy2 * h, z + bz * s - vz * h);
        put(o + 6, x + bx * s + vx * h, y + by * s + vy2 * h, z + bz * s + vz * h);
        put(o + 9, x - bx * s + vx * h, y - by * s + vy2 * h, z - bz * s + vz * h);
    }

    private void zero(int o) {
        quad[o] = quad[o + 1] = quad[o + 2] = 0;
        quad[o + 3] = quad[o + 4] = quad[o + 5] = 0;
        quad[o + 6] = quad[o + 7] = quad[o + 8] = 0;
        quad[o + 9] = quad[o + 10] = quad[o + 11] = 0;
    }

    private void put(int o, float x, float y, float z) {
        quad[o] = x; quad[o + 1] = y; quad[o + 2] = z;
    }

    /** 快速甩动车模时把已经积下的落叶/雪清掉：覆盖量归零，从零重新积 */
    void clearPile() { cover = 0f; }

    void dispose() { obj.removeFromParent(); }
}
