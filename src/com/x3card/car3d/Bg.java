package com.ljone.car3d;

import android.content.res.AssetManager;
import android.opengl.GLES30;

import com.ljone.car3d.gl.Camera;
import com.ljone.car3d.gl.Geo;
import com.ljone.car3d.gl.Attr;
import com.ljone.car3d.gl.Mat;
import com.ljone.car3d.gl.Mesh;
import com.ljone.car3d.gl.Obj3D;
import com.ljone.car3d.gl.Renderer;
import com.ljone.car3d.gl.Tex;
import com.ljone.car3d.gl.Val;
import com.ljone.car3d.gl.V3;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;

/**
 * 车况页的背景：影棚 / 暖调 / 冷调三套径向渐变（椭圆 75%×46%、中心在 50% 60%，在 sRGB 里插值，同 CSS），
 * 深色是盖在上面的一层（椭圆 72%×44%），切换时按透明度淡入淡出；图片背景铺满（cover）再盖一层黑色压暗。
 * 沙丘（kind=4）照车机发行版的增强版：白天 / 夜间全景按主题深浅混合，地面用沙纹贴图按相机射线铺到地平线。
 * 每帧在场景之前画（网页版是透明画布叠在 CSS 背景上：先画背景再按同样的混合画场景，结果一样）
 */
final class Bg {
    /** 浅色三站、深色三站（sRGB 0～1） */
    private static final int[][] LIGHT = { { 0xffffff, 0xf0f2f5, 0xdde1e7 }, { 0xfffaf3, 0xf3ebe0, 0xe2d6c6 }, { 0xf6fbff, 0xe4edf7, 0xcbd9ea } };
    private static final int[][] DARK = { { 0x2b3038, 0x16191e, 0x0b0c0f }, { 0x3b3027, 0x1c1612, 0x0d0a08 }, { 0x1f2d42, 0x101824, 0x060a10 } };
    /** 沙丘渐变兜底色（原 APK a.1 里写死的 uTop/uMid/uHor） */
    private static final int DUNE_TOP = 0x14264b, DUNE_MID = 0x2b4374, DUNE_HOR = 0x4a679f;
    /** 0 影棚、1 暖调、2 冷调、3 图片、4 沙丘日夜 */
    int kind;
    /** 深色那层的不透明度（0.6 秒渐变由车况页算好给过来）、图片的压暗 */
    float darkK, dim = 0.25f;
    Tex image;
    /** 沙丘素材：白天全景、夜间全景、白天沙地、夜间沙地。只解一次，留在 Bg 上（跟着画布走） */
    Tex duneDay, duneNight, sandDay, sandNight;
    private Mat mat;
    private Mesh quad;
    private Obj3D sc;
    private final Camera cam = Camera.ortho(-1, 1, 1, -1, 0, 1);
    /** 全景偏移照原 APK：uYaw = wrap(当前视角 - 默认视角) * 0.477，uDunePanY = clamp((当前俯仰 - 默认俯仰)*0.1) */
    private static final float PANO_YAW_SCALE = 0.477f; // 0x3ef47645
    /** 全景图里「天空→沙丘」的接续行（v，实测 dune-day 0.438 / dune-pano 0.432，取 0.435）；
     *  用它把接续线摆到屏幕中央，照片里的沙地才能和真实地面接上 */
    private static final float PANO_HORIZON = 0.435f;

    private static float[] rgb(int c) { return new float[] { ((c >> 16) & 255) / 255f, ((c >> 8) & 255) / 255f, (c & 255) / 255f }; }
    private static float[] mix3(int[] a, int[] b, float k) {
        float[] x = rgb(a[0]), y = rgb(b[0]);
        return new float[] { x[0] + (y[0] - x[0]) * k, x[1] + (y[1] - x[1]) * k, x[2] + (y[2] - x[2]) * k };
    }

