package com.ljone.car3d.traffic;

import android.content.Context;
import android.util.Log;

/** 红绿灯日志：同时写 logcat 和文件（落 cacheDir/traffic.log），方便车机上排查。 */
final class TrafficLog {
    private static final String TAG = "Traffic";
    static void i(Context c, String msg) { Log.i(TAG, msg); file(c, "I", msg); }
    static void w(Context c, String msg) { Log.w(TAG, msg); file(c, "W", msg); }
    static void e(Context c, String msg, Throwable t) {
        if (t != null) Log.e(TAG, msg, t); else Log.e(TAG, msg);
        file(c, "E", msg + (t == null ? "" : " " + t));
    }
    private static void file(Context c, String lv, String msg) {
        if (c == null) return;
        try {
            java.io.File f = new java.io.File(c.getCacheDir(), "traffic.log");
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            w.write(System.currentTimeMillis() + " " + lv + " " + msg + "\n");
            w.close();
        } catch (Throwable ignored) { }
    }
}
