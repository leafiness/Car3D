package com.ljone.car3d;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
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

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.List;

/**
 * 车机桌面壁纸：把车况页那套 Stage + CarPage 搬进 WallpaperService 的 :wall 进程里跑。
 * 壁纸没有 Activity，塞不进 GLSurfaceView，所以自己用 EGL14 建上下文、开一条 GL 线程；
 * Stage 只认 Runner（post + requestRender），GLSurfaceView 和这里各实现一个。
 *
 * 数据：照发行版的做法，壁纸进程自己建一份 Uiplus 宿主连接 + CarData，直接拿车况（不依赖应用在前台）。
 * 画面：3D 画到离屏 pbuffer → GPU 翻转后读回位图 → 2D Canvas 把位图与文字一起合成到壁纸 surface：
 *   · 状态条：车况摘要一行 + 状态色点（开关 wallLine、颜色 wallLineColor、字号 wallLineSize）
 *   · 红绿灯浮窗：TrafficLights（开关 wallLight）
 * 交互：单指拖动转车、双指缩放（桌面把触摸给壁纸时才有效），停手 5 秒自动复位视角。
 */
public final class CarWallpaper extends WallpaperService {
    private static final String TAG = "car3d-wall";

    @Override public Engine onCreateEngine() { return new Wall(); }

    private final class Wall extends Engine implements Stage.Runner {
        private HandlerThread thread;
        private Handler gl;
        private volatile boolean alive, visible = true, pending;
        private long lastDraw;
        /** 模型文件（files/model.glb）的指纹：导入/恢复默认后变了就 reload */
        private long modelStamp = -1;
        private Settings settings;
        private Stage stage;
        private CarPage page;
        private EGLDisplay dpy;
        private EGLConfig cfg;
        private EGLContext ctx;
        private EGLSurface surf;
        private int lastW = 1, lastH = 1;
        /** 像素密度：Stage 的逻辑尺寸按「像素 / density」算（同 SceneView），相机宽高比靠它 */
        private float dens = 1f;
        /** 状态条字体：系统字体（粗体，笔画更实，低分辨率车机屏上不虚） */
        private Typeface statusFace = Typeface.DEFAULT_BOLD;
        /** 壁纸进程收红绿灯牌面广播 */
        private final com.ljone.car3d.traffic.WallTrafficReceiver lightRx = new com.ljone.car3d.traffic.WallTrafficReceiver();

        // ---- 车况 ----
        private Uiplus host;
        private CarData data;
        private boolean wantData, askedAuth;
        private String statusText = "正在连接车机…";
        private boolean statusErr, darkMode;
        // ---- 浮层：分层合成（3D 离屏 → 读回位图 → 2D Canvas 把位图与文字一起画到 surface，文字不过 GL 采样）----
        /** 3D 离屏读回帧：GL 渲染到 pbuffer → GPU 上下翻转（不做通道交换，Android 位图按 RGBA 存）
         *  → glReadPixels(GL_RGBA) → copyPixelsFromBuffer 批量拷贝。GPU 路径不可用时走 CPU 回退。 */
        private Bitmap frameBmp;
        private int[] framePx;         // 仅 CPU 回退路径用（惰性分配，平时省 ~5.5MB）
        private int[] rowBuf;          // 回退路径上下翻转用的一行缓存
        private ByteBuffer readBuf;    // direct + LITTLE_ENDIAN，glReadPixels 的目标
        private IntBuffer readInts;    // CPU 回退路径才建：readBuf.asIntBuffer()
        /** GPU 侧上下翻转：把 3D 帧翻转画回帧缓冲，CPU 只需 copyPixelsFromBuffer 批量拷贝
         *  （去掉 138 万像素的 Java 循环，这是滑动卡顿的根源） */
        private int swzProg, swzVbo, swzVao, swzTex, swzLocTex = -1;
        private int swzW, swzH;
        private boolean swzTried, swzOk;
        /** 画 3D 读回位图的画笔：不开滤波（1:1 绘制无需采样），保留抖动打散低色深色带 */
        private final Paint framePaint = new Paint(Paint.DITHER_FLAG);
        /** 状态条画笔：复用，避免每帧 new Paint */
        private final Paint statusPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
        /** 最近一次触摸时间：停手 5 秒后自动复位视角（lastTouchAt=0 表示没交互过） */
        private volatile long lastTouchAt;
        private volatile boolean viewResetDone = true;
        /** GL 失败节流：recover()=重解码 4 张全景图 + 重载 3D 模型 + 重建 EGL，代价极高。
         *  若 GL 每帧报错就每帧 recover，内存会持续暴涨。改为连续多帧失败且有冷却才重建。 */
        private int glFailStreak;
        private long lastRecover;
        /** 帧率设置（30/60）：壁纸拖动重绘与应用内车况页共用同一套设置，保持一致 */
        private int fpsCap() { return "30".equals(settings.str("fps")) ? 30 : 60; }
        private final Runnable tickR = this::tick;
        private boolean tickQueued;
        private String sig = "";

