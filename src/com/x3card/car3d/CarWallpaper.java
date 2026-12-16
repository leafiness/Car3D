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
import java.util.List;

/**
 * 车机桌面壁纸：把车况页那套 Stage + CarPage 搬进 WallpaperService 的 :wall 进程里跑。
 * 壁纸没有 Activity，塞不进 GLSurfaceView，所以自己用 EGL14 建上下文、开一条 GL 线程；
 * Stage 只认 Runner（post + requestRender），GLSurfaceView 和这里各实现一个。
 *
 * 数据：照发行版的做法，壁纸进程自己建一份 Uiplus 宿主连接 + CarData，直接拿车况（不依赖应用在前台）。
 * 画面：3D 场景（背景 + 车模）之上再盖一层 2D 浮层（Canvas → 贴图）：
 *   · 状态条：车况摘要一行 + 状态色点（开关 wallLine、颜色 wallLineColor、字号 wallLineSize）
 *   · 红绿灯浮窗：TrafficLights（数据接缝，等 SDK 接入后自动显示；开关 wallLight）
 * 交互：单指拖动转车、双指缩放（桌面把触摸给壁纸时才有效）。
 */
public final class CarWallpaper extends WallpaperService {
    private static final String TAG = "car3d-wall";
    /** glReadPixels 的 BGRA 扩展格式：小端设备上字节序就是 ARGB_8888 内存布局，可零循环直拷位图 */
    private static final int GL_BGRA_EXT = 0x80E1;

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
        /** 3D 离屏读回帧：走 BGRA 时 Gl 直接写进位图内存，读回零拷贝；
         *  不支持 BGRA 的 GPU 回退到 RGBA → 逐像素换通道。两种路径都不再依赖 ByteBuffer 大小端，
         *  杜绝之前 asIntBuffer 按小端解析把 A(255) 当成 R 读导致整屏发红的问题。 */
        private Bitmap frameBmp;
        private int[] framePx;         // 仅 BGRA 不可用时用
        private byte[] readBytes;      // 仅 BGRA 不可用时用
        private ByteBuffer readBuf;    // 仅 BGRA 不可用时用
        private boolean bgraOk = true; // 首次探测失败后永久回退 RGBA
        /** 画 3D 读回位图的画笔：不开滤波（1:1 绘制无需采样），保留抖动打散低色深色带 */
        private final Paint framePaint = new Paint(Paint.DITHER_FLAG);
        /** GL 原点在左下：BGRA 直拷的位图上下颠倒，合成时用 flipY 翻正；RGBA 回退在循环里已翻 */
        private boolean flipOnDraw = false;
        private final android.graphics.Matrix flipY = new android.graphics.Matrix();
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
        @Override public void requestRender() { pending = true; }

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