    /** 从 assets 读一张沙丘图（在 GL 线程调；Tex 到第一次用时才解码上传）
     *  采样参数逐项照发行版 P.Y(String,Z) 反编译：
     *   - min=0x2703 LINEAR_MIPMAP_LINEAR, mag=0x2601 LINEAR, generateMipmaps=true（v2.g=1）
     *   - 全景(p2=false)：wrapS=0x2901 REPEAT, wrapT=0x812F CLAMP_TO_EDGE
     *   - 沙地(p2=true) ：wrapS=wrapT=0x8370 MIRRORED_REPEAT
     *   - anisotropy=4（v2.B=4）
     *  全景横向 u=0.5+uYaw+... 会越过 [0,1]，wrapS 必须 REPEAT，
     *  否则 CLAMP 会把越界那一行拉成竖条纹（这正是之前越改越差的原因）。 */
    private static Tex assetTex(AssetManager am, String name, boolean sand) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        try (InputStream in = am.open(name)) {
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        Tex t = new Tex();
        t.src = ByteBuffer.wrap(out.toByteArray());
        t.srgb = false; // 背景直接按图片里的 sRGB 颜色输出，不让硬件再解一次
        t.generateMipmaps = true;
        t.minFilter = GLES30.GL_LINEAR_MIPMAP_LINEAR; // 0x2703
        t.magFilter = GLES30.GL_LINEAR;               // 0x2601
        t.wrapS = sand ? GLES30.GL_MIRRORED_REPEAT : GLES30.GL_REPEAT; // 0x8370 / 0x2901
        t.wrapT = sand ? GLES30.GL_MIRRORED_REPEAT : GLES30.GL_CLAMP_TO_EDGE; // 0x8370 / 0x812F
        t.anisotropy = 4; // 0x4
        return t;
    }

    /** 沙丘背景的素材读一次；读不到就退回普通渐变（不影响车况页） */
    boolean loadDune(AssetManager am) {
        if (duneDay != null) return true;
        try {
            duneDay = assetTex(am, "dune-day.jpg", false);
            duneNight = assetTex(am, "dune-pano.jpg", false);
            sandDay = assetTex(am, "sand-day.jpg", true);
            sandNight = assetTex(am, "sand-night.jpg", true);
        } catch (Exception e) {
            duneDay = duneNight = sandDay = sandNight = null;
            android.util.Log.w("car3d", "沙丘背景素材读不出来", e);
            return false;
        }
        return true;
    }

    private static final String FRAG =
        "uniform vec3 uL0, uL1, uL2, uD0, uD1, uD2, uTop, uMid, uHor;\n" +
        "uniform float uK, uDim, uImg, uDuneImg, uDuneDay, uDuneNight, uYaw, uDunePanY;\n" +
        "uniform float uSandDay, uSandNight, uEl, uTanFov;\n" +
        "uniform vec2 uRes, uImgS, uDuneS;\n" +
        "uniform vec3 uCamPos, uCamF, uCamR, uCamU;\n" +
        "uniform sampler2D tImg, tDuneDay, tDuneNight, tSandDay, tSandNight;\n" +
        "vec3 grad(vec2 p, vec2 e, float s, vec3 a, vec3 b, vec3 c) { float t = length(vec2((p.x - 0.5) / e.x, (p.y - 0.6) / e.y)); return t < s ? mix(a, b, t / s) : mix(b, c, clamp((t - s) / (1.0 - s), 0.0, 1.0)); }\n" +
        "vec3 duneGrad(float y) { vec3 c = mix(uHor, uMid, smoothstep(0.0, 0.6, y)); c = mix(c, uTop, smoothstep(0.6, 1.0, y)); return c; }\n" +
        "void main() {\n" +
        "  vec2 p = vec2(gl_FragCoord.x / uRes.x, 1.0 - gl_FragCoord.y / uRes.y);\n" +
        "  vec3 c;\n" +
        "  if (uImg > 0.5) { vec2 q = (p - 0.5) * uImgS + 0.5; vec3 ic = texture2D(tImg, vec2(q.x, q.y)).rgb; c = mix(ic, ic * ic, uDim); }\n" +
        "  else if (uDuneImg > 0.5) {\n" +
        "    float u = 0.5 + uYaw + uDuneS.x * (p.x - 0.5);\n" +
        "    float v = clamp(0.5 + uDuneS.y * (p.y - 0.5) * 0.88 + uDunePanY, 0.004, 0.996);\n" +
        "    vec3 cd = uDuneDay > 0.5 ? texture2D(tDuneDay, vec2(u, v)).rgb : duneGrad(p.y);\n" +
        "    vec3 cn = uDuneNight > 0.5 ? texture2D(tDuneNight, vec2(u, v)).rgb : duneGrad(p.y);\n" +
        "    c = mix(cd, cn, uK);\n" +
        "    vec2 q = vec2(p.x * 2.0 - 1.0, 1.0 - p.y * 2.0);\n" +
        "    vec3 rd = normalize(uCamF + uCamR * (q.x * uTanFov * uRes.x / max(1.0, uRes.y)) + uCamU * (q.y * uTanFov));\n" +
        // 门槛从 0.30 降到 0.10：原来接近平视（俯角 0.2 左右）时地面层完全不出现，
        // 只看到全景里"远处的沙丘"，车脚下没有沙地，看着像车浮在沙丘上方
        "    if (uEl > 0.10 && rd.y < -0.02) {\n" +
        "      float t = -uCamPos.y / rd.y;\n" +
        "      if (t > 0.0) {\n" +
        "        vec2 xz = uCamPos.xz + rd.xz * t;\n" +
        "        float dist = length(rd.xz * t);\n" +
        "        vec2 gu = xz * 0.10;\n" +
        "        vec3 sd = uSandDay > 0.5 ? texture2D(tSandDay, gu).rgb : cd;\n" +
        "        vec3 sn = uSandNight > 0.5 ? texture2D(tSandNight, gu).rgb : cn;\n" +
        "        vec3 gc = mix(sd, sn, uK);\n" +
        // 地面权重：俯角稍大就完全接管（原来到 0.90 才满，中途与全景图大面积叠加，看起来像两张背景重叠）；
        // 远处仍渐隐回全景，保留地平线的沙丘起伏。门槛跟着外层一起降到 0.10，接近平视时车脚下也有沙地
        "        float gw = smoothstep(0.10, 0.34, uEl) * smoothstep(0.015, 0.16, -rd.y) * (1.0 - smoothstep(170.0, 520.0, dist));\n" +
        "        c = mix(c, gc, gw);\n" +
        "      }\n" +
        "    }\n" +
        "  }\n" +
        "  else c = mix(grad(p, vec2(0.75, 0.46), 0.46, uL0, uL1, uL2), grad(p, vec2(0.72, 0.44), 0.52, uD0, uD1, uD2), uK);\n" +
        "  gl_FragColor = vec4(c, 1.0);\n" +
        "}";