        @Override public void onCreate(SurfaceHolder holder) {
            super.onCreate(holder);
            // 强制 32 位色深：若车机壁纸 surface 是 RGB_565，读回的 3D 渐变位图画上去会被量化成一圈圈色带
            try { holder.setFormat(PixelFormat.RGBA_8888); } catch (Throwable ignored) { }
            settings = new Settings(getApplicationContext());
            setTouchEventsEnabled(true); // 不声明的话系统默认不把触摸事件派给壁纸
            dens = Math.max(0.1f, getApplicationContext().getResources().getDisplayMetrics().density);
            statusFace = Typeface.DEFAULT_BOLD; // 壁纸状态条与红绿灯统一用系统粗体（笔画实、不虚）
            try { registerReceiver(lightRx, com.ljone.car3d.traffic.WallTrafficReceiver.filter()); } catch (Throwable ignored) { }
            thread = new HandlerThread("wall-gl", Process.THREAD_PRIORITY_DEFAULT);
            thread.start();
            gl = new Handler(thread.getLooper());
            // 收到新一帧红绿灯广播（每秒一帧）立刻重画浮层，读秒实时刷新
            TrafficLights.setListener(this::postOverlay);
            alive = true;
            openData(); // 先连宿主：即便场景还没建好，车况也在后台开始订阅
            gl.post(() -> { init(holder.getSurface()); tick(); });
        }

        @Override public void glPost(Runnable r) { if (gl != null) gl.post(r); }
        @Override public void requestRender() {
            pending = true;
            // 立刻叫醒 tick（真实绘制时机由 tick 里的帧率间隔控制，不超设置帧率）
            if (gl != null) {
                gl.removeCallbacks(tickR);
                tickQueued = true;
                gl.post(tickR);
            }
        }

        /** 排下一拍（同一时刻只排一个，避免重复 tick 链） */
        private void scheduleTick(long delayMs) {
            if (tickQueued || gl == null) return;
            tickQueued = true;
            gl.postDelayed(tickR, Math.max(0L, delayMs));
        }

        /** 拖动/动画中按「车模帧率」设置追帧（30 或 60，与应用内车况页一致）；空闲时睡到下一个 1 秒兜底帧
         *  （不再 33ms 轮询，降低后台 CPU 唤醒）。请求渲染只置位并立刻叫醒 tick。 */
        private void tick() {
            tickQueued = false;
            if (!alive) return;
            long t0 = SystemClock.uptimeMillis();
            // 壁纸拖动/缩放停手 5 秒后自动复位视角与缩放
            if (stage != null && page != null && lastTouchAt > 0 && !viewResetDone && t0 - lastTouchAt >= 5000) {
                viewResetDone = true;
                page.wallReset();
                pending = true;
            }
            long interval = Math.max(1L, 1000L / fpsCap());
            boolean want = visible && stage != null && (pending || t0 - lastDraw >= 1000);
            if (want) {
                long since = t0 - lastDraw;
                if (since < interval) { scheduleTick(interval - since); return; } // 还没到下一个帧点
                pending = false;
                lastDraw = t0;
                drawFrame();
            }
            long spent = SystemClock.uptimeMillis() - t0;
            long wait;
            if (pending) wait = Math.max(1L, interval - spent);
            else if (visible && stage != null) wait = Math.max(1L, 1000L - (SystemClock.uptimeMillis() - lastDraw));
            else wait = 500L; // 不可见/未就绪：低频轮询
            if (lastTouchAt > 0 && !viewResetDone) { // 到复位时刻及时醒来
                long due = lastTouchAt + 5000 - SystemClock.uptimeMillis();
                if (due < wait) wait = Math.max(1L, due);
            }
            scheduleTick(wait);
        }