        /** 每 33 毫秒看一眼：有脏帧就画，没有时每秒兜底画一帧（省电） */
        private void tick() {
            if (!alive) return;
            long now = SystemClock.uptimeMillis();
            if (visible && stage != null && (pending || now - lastDraw >= 1000)) {
                pending = false;
                lastDraw = now;
                drawFrame(); // 每秒兜底：3D + 文字一起合成（红绿灯读秒靠广播即时触发）
            }
            gl.postDelayed(this::tick, 33);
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
            if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) { recover(); return; }
            // 1) 3D 场景照常渲染到离屏缓冲
            if (page != null && page.scene() != null && page.camera() != null) {
                stage.onDrawFrame(null);
            } else {
                GLES30.glClearColor(0, 0, 0, 0);
                GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT);
            }
            // 2) 读回像素（GL 原点在左下，读进来要上下翻一行）
            if (!readPixels()) { recover(); return; }
            // 3) 用系统 2D Canvas 合成到壁纸 surface：位图 + 文字，文字直接光栅化，不经纹理采样
            composeOnSurface();
        }

        /** 读回 3D 帧到复用位图。首选 BGRA 直拷（零逐像素循环，这是滑动不卡的关键）；
         *  GPU 不支持 GL_EXT_read_format_bgra 时回退 RGBA 逐像素换通道。 */
        private boolean readPixels() {
            int w = lastW, h = lastH;
            if (frameBmp == null || frameBmp.getWidth() != w || frameBmp.getHeight() != h) {
                frameBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                framePx = new int[w * h];
                readBytes = new byte[w * h * 4];
                readBuf = ByteBuffer.allocateDirect(w * h * 4); // copyPixelsFromBuffer 要求 direct buffer
                // GL 原点左下：BGRA 直拷进位图后整幅上下颠倒，合成时用这个矩阵翻正。
                // 必须先缩放再「前乘」平移：M=T×S，点 y→h-y 才是翻正；
                // 若用 postTranslate 则 M=S×T，y→-y-h，整幅画到屏幕上方之外 → 壁纸全黑。
                flipY.reset();
                flipY.setScale(1f, -1f);
                flipY.preTranslate(0f, h);
            }
            if (bgraOk) {
                // BGRA 字节序 B,G,R,A 在小端设备上与 ARGB_8888 内存布局逐字节一致，
                // copyPixelsFromBuffer 一次 native 批量拷贝进位图，138 万像素的 Java 循环归零。
                readBuf.clear();
                GLES30.glReadPixels(0, 0, w, h, GL_BGRA_EXT, GLES30.GL_UNSIGNED_BYTE, readBuf);
                int err = GLES30.glGetError();
                if (err == GLES30.GL_NO_ERROR) {
                    readBuf.position(0);
                    // 兜底：个别 GPU 接受 BGRA 枚举却不写数据（读回全 0）→ 不能当有效帧贴上，
                    // 否则整屏黑。3D 背景不透明，采样若干像素的 A 字节应恒为 0xff。
                    boolean hasImage = false;
                    final int total = w * h * 4;
                    int step = Math.max(4, total / 32) & ~3; // 按像素对齐采样
                    for (int i = 3; i < total; i += step) {  // 每像素第 4 字节是 A
                        if ((readBuf.get(i) & 0xff) != 0) { hasImage = true; break; }
                    }
                    if (hasImage) {
                        readBuf.position(0);
                        frameBmp.copyPixelsFromBuffer(readBuf); // native 批量拷贝，无逐像素循环
                        flipOnDraw = true; // 位图上下颠倒，合成时用 flipY 翻正
                        return true;
                    }
                    bgraOk = false; // 空数据：永久回退 RGBA
                } else if (err == GLES30.GL_INVALID_ENUM) {
                    bgraOk = false; // 扩展不支持，永久回退 RGBA
                } else {
                    return false;
                }
                GLES30.glGetError(); // 清掉错误，避免影响后续回退路径判断
            }
            // 回退路径：GL_RGBA 写出的字节固定 R,G,B,A（GL 规范），按字节索引取，与大小端无关
            readBuf.clear();
            GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, readBuf);
            if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return false;
            readBuf.position(0);
            readBuf.get(readBytes);
            for (int y = 0; y < h; y++) {
                int from = (h - 1 - y) * w * 4; // 上下翻转：GL 第 0 行在底部；每像素 4 字节
                int to = y * w;
                for (int x = 0; x < w; x++) {
                    int i = from + x * 4;
                    int r = readBytes[i] & 0xff, g = readBytes[i + 1] & 0xff, b = readBytes[i + 2] & 0xff;
                    framePx[to + x] = 0xff000000 | (r << 16) | (g << 8) | b; // 3D 背景不透明
                }
            }
            frameBmp.setPixels(framePx, 0, w, 0, 0, w, h);
            flipOnDraw = false; // 循环里已翻转，合成时直接用
            return true;
        }

        /** 把 3D 位图 + 状态条 + 红绿灯画到壁纸 surface（系统 Canvas，文字零采样） */
        private void composeOnSurface() {
            android.view.SurfaceHolder ho = getSurfaceHolder();
            Canvas c = null;
            try {
                c = ho.lockCanvas();
                if (c == null) return;
                if (frameBmp != null) {
                    if (flipOnDraw) c.drawBitmap(frameBmp, flipY, framePaint); // BGRA 直拷：矩阵上下翻正
                    else c.drawBitmap(frameBmp, 0, 0, framePaint);            // RGBA 回退：循环里已翻
                }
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
            releaseFrame();
        }

        private void releaseFrame() {
            frameBmp = null; framePx = null; readBytes = null; readBuf = null;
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
            int n = e.getPointerCount();
            if (n >= 2) { // 双指：只做缩放
                float x0 = e.getX(0) / dens, y0 = e.getY(0) / dens, x1 = e.getX(1) / dens, y1 = e.getY(1) / dens;
                float d = (float) Math.hypot(x1 - x0, y1 - y0);
                if (e.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN || span0 <= 0) { span0 = Math.max(1f, d); return; }
                if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
                    final float k = d / span0;
                    if (Math.abs(k - 1) > 0.004f) {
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
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);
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
            int h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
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
