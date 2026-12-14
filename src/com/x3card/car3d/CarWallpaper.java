package com.ljone.car3d;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES30;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.service.wallpaper.WallpaperService;
import android.util.Log;
import android.view.MotionEvent;
import android.view.SurfaceHolder;

import org.json.JSONObject;

import java.util.List;

/**
 * 车机桌面壁纸：把车况页那套 Stage + CarPage 搬进 WallpaperService 的 :wall 进程里跑。
 * 壁纸没有 Activity，塞不进 GLSurfaceView，所以自己用 EGL14 建上下文、开一条 GL 线程；
 * Stage 只认 Runner（post + requestRender），GLSurfaceView 和这里各实现一个。
 * 设置（背景风格、深浅色、画质、车模）和主进程共用同一份 SharedPreferences / filesDir。
 */
public final class CarWallpaper extends WallpaperService {
    private static final String TAG = "car3d-wall";

    @Override public Engine onCreateEngine() { return new Wall(); }

    private final class Wall extends Engine implements Stage.Runner {
        private HandlerThread thread;
        private Handler gl;
        private volatile boolean alive, visible = true, pending;
        private long lastDraw;
        private Settings settings;
        private Stage stage;
        private CarPage page;
        private EGLDisplay dpy;
        private EGLConfig cfg;
        private EGLContext ctx;
        private EGLSurface surf;

        @Override public void onCreate(SurfaceHolder holder) {
            super.onCreate(holder);
            settings = new Settings(getApplicationContext());
            thread = new HandlerThread("wall-gl", Process.THREAD_PRIORITY_DEFAULT);
            thread.start();
            gl = new Handler(thread.getLooper());
            alive = true;
            gl.post(() -> { init(holder.getSurface()); tick(); });
        }

        @Override public void glPost(Runnable r) { if (gl != null) gl.post(r); }
        @Override public void requestRender() { pending = true; }