        // ================= 车况数据（照主进程：Uiplus + CarData，只是不做界面） =================
        private void openData() {
            if (host != null) return;
            host = new Uiplus(getApplicationContext(), new Uiplus.Listener() {
                @Override public void onState(String state, String detail) {
                    statusErr = "error".equals(state);
                    statusText = detail == null || detail.isEmpty() ? ("ready".equals(state) ? "已连接车机" : state) : detail;
                    if (data != null) data.hostChanged();
                    postOverlay();
                }
                @Override public void onPermissions(boolean read, boolean exec) {
                    if (data != null) data.hostChanged();
                    // 壁纸没有界面可点：宿主会把授权页盖上来；没给读权限就主动申请一次
                    if (!read && !askedAuth) {
                        askedAuth = true;
                        try { host.authorize(new JSONObject().put("readData", true).put("executeActions", true), null); } catch (Exception ignored) { }
                    }
                }
                @Override public void onEvent(JSONObject m) { if (data != null) data.onEvent(m); }
            });
            data = new CarData(host, new CarData.Listener() {
                @Override public void car(java.util.Map<String, Object> c) {
                    final CarPage p = page;
                    if (p != null) glPost(() -> { p.setCar(c); postOverlay(); });
                }
                @Override public void sys(java.util.Map<String, Object> s) {
                    final CarPage p = page;
                    if (p != null) glPost(() -> p.setSys(s));
                }
                @Override public void media(JSONObject m, boolean initial) { /* 壁纸不显示音乐 */ }
            });
            host.start();
        }

        private void useData(boolean on) {
            if (data == null || on == wantData) return;
            wantData = on;
            data.use(on, false); // 车况要，媒体不要
        }