    void draw(Renderer r, int bw, int bh, float W, float H, Camera camera) {
        if (mat == null) {
            mat = Mat.shader("void main() { gl_Position = vec4(position.xy, 0.0, 1.0); }", FRAG);
            mat.blending = Mat.NO_BLENDING; mat.depthTest = false; mat.depthWrite = false; mat.toneMapped = false;
            for (String k : new String[] { "uL0", "uL1", "uL2", "uD0", "uD1", "uD2", "uTop", "uMid", "uHor", "uRes", "uImgS", "uDuneS",
                "uCamPos", "uCamF", "uCamR", "uCamU" }) mat.uniforms.put(k, new Val(null));
            for (String k : new String[] { "uK", "uDim", "uImg", "uDuneImg", "uDuneDay", "uDuneNight", "uYaw", "uDunePanY",
                "uSandDay", "uSandNight", "uEl", "uTanFov" }) mat.uniforms.put(k, new Val(0f));
            for (String k : new String[] { "tImg", "tDuneDay", "tDuneNight", "tSandDay", "tSandNight" }) mat.uniforms.put(k, new Val(null));
            Geo g = new Geo();
            g.set("position", Attr.floats(new float[] { -1, -1, 0, 3, -1, 0, -1, 3, 0 }, 3));
            quad = new Mesh(g, mat);
            quad.frustumCulled = false;
            sc = new Obj3D();
            sc.add(quad);
        }
        int k = Math.min(2, kind);
        String[] n = { "uL0", "uL1", "uL2" }, d = { "uD0", "uD1", "uD2" };
        for (int i = 0; i < 3; i++) { mat.uniforms.get(n[i]).v = rgb(LIGHT[k][i]); mat.uniforms.get(d[i]).v = rgb(DARK[k][i]); }
        mat.uniforms.get("uK").v = darkK;
        mat.uniforms.get("uRes").v = new float[] { bw, bh };
        boolean img = kind == 3 && image != null;
        mat.uniforms.get("uImg").v = img ? 1f : 0f;
        mat.uniforms.get("uDim").v = kind == 3 ? dim : 0f;
        mat.uniforms.get("tImg").v = image;
        if (img) { // cover：短的那边撑满，长的那边裁掉
            float ia = image.width / (float) Math.max(1, image.height), va = W / Math.max(1f, H);
            mat.uniforms.get("uImgS").v = ia > va ? new float[] { va / ia, 1 } : new float[] { 1, ia / va };
        } else mat.uniforms.get("uImgS").v = new float[] { 1, 1 };
        // 沙丘：全景按相机方位横向滚动，深/浅色切白天/夜间全景，地面按相机射线铺沙纹
        boolean dune = kind == 4 && duneDay != null && duneNight != null;
        mat.uniforms.get("uDuneImg").v = dune ? 1f : 0f;
        mat.uniforms.get("uDuneDay").v = duneDay != null ? 1f : 0f;
        mat.uniforms.get("uDuneNight").v = duneNight != null ? 1f : 0f;
        mat.uniforms.get("uSandDay").v = sandDay != null ? 1f : 0f;
        mat.uniforms.get("uSandNight").v = sandNight != null ? 1f : 0f;
        mat.uniforms.get("tDuneDay").v = duneDay;
        mat.uniforms.get("tDuneNight").v = duneNight;
        mat.uniforms.get("tSandDay").v = sandDay;
        mat.uniforms.get("tSandNight").v = sandNight;
        mat.uniforms.get("uTop").v = rgb(DUNE_TOP);
        mat.uniforms.get("uMid").v = rgb(DUNE_MID);
        mat.uniforms.get("uHor").v = rgb(DUNE_HOR);
        V3 fw = camera != null ? camera.getWorldDirection(new V3()) : new V3(0, -0.2f, -1);
        // 原 APK 直接把当前视角的方位角 az / 俯仰角 el 传进来；这里从相机朝向还原（lookAt 目标即视角中心）
        float az = (float) Math.atan2(-fw.x, -fw.z);
        float el = (float) Math.asin(Math.max(-1f, Math.min(1f, -fw.y)));
        Settings st = Settings.inst();
        float homeAz = st != null ? st.num("viewAz") : -0.72f;
        float homeEl = st != null ? st.num("viewEl") : 0.2f;
        float[] e = camera != null ? camera.matrixWorld.e : null;
        float[] right = e != null ? unit(e[0], e[1], e[2]) : new float[] { 1, 0, 0 };
        float[] up = e != null ? unit(e[4], e[5], e[6]) : new float[] { 0, 1, 0 };
        mat.uniforms.get("uCamF").v = new float[] { fw.x, fw.y, fw.z };
        mat.uniforms.get("uCamR").v = right;
        mat.uniforms.get("uCamU").v = up;
        mat.uniforms.get("uCamPos").v = camera != null
            ? new float[] { camera.position.x, camera.position.y, camera.position.z } : new float[] { 0, 3, 8 };
        mat.uniforms.get("uEl").v = el;
        mat.uniforms.get("uTanFov").v = camera != null && camera.persp && camera.projectionMatrix.e[5] != 0
            ? 1f / camera.projectionMatrix.e[5] : 0.24f;
        // 原 APK 的 a.j / a.k：全景横向偏航与上下平移都取「当前视角 - 默认视角」
        float yaw = az - homeAz;
        while (yaw > Math.PI) yaw -= (float) (2 * Math.PI);
        while (yaw < -Math.PI) yaw += (float) (2 * Math.PI);
        mat.uniforms.get("uYaw").v = yaw * PANO_YAW_SCALE;
        // 全景上下偏移：原版是 (俯仰差 × 0.1, 夹 ±0.04)，几乎不动；这里改成两部分——
        //   1) 常量 PANO_HORIZON-0.5：把「沙丘↔沙地」的接续线放到屏幕垂直中央（默认视角）。车脚在中线下方，
        //      接续线居中后车就站在沙地上，不会像之前那样浮在远处沙丘上方；
        //   2) 俯仰差 ×1.0：上下滑动时全景跟着一起走。
        // 上限 ±0.30（v 在着色器里夹 0.004~0.996，偏移过大边缘会被拉伸）
        float panY = PANO_HORIZON - 0.5f + (el - homeEl);
        mat.uniforms.get("uDunePanY").v = Math.max(-0.30f, Math.min(0.30f, panY));
        if (dune && duneDay.width > 0) {
            // 原 APK a.draw() 的 uDuneS（逐行核对 smali 寄存器）：v7=纹理宽高比，v9=视口宽高比，
            // v7>v9 → [v9/v7, 1.0f]；否则 [1.0f, v7/v9]。另一个分量是 1.0（v5=0x3f800000），不是 0。
            // 注：若误写成 0，竖屏上全景只剩一行像素被上下拉满，整屏出现细竖条纹（715 的教训）。
            float ia = duneDay.width / (float) Math.max(1, duneDay.height), va = W / Math.max(1f, H);
            mat.uniforms.get("uDuneS").v = ia > va ? new float[] { va / ia, 1 } : new float[] { 1, ia / va };
        } else mat.uniforms.get("uDuneS").v = new float[] { 1, 1 };
        boolean ac = r.autoClear;
        r.autoClear = false;
        r.render(sc, cam);
        r.autoClear = ac;
        if (kind == 3 && image == null) { GLES30.glClearColor(0x1a / 255f, 0x1c / 255f, 0x20 / 255f, 1); GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT); }
    }

    private static float[] unit(float x, float y, float z) {
        float l = (float) Math.sqrt(x * x + y * y + z * z);
        return l > 1e-6f ? new float[] { x / l, y / l, z / l } : new float[] { 0, 0, 0 };
    }
}
