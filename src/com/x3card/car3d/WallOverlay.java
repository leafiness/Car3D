package com.ljone.car3d;

import android.graphics.Bitmap;
import android.graphics.Canvas;

import com.ljone.car3d.gl.Attr;
import com.ljone.car3d.gl.Camera;
import com.ljone.car3d.gl.Geo;
import com.ljone.car3d.gl.Mat;
import com.ljone.car3d.gl.Mesh;
import com.ljone.car3d.gl.Obj3D;
import com.ljone.car3d.gl.Renderer;
import com.ljone.car3d.gl.Tex;

/**
 * 壁纸上的 2D 浮层（状态条、红绿灯浮窗）：先画在离屏位图上，再当作贴图盖在 3D 场景之上。
 * 做法同发行版 CarWallpaper$Wall：Canvas → Bitmap → texImage2D → 一个贴图四边形（uR 那种矩形）。
 * 位图按画布原生分辨率 1:1；纹理用 NEAREST 采样，避免线性过滤把文字边缘二次柔化（发虚）；只有标记 dirty 时才重新上传。
 */
final class WallOverlay {
    private static final String VS = "varying vec2 vUv;\nvoid main() { vUv = uv; gl_Position = projectionMatrix * modelViewMatrix * vec4(position, 1.0); }";
    private static final String FS = "uniform sampler2D tTex;\nvarying vec2 vUv;\nvoid main() { vec4 c = texture2D(tTex, vUv); if (c.a < 0.004) discard; gl_FragColor = c; }";

    private Bitmap bmp;
    private Canvas canvas;
    private Tex tex;
    private boolean dirty = true;
    private Mat mat;
    private Mesh quad;
    private Obj3D sc;
    private final Camera cam = Camera.ortho(-1, 1, 1, -1, 0, 1);

    Canvas canvas() { return canvas; }
    Bitmap bitmap() { return bmp; }
    void dirty() { dirty = true; }
    boolean isDirty() { return dirty || tex == null; }
    boolean ready() { return bmp != null; }

    /** 按画布像素建位图；尺寸没变就不重建 */
    void resize(int w, int h) {
        w = Math.max(2, w);
        h = Math.max(2, h);
        if (bmp != null && bmp.getWidth() == w && bmp.getHeight() == h) return;
        bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        canvas = new Canvas(bmp);
        dirty = true;
    }

    void clear() {
        if (canvas == null) return;
        canvas.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
        dirty = true;
    }

    /** 盖在场景上画一帧（在 Stage.onDrawFrame 之后、eglSwapBuffers 之前调） */
    void draw(Renderer r) {
        if (bmp == null || canvas == null) return;
        if (mat == null) {
            mat = Mat.shader(VS, FS);
            mat.blending = Mat.NORMAL;
            mat.depthTest = false;
            mat.depthWrite = false;
            mat.toneMapped = false;
            mat.put("tTex", null);
            Geo g = new Geo();
            g.set("position", Attr.floats(new float[] {
                -1, -1, 0, 1, -1, 0, 1, 1, 0,
                -1, -1, 0, 1, 1, 0, -1, 1, 0 }, 3));
            // 位图第 0 行在上：屏幕上方（y=+1）取 v=0
            g.set("uv", Attr.floats(new float[] {
                0, 1, 1, 1, 1, 0,
                0, 1, 1, 0, 0, 0 }, 2));
            quad = new Mesh(g, mat);
            quad.frustumCulled = false;
            sc = new Obj3D();
            sc.add(quad);
        }
        if (dirty || tex == null) {
            Tex t = Tex.fromBitmap(bmp);
            // 位图与画布 1:1，NEAREST 直接取像素；LINEAR 会让半透明文字边缘被邻像素再混一次 → 发虚
            t.minFilter = t.magFilter = android.opengl.GLES30.GL_NEAREST;
            t.generateMipmaps = false;
            t.wrapS = t.wrapT = android.opengl.GLES30.GL_CLAMP_TO_EDGE;
            t.srgb = false; // 画布里已经是屏幕颜色，不再做 sRGB 换算（同发行版）
            if (tex != null) tex.dispose();
            tex = t;
            dirty = false;
        }
        mat.put("tTex", tex);
        boolean ac = r.autoClear;
        r.autoClear = false;
        r.render(sc, cam);
        r.autoClear = ac;
    }
}