        private void closeData() {
            if (data != null) { data.use(false, false); data = null; }
            if (host != null) { host.quit(); host = null; }
            wantData = false;
        }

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
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, // 离屏渲染：要能建 pbuffer
                    EGL14.EGL_RENDERABLE_TYPE, 0x40, // EGL_OPENGL_ES3_BIT_KHR
                    EGL14.EGL_NONE };
                EGLConfig[] cs = new EGLConfig[1];
                int[] n = new int[1];
                if (!EGL14.eglChooseConfig(dpy, attr, 0, cs, 0, 1, n, 0) || n[0] <= 0) throw new IllegalStateException("找不到能用的画布格式");
                cfg = cs[0];
                ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, new int[] { EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE }, 0);
                if (ctx == EGL14.EGL_NO_CONTEXT) throw new IllegalStateException("eglCreateContext 失败 " + Integer.toHexString(EGL14.eglGetError()));
                // 离屏渲染：3D 画到 pbuffer，读回位图后用 2D Canvas 合成文字（文字不经过 GL 纹理采样，彻底不发虚）
                android.graphics.Rect f = getSurfaceHolder().getSurfaceFrame();
                lastW = Math.max(1, f.width());
                lastH = Math.max(1, f.height());
                surf = EGL14.eglCreatePbufferSurface(dpy, cfg, new int[] { EGL14.EGL_WIDTH, lastW, EGL14.EGL_HEIGHT, lastH, EGL14.EGL_NONE }, 0);
                if (surf == EGL14.EGL_NO_SURFACE) throw new IllegalStateException("eglCreatePbufferSurface 失败 " + Integer.toHexString(EGL14.eglGetError()));
                if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) throw new IllegalStateException("eglMakeCurrent 失败 " + Integer.toHexString(EGL14.eglGetError()));
                stage = new Stage(getAssets(), false);
                stage.fpsCap = fpsCap(); // 与应用内车况页同一套帧率设置
                stage.fx = settings.fx();
                stage.attach(this);
                stage.onSurfaceCreated(null, null); // 先把 started 打开，setPage 才能直接建场景
                // 不给 Stage 设逻辑尺寸的话 W=H=1（相机 1:1），铺到 16:9 的车机横屏上横向拉宽一圈就变形了
                stage.resize(lastW / dens, lastH / dens);
                modelStamp = modelStampNow(); // 建页时记下模型基准，之后变了的才 reload
                page = new CarPage(CarWallpaper.this, settings, OUT);
                stage.setPage(page);
                stage.onSurfaceChanged(null, lastW, lastH);
                stage.setVisible(visible);
                sig = settingsSig();
                useData(visible);
                requestRender();
            } catch (Exception e) {
                Log.w(TAG, "壁纸 3D 场景起不来：" + e.getMessage(), e);
                dropEgl();
                stage = null;
                page = null;
            }
        }

        /** 回到桌面（壁纸重新可见）时查一次设置：变了的项立即生效（就地改，不重建整页），只有画质要重建；平时不轮询 */
        private void pollSettings() {
            List<String> ch;
            try { ch = settings.pollChanges(); } catch (Exception e) { return; }
            if (ch == null || ch.isEmpty()) return;
            boolean rebuild = false, overlay = false;
            for (String k : ch) {
                switch (k) {
                    case "quality": rebuild = true; break; // 画质变要重编译材质/后处理，整页重建
                    case "aa": case "model": break; // 壁纸画布固定不开抗锯齿；「原车颜色」对壁纸无影响
                    case "fps": if (stage != null) stage.fpsCap = "30".equals(settings.str("fps")) ? 30 : 60; break;
                    case "wallLine": case "wallLineColor": case "wallLineSize": case "wallLight": case "traffic": overlay = true; break; // 浮层重画（含红绿灯服务开关）
                    case "theme": case "bg": case "bgDim": case "bgDynamic":
                    case "paint": case "paintHex": case "rim": case "rimHex": case "caliper": case "calHex":
                    case "finish": case "viewAz": case "viewEl": case "viewZoom": case "viewFov":
                    case "dAz": case "dEl": case "dZoom": case "labels":
                        if (stage != null && page != null) page.setting(k); // 同应用内：GL 线程里就地生效
                        break;
                    default: break; // 与壁纸无关（音乐、歌词、车况勾选等）
                }
            }
            if (rebuild) { rebuildPage(); postOverlay(); }
            if (overlay) postOverlay();
            if (stage != null) { sig = settingsSig(); requestRender(); }
        }

        private long modelStampNow() {
            try {
                java.io.File f = new java.io.File(getApplicationContext().getFilesDir(), "model.glb");
                if (f.isFile()) return f.lastModified() * 31 + f.length();
            } catch (Exception ignored) { }
            return 0;
        }

        /** 导入车模 / 恢复默认（files/model.glb 变了）：回到桌面时重读模型 */
        private void pollModel() {
            long st = modelStampNow();
            if (modelStamp < 0) { modelStamp = st; return; }
            if (st == modelStamp) return;
            modelStamp = st;
            try {
                if (stage != null && page != null) { page.reload(); requestRender(); }
            } catch (Exception e) { Log.w(TAG, "换车模后重载失败", e); }
        }

        /** 整页重建（只有画质这种非重建不可的）：用 Settings 里的新值重开一份 CarPage */
        private void rebuildPage() {
            if (stage == null) return;
            try {
                page = new CarPage(CarWallpaper.this, settings, OUT);
                stage.fx = settings.fx();
                stage.setPage(page);
                stage.onSurfaceChanged(null, lastW, lastH);
                sig = settingsSig();
            } catch (Exception e) { Log.w(TAG, "设置变化后重建场景失败", e); }
        }

        /** 分层合成一帧：3D 画到离屏 pbuffer → 读回位图 → 2D Canvas 把位图 + 文字一起画到壁纸 surface */
        private void drawFrame() {
            if (stage == null || dpy == null || surf == null || ctx == null) return;
            if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) { failOnce(); return; }
            // 1) 3D 场景照常渲染到离屏缓冲
            if (page != null && page.scene() != null && page.camera() != null) {
                stage.onDrawFrame(null);
            } else {
                GLES30.glClearColor(0, 0, 0, 0);
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
            }
            // 2) 读回像素（GL 原点在左下，读进来要上下翻一行）
            if (!readPixels()) { failOnce(); return; }
            glFailStreak = 0; // 连续成功，清零失败计数
            // 3) 用系统 2D Canvas 合成到壁纸 surface：位图 + 文字，文字直接光栅化，不经纹理采样
            composeOnSurface();
        }

        /** GL 出错时不立刻重建：recover 代价极高（重解码全景图 + 重载模型 + 重建 EGL），
         *  每帧 recover 会让内存持续暴涨。改为连续 3 帧失败、且距上次重建超过 2 秒才重建一次。 */
        private void failOnce() {
            glFailStreak++;
            long now = SystemClock.uptimeMillis();
            if (glFailStreak >= 3 && now - lastRecover >= 2000) {
                lastRecover = now;
                glFailStreak = 0;
                recover();
            }
        }

        /** 读回 3D 帧到复用位图。
         *  首选 GPU 翻转：把当前帧上下翻转画回（不做通道交换——Android 位图内存按 RGBA 字节序存，
         *  glReadPixels(GL_RGBA) 的字节直接就是位图内存序），再 copyPixelsFromBuffer 批量拷贝
         *  （不再跑 138 万像素的 Java 循环）。
         *  GPU 路径任何一步失败都永久回退到 CPU 逐像素路径（762 验证过的正确路径，只是慢）。 */
        private boolean readPixels() {
            int w = lastW, h = lastH;
            if (frameBmp == null || frameBmp.getWidth() != w || frameBmp.getHeight() != h) {
                frameBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                framePx = null; rowBuf = null; readInts = null; // 回退数组惰性分配（GPU 路径用不到）
                readBuf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.LITTLE_ENDIAN);
            }
            if (swzOk || (!swzTried && swzInit())) {
                if (!swzPass(w, h)) { swzOk = false; return false; } // 失败：回退 CPU 路径，别贴错帧
                readBuf.clear();
                GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, readBuf);
                if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return false;
                readBuf.position(0);
                frameBmp.copyPixelsFromBuffer(readBuf); // native 批量拷贝，零 Java 像素循环
                return true;
            }
            // ---- 回退路径：GL_RGBA + 小端 IntBuffer 批量读入，位运算换通道、逐行翻转 ----
            if (framePx == null) {
                framePx = new int[w * h];
                rowBuf = new int[w];
                readInts = readBuf.asIntBuffer();
            }
            readBuf.clear();
            GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, readBuf);
            if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return false;
            readInts.position(0);
            readInts.get(framePx);
            // 小端读入：v = A<<24 | B<<16 | G<<8 | R → 还原 0xAARRGGBB（强制不透明）
            for (int i = 0, n = w * h; i < n; i++) {
                int v = framePx[i];
                framePx[i] = 0xff000000 | ((v & 0xff) << 16) | (v & 0xff00) | ((v >>> 16) & 0xff);
            }
            for (int y = 0; y < h / 2; y++) { // 上下翻转：GL 第 0 行在底部
                int a = y * w, b = (h - 1 - y) * w;
                System.arraycopy(framePx, a, rowBuf, 0, w);
                System.arraycopy(framePx, b, framePx, a, w);
                System.arraycopy(rowBuf, 0, framePx, b, w);
            }
            frameBmp.setPixels(framePx, 0, w, 0, 0, w, h);
            return true;
        }

        private int compileShader(int type, String src) {
            int s = GLES30.glCreateShader(type);
            if (s == 0) return 0;
            GLES30.glShaderSource(s, src);
            GLES30.glCompileShader(s);
            int[] ok = new int[1];
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) { Log.w(TAG, "壁纸 shader 编译失败：" + GLES30.glGetShaderInfoLog(s)); GLES30.glDeleteShader(s); return 0; }
            return s;
        }

        /** 建 GPU 交换程序：编译/链接失败就永久走 CPU 回退路径（不冒险） */
        private boolean swzInit() {
            swzTried = true;
            try {
                for (int i = 0; i < 8 && GLES30.glGetError() != GLES30.GL_NO_ERROR; i++) { }
                int vs = compileShader(GLES30.GL_VERTEX_SHADER,
                    "attribute vec2 aPos;\n" +
                    "varying vec2 vUv;\n" +
                    "void main() {\n" +
                    "  vUv = aPos * 0.5 + 0.5;\n" +
                    "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
                    "}\n");
                int fs = compileShader(GLES30.GL_FRAGMENT_SHADER,
                    "precision mediump float;\n" +
                    "uniform sampler2D uTex;\n" +
                    "varying vec2 vUv;\n" +
                    "void main() {\n" +
                    "  vec3 c = texture2D(uTex, vec2(vUv.x, 1.0 - vUv.y)).rgb;\n" +
                    "  gl_FragColor = vec4(c.r, c.g, c.b, 1.0);\n" +
                    "}\n");
                if (vs == 0 || fs == 0) return false;
                int p = GLES30.glCreateProgram();
                if (p == 0) return false;
                GLES30.glAttachShader(p, vs);
                GLES30.glAttachShader(p, fs);
                GLES30.glLinkProgram(p);
                GLES30.glDeleteShader(vs);
                GLES30.glDeleteShader(fs);
                int[] ok = new int[1];
                GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0);
                if (ok[0] == 0) { Log.w(TAG, "壁纸 shader 链接失败：" + GLES30.glGetProgramInfoLog(p)); GLES30.glDeleteProgram(p); return false; }
                int locPos = GLES30.glGetAttribLocation(p, "aPos");
                int locTex = GLES30.glGetUniformLocation(p, "uTex");
                if (locPos < 0 || locTex < 0) { GLES30.glDeleteProgram(p); return false; }
                int[] b = new int[1];
                GLES30.glGenVertexArrays(1, b, 0); swzVao = b[0];
                GLES30.glGenBuffers(1, b, 0); swzVbo = b[0];
                GLES30.glGenTextures(1, b, 0); swzTex = b[0];
                if (swzVao == 0 || swzVbo == 0 || swzTex == 0) return false;
                GLES30.glBindVertexArray(swzVao);
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, swzVbo);
                FloatBuffer fb = ByteBuffer.allocateDirect(6 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
                fb.put(new float[] { -1, -1, 3, -1, -1, 3 }).position(0);
                GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 6 * 4, fb, GLES30.GL_STATIC_DRAW);
                GLES30.glEnableVertexAttribArray(locPos);
                GLES30.glVertexAttribPointer(locPos, 2, GLES30.GL_FLOAT, false, 8, 0);
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, swzTex);
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST);
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST);
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
                GLES30.glBindVertexArray(0);
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0);
                GLES30.glUseProgram(0);
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0);
                swzProg = p;
                swzLocTex = locTex;
                swzW = swzH = 0;
                if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return false;
                swzOk = true;
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "壁纸 GPU 交换初始化失败，改用 CPU 路径", t);
                return false;
            }
        }

        /** GPU 交换一帧：帧缓冲 → 纹理 → 上下翻转画回帧缓冲（不做通道交换：Android 位图按 RGBA 字节序存，
         *  glReadPixels(GL_RGBA) 的字节直接就该是位图内存序，再换一次 R/B 天空会变橙色）。成功返回 true */
        private boolean swzPass(int w, int h) {
            for (int i = 0; i < 8 && GLES30.glGetError() != GLES30.GL_NO_ERROR; i++) { }
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, swzTex);
            if (swzW != w || swzH != h) {
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null);
                if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return false;
                swzW = w; swzH = h;
            }
            GLES30.glCopyTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, 0, 0, w, h);
            if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return false;
            GLES30.glDisable(GLES30.GL_DEPTH_TEST);
            GLES30.glDisable(GLES30.GL_BLEND);
            GLES30.glDisable(GLES30.GL_CULL_FACE);
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST);
            GLES30.glColorMask(true, true, true, true);
            GLES30.glDepthMask(false);
            GLES30.glViewport(0, 0, w, h);
            GLES30.glUseProgram(swzProg);
            GLES30.glUniform1i(swzLocTex, 0);
            GLES30.glBindVertexArray(swzVao);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
            GLES30.glBindVertexArray(0);
            GLES30.glUseProgram(0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0);
            GLES30.glDepthMask(true);
            return GLES30.glGetError() == GLES30.GL_NO_ERROR;
        }

        /** 把 3D 位图 + 状态条 + 红绿灯画到壁纸 surface（系统 Canvas，文字零采样） */
        private void composeOnSurface() {
            android.view.SurfaceHolder ho = getSurfaceHolder();
            Canvas c = null;
            try {
                c = ho.lockCanvas();
                if (c == null) return;
                if (frameBmp != null) c.drawBitmap(frameBmp, 0, 0, framePaint); // 循环里已翻正，1:1 直绘
                boolean dark = effectiveDark();
                if (settings.bool("wallLine") && statusText != null && !statusText.isEmpty()) drawStatus(c, lastW, lastH, dark);
                com.ljone.car3d.TrafficLights.Snap s = (settings.bool("wallLight") && settings.bool("traffic")) ? com.ljone.car3d.TrafficLights.current() : null;
                if (s != null) com.ljone.car3d.TrafficLights.drawWall(c, lastW, lastH, dark, dens);
            } catch (Exception e) {
                Log.w(TAG, "壁纸合成失败：" + e.getMessage());
            } finally {
                if (c != null) ho.unlockCanvasAndPost(c);
            }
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
            // 旧上下文的 GL 资源编号全作废，GPU 交换程序下次重建
            swzProg = swzVbo = swzVao = swzTex = 0; swzLocTex = -1;
            swzW = swzH = 0; swzTried = false; swzOk = false;
            releaseFrame();
        }

        private void releaseFrame() {
            frameBmp = null; framePx = null; rowBuf = null; readBuf = null; readInts = null;
        }

        @Override public void onSurfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            gl.post(() -> {
                if (!alive) return;
                if (stage == null) { init(holder.getSurface()); return; }
                int w = Math.max(1, width), h = Math.max(1, height);
                boolean sizeChanged = w != lastW || h != lastH;
                lastW = w; lastH = h;
                // 离屏 pbuffer 尺寸固定：变了要重建，否则读回的还是旧尺寸
                if (sizeChanged && dpy != null && cfg != null) {
                    if (surf != null && surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
                    surf = EGL14.eglCreatePbufferSurface(dpy, cfg, new int[] { EGL14.EGL_WIDTH, w, EGL14.EGL_HEIGHT, h, EGL14.EGL_NONE }, 0);
                    if (surf == EGL14.EGL_NO_SURFACE) { recover(); return; }
                    releaseFrame();
                }
                if (dpy != null && surf != null && ctx != null && !EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) { recover(); return; }
                stage.onSurfaceChanged(null, lastW, lastH);
                stage.resize(lastW / dens, lastH / dens);
                postOverlay();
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
                if (visible) { // 只在回到桌面时查一次（不常驻轮询，省资源）
                    pollSettings();
                    pollModel();
                    if (!sig.equals(settingsSig())) rebuildPage(); // 兜底：文件没变化但外观签名不符
                }
                stage.setVisible(visible);
                if (host != null) { if (visible) host.start(); else host.background(); }
                useData(visible);
                postOverlay();
                if (visible) requestRender();
            });
        }

        // ================= 触摸：单指拖转（Stage.touch）、双指缩放（CarPage.pinch） =================
        private float span0 = -1;

        @Override public void onTouchEvent(MotionEvent e) {
            lastTouchAt = SystemClock.uptimeMillis();
            viewResetDone = false;
            int n = e.getPointerCount();
            if (n >= 2) { // 双指：只做缩放
                float x0 = e.getX(0) / dens, y0 = e.getY(0) / dens, x1 = e.getX(1) / dens, y1 = e.getY(1) / dens;
                float d = (float) Math.hypot(x1 - x0, y1 - y0);
                if (e.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN) {
                    // 第二根手指落下：把单指拖转状态取消，避免 Stage 以为还在拖动（否则持续出帧、缩放也更卡）
                    final long te = e.getEventTime();
                    glPost(() -> { if (stage != null) stage.touch(3, 0f, 0f, te); });
                }
                if (e.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN || span0 <= 0) { span0 = Math.max(1f, d); return; }
                if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
                    final float k = d / span0;
                    if (Math.abs(k - 1f) > 0.0005f) { // 减小死区，缩放跟手
                        final CarPage p = page;
                        if (p != null) glPost(() -> { p.pinch(k); requestRender(); });
                        span0 = Math.max(1f, d);
                    }
                }
                if (e.getActionMasked() == MotionEvent.ACTION_POINTER_UP) span0 = -1;
                return;
            }
            span0 = -1;
            int a;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: a = 0; break;
                case MotionEvent.ACTION_MOVE: a = 1; break;
                case MotionEvent.ACTION_UP: a = 2; break;
                case MotionEvent.ACTION_CANCEL: a = 3; break;
                default: return;
            }
            final int act = a;
            final float x = e.getX() / dens, y = e.getY() / dens; // 同 SceneView：换成逻辑像素（Stage 的 W/H 是逻辑尺寸）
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
            closeData();
            try { unregisterReceiver(lightRx); } catch (Throwable ignored) { }
            TrafficLights.setListener(null);
            TrafficLights.setSource(null);
            if (thread != null) thread.quitSafely();
            super.onDestroy();
        }

        // ================= 浮层：状态条 + 红绿灯（每帧在 composeOnSurface 用系统 Canvas 直接绘制）=================
        /** 数据/设置变了就请求重绘一帧；文字随 3D 帧一起在 2D Canvas 上画，不再单独合成贴图 */
        private void postOverlay() {
            requestRender();
        }

        /** 状态条：底部居中，状态色点 + 一行车况摘要（同发行版 WallStatus 的样式：一行文字 + 色点） */
        private void drawStatus(Canvas c, int w, int h, boolean dark) {
            float scale = Math.max(0.35f, settings.num("wallLineSize"));
            // 新显示方案：字号取整到像素（15dp×倍率），渲染与车况页 HUD 同一套——
            // 普通抗锯齿（去掉 subpixel/linear 文本滤波）+ 坐标取整 + 投影，不再发虚发清
            float ts = Math.max(6f, Math.round(15f * dens * scale));
            Paint p = statusPaint;
            p.setTypeface(statusFace != null ? statusFace : Typeface.DEFAULT);
            String col = settings.str("wallLineColor");
            int fg;
            if ("light".equals(col)) fg = 0xFFF2F5F9;
            else if ("dark".equals(col)) fg = 0xFF14171C;
            else fg = dark ? 0xFFF2F5F9 : 0xFF14171C;
            try {
                if (col != null && col.startsWith("#") && col.length() == 7) fg = android.graphics.Color.parseColor(col);
            } catch (Exception ignored) { }
            p.setTextSize(ts);
            String text = statusText == null ? "" : statusText;
            float tw = p.measureText(text);
            float dotR = Math.max(2f, ts * 0.30f);
            float gap = ts * 0.45f;
            float total = dotR * 2 + gap + tw;
            float left = Math.round((w - total) / 2f);
            float y = Math.round(h * 0.71f); // 基线取整到像素（约 71% 高，贴近底部卡片上沿但不压到）
            int dot = statusErr ? 0xFFFF3B30 : "正在连接车机…".equals(text) ? 0xFFFFC107 : 0xFF34C759;
            p.setColor(dot);
            c.drawCircle(left + dotR, y - ts * 0.36f, dotR, p);
            p.setColor(fg);
            // 不投影：浮层是 1:1 像素贴图，投影经 GL 采样会糊成灰边 → 发虚；靠系统粗体保证笔画实
            c.drawText(text, left + dotR * 2 + gap, y, p);
        }

        /** 深浅色：设置里显式指定就用它，auto 时优先用车机报的日夜，其次按时间（同 CarPage.initialDark 口径） */
        private boolean effectiveDark() {
            String t = settings.str("theme");
            if ("dark".equals(t)) return true;
            if ("light".equals(t)) return false;
            return darkMode || isNight();
        }

        private boolean isNight() {
            // 避免每帧 Calendar.getInstance 分配；用UTC+本地时区偏移直接算小时（国内无夏令时）
            long ms = System.currentTimeMillis() + java.util.TimeZone.getDefault().getRawOffset();
            int h = (int) ((ms / 3600000L) % 24);
            return h >= 19 || h < 6;
        }

        /** 会改变场景外观的设置项：变了就重建整页 */
        private String settingsSig() {
            return settings.str("bg") + "|" + settings.str("paint") + "|" + settings.str("rim") + "|" + settings.str("caliper")
                + "|" + settings.str("finish") + "|" + settings.str("quality") + "|" + settings.str("theme")
                + "|" + settings.str("model") + "|" + settings.bool("aa") + "|" + settings.num("bgDim")
                + "|" + settings.str("wallLineColor") + "|" + settings.num("wallLineSize")
                + "|" + settings.bool("wallLine") + "|" + settings.bool("wallLight") + "|" + settings.bool("bgDynamic");
        }

        private final CarPage.Out OUT = new CarPage.Out() {
            public void loading(String text) { }
            public void top(String gear, boolean speedOn, String speed, String power, boolean live) { }
            public void stats(List<String[]> items) { }
            /** 车况状态摘要：状态条显示这一行（同发行版用 " · " 连接的写法） */
            public void status(List<CarPage.St> list, boolean open) {
                StringBuilder sb = new StringBuilder();
                if (list != null) for (CarPage.St s : list) {
                    if (s == null || s.t == null || s.t.isEmpty()) continue;
                    if (sb.length() > 0) sb.append(" · ");
                    sb.append(s.t);
                }
                if (sb.length() == 0) return; // 没有摘要就保留连接状态那句
                String t = sb.toString();
                if (!eq(t, statusText)) { statusText = t; statusErr = false; postOverlay(); }
            }
            public void tells(List<CarStat.Item> l, List<CarStat.Item> r, boolean portrait) { }
            public void sys(List<CarStat.Sys> s) { }
            public void tyres(float[] xy, String[] cls, String[] text, String[] temp) { }
            public void roof(boolean has, boolean show, float x, float y, boolean on, boolean wait) { }
            public void dark(boolean d) { if (d != darkMode) { darkMode = d; postOverlay(); } }
            public void hint(boolean show) { }
            public void toast(String s, int ms) { }
            public void modelUI(String name, String credit, boolean resetOff, String[] tips) { }
            public void acSet(boolean on) { }
            public void progress(String step, float f) { }
            public void imported(String msg) { }
            public void media(JSONObject m) { }
        };
    }

    private static boolean eq(String a, String b) { return a == null ? b == null : a.equals(b); }
}
