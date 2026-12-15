package com.ljone.car3d.traffic;

import android.Manifest;
import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;

import org.json.JSONObject;

/**
 * 红绿灯总开关与生命周期（参照发行版 TrafficBridge）。
 * 只在主进程启动服务/申请权限；壁纸进程绝不启动 SDK。
 * 开关值读 Settings 的权威存储 files/settings.json 里的 traffic 布尔。
 */
public final class TrafficBridge {
    private static volatile boolean enabled;
    private static Activity top;

    /** App 启动时调用（主进程）：注册 Activity 生命周期以拿顶层 Activity 申请权限 */
    public static void init(Context c) {
        if (!isMainProcess(c)) return; // 壁纸/其它进程不初始化
        ((Application) c.getApplicationContext()).registerActivityLifecycleCallbacks(callbacks);
        enabled = readEnabled(c);
        if (enabled) start(c);
    }

    public static boolean isEnabled(Context c) { return readEnabled(c); }

    /** 设置页开关变化时调用 */
    public static void setEnabled(Context c, boolean on) {
        boolean was = enabled;
        enabled = on;
        if (on) start(c);
        else TrafficService.stop(c);
    }

    /** 唤醒服务（若开关开着） */
    public static void wake(Context c) {
        if (isMainProcess(c) && readEnabled(c)) start(c);
    }

    private static void start(Context c) {
        if (!isMainProcess(c)) return;
        if (Build.VERSION.SDK_INT >= 23 && c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            askLoc(c);
            return;
        }
        if (Build.VERSION.SDK_INT >= 29 && c.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            askBgLoc(c);
            return;
        }
        TrafficService.start(c);
    }

    private static void askLoc(Context c) {
        Activity a = top;
        if (a != null && Build.VERSION.SDK_INT >= 23) {
            a.requestPermissions(new String[]{ Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION }, 7712);
        }
    }

    private static void askBgLoc(Context c) {
        Activity a = top;
        if (a != null && Build.VERSION.SDK_INT >= 29) {
            a.requestPermissions(new String[]{ Manifest.permission.ACCESS_BACKGROUND_LOCATION }, 7713);
        }
    }

    /** 权限被授予后由 Activity.onRequestPermissionsResult 调用 */
    public static void onLocationGranted(Context c) { if (readEnabled(c)) start(c); }

    private static boolean isMainProcess(Context c) {
        String p = Application.getProcessName();
        return p == null || p.equals(c.getPackageName());
    }

    private static boolean readEnabled(Context c) {
        try {
            java.io.File f = new java.io.File(c.getApplicationContext().getFilesDir(), "settings.json");
            if (!f.isFile()) return false;
            byte[] b = new byte[(int) f.length()];
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                int off = 0, n;
                while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
                return new JSONObject(new String(b, 0, off, "UTF-8")).optBoolean("traffic", false);
            }
        } catch (Exception ignored) { return false; }
    }

    private static final Application.ActivityLifecycleCallbacks callbacks = new Application.ActivityLifecycleCallbacks() {
        public void onActivityCreated(Activity a, Bundle b) { }
        public void onActivityStarted(Activity a) { top = a; }
        public void onActivityResumed(Activity a) { top = a; }
        public void onActivityPaused(Activity a) { }
        public void onActivityStopped(Activity a) { if (top == a) top = null; }
        public void onActivitySaveInstanceState(Activity a, Bundle b) { }
        public void onActivityDestroyed(Activity a) { if (top == a) top = null; }
    };
}