        /** 建 EGL 上下文 → 建 Stage / CarPage → 先画一帧 */
        private void init(android.view.Surface surface) {
            if (stage != null || !alive) return;
            try {
                dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
                int[] ver = new int[2];
                if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) throw new IllegalStateException("eglInitialize 失败 " + Integer.toHexString(EGL14.eglGetError()));
                int[] attr = {
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 24, EGL14.EGL_STENCIL_SIZE, 0,
                    EGL14.EGL_RENDERABLE_TYPE, 0x40, // EGL_OPENGL_ES3_BIT_KHR
                    EGL14.EGL_NONE };
                EGLConfig[] cs = new EGLConfig[1];
                int[] n = new int[1];
                if (!EGL14.eglChooseConfig(dpy, attr, 0, cs, 0, 1, n, 0) || n[0] <= 0) throw new IllegalStateException("找不到能用的画布格式");
                cfg = cs[0];
                ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, new int[] { EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE }, 0);
                if (ctx == EGL14.EGL_NO_CONTEXT) throw new IllegalStateException("eglCreateContext 失败 " + Integer.toHexString(EGL14.eglGetError()));
                surf = EGL14.eglCreateWindowSurface(dpy, cfg, surface, new int[] { EGL14.EGL_NONE }, 0);
                if (surf == EGL14.EGL_NO_SURFACE) throw new IllegalStateException("eglCreateWindowSurface 失败 " + Integer.toHexString(EGL14.eglGetError()));
                if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) throw new IllegalStateException("eglMakeCurrent 失败 " + Integer.toHexString(EGL14.eglGetError()));
                stage = new Stage(getAssets(), false);
                stage.fx = settings.fx();
                stage.attach(this);
                stage.onSurfaceCreated(null, null); // 先把 started 打开，setPage 才能直接建场景
                page = new CarPage(CarWallpaper.this, settings, QUIET);
                stage.setPage(page);
                android.graphics.Rect f = getSurfaceHolder().getSurfaceFrame();
                stage.onSurfaceChanged(null, Math.max(1, f.width()), Math.max(1, f.height()));
                stage.setVisible(visible);
                requestRender();
            } catch (Exception e) {
                Log.w(TAG, "壁纸 3D 场景起不来：" + e.getMessage(), e);
                dropEgl();
                stage = null;
                page = null;
            }
        }

        /** 每 33 毫秒看一眼：有脏帧就画，没有时每秒兜底画一帧（省电） */
        private void tick() {
            if (!alive) return;
            if (visible && stage != null && (pending || SystemClock.uptimeMillis() - lastDraw >= 1000)) {
                pending = false;
                lastDraw = SystemClock.uptimeMillis();
                drawFrame();
            }
            gl.postDelayed(this::tick, 33);
        }

        private void drawFrame() {
            if (stage == null || dpy == null || surf == null || ctx == null) return;
            if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) { recover(); return; }
            if (page != null && page.scene() != null && page.camera() != null) stage.onDrawFrame(null);
            else { GLES30.glClearColor(0, 0, 0, 0); GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT); }
            if (!EGL14.eglSwapBuffers(dpy, surf)) recover();
        }

        /** 上下文或 surface 丢了：拆掉旧的一套重来（GL 资源编号全作废，不能接着用） */
        private void recover() {
            Log.w(TAG, "壁纸 EGL 上下文失效，重建");
            stage = null;
            page = null;
            dropEgl();
            init(getSurfaceHolder().getSurface());
        }

        private void dropEgl() {
            if (dpy != null && surf != null && surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
            if (dpy != null && ctx != null && ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
            if (dpy != null && dpy != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(dpy);
            dpy = null; cfg = null; ctx = null; surf = null;
        }

        @Override public void onSurfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            gl.post(() -> {
                if (!alive) return;
                if (stage == null) { init(holder.getSurface()); return; }
                if (dpy != null && surf != null && ctx != null && !EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) { recover(); return; }
                stage.onSurfaceChanged(null, Math.max(1, width), Math.max(1, height));
                requestRender();
            });
        }

        @Override public void onSurfaceDestroyed(SurfaceHolder holder) {
            gl.post(() -> {
                if (stage != null) stage.setVisible(false);
                stage = null;
                page = null;
                dropEgl();
            });
        }

        @Override public void onVisibilityChanged(boolean visible) {
            this.visible = visible;
            gl.post(() -> {
                if (!alive) return;
                if (stage == null) { init(getSurfaceHolder().getSurface()); return; }
                stage.setVisible(visible);
                if (visible) requestRender();
            });
        }

        @Override public void onTouchEvent(MotionEvent e) {
            int a;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: a = 0; break;
                case MotionEvent.ACTION_MOVE: a = 1; break;
                case MotionEvent.ACTION_UP: a = 2; break;
                case MotionEvent.ACTION_CANCEL: a = 3; break;
                default: return;
            }
            final int act = a;
            final float x = e.getX(), y = e.getY();
            final long t = e.getEventTime();
            glPost(() -> { if (stage != null) stage.touch(act, x, y, t); });
        }

        @Override public void onDestroy() {
            alive = false;
            if (gl != null) gl.post(() -> {
                stage = null;
                page = null;
                dropEgl();
            });
            if (thread != null) thread.quitSafely();
            super.onDestroy();
        }
    }

    /** 壁纸里没有车况界面：把 CarPage 的界面回调全吞掉，场景照常画 */
    private static final CarPage.Out QUIET = new CarPage.Out() {
        public void loading(String text) {}
        public void top(String gear, boolean speedOn, String speed, String power, boolean live) {}
        public void stats(List<String[]> items) {}
        public void status(List<CarPage.St> list, boolean open) {}
        public void tells(List<CarStat.Item> l, List<CarStat.Item> r, boolean portrait) {}
        public void sys(List<CarStat.Sys> s) {}
        public void tyres(float[] xy, String[] cls, String[] text, String[] temp) {}
        public void roof(boolean has, boolean show, float x, float y, boolean on, boolean wait) {}
        public void dark(boolean d) {}
        public void hint(boolean show) {}
        public void toast(String s, int ms) {}
        public void modelUI(String name, String credit, boolean resetOff, String[] tips) {}
        public void acSet(boolean on) {}
        public void progress(String step, float f) {}
        public void imported(String msg) {}
        public void media(JSONObject m) {}
    };
}
