package com.xlsyn.light;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;
import android.telephony.TelephonyManager;
import android.text.TextUtils;

/** SDK 设备标识工具（从发行版原样还原）：取 APK 路径、数据目录、设备 ID。 */
public class NativeUtils {
    public static String getApkFilePath(Context ctx) {
        try {
            return ctx.getPackageManager().getApplicationInfo(ctx.getPackageName(), 0).sourceDir;
        } catch (PackageManager.NameNotFoundException e) {
            e.printStackTrace();
            return null;
        }
    }

    public static String getAppDataDir(Context ctx) {
        return ctx.getApplicationInfo().dataDir;
    }

    @SuppressWarnings("deprecation")
    public static String getDeviceUid(Context ctx) {
        String id = null;
        try {
            TelephonyManager tm = (TelephonyManager) ctx.getSystemService("phone");
            if (tm != null && ctx.checkSelfPermission("android.permission.READ_PHONE_STATE") == 0) {
                id = tm.getDeviceId();
            }
        } catch (Throwable ignored) { }
        if (TextUtils.isEmpty(id)) {
            try {
                id = Settings.Secure.getString(ctx.getContentResolver(), "android_id");
            } catch (Exception ignored) { }
        }
        if (id == null) id = Build.SERIAL;
        if (id != null) return id;
        return String.valueOf((Build.BOARD + Build.BRAND + Build.DEVICE + Build.HARDWARE + Build.MODEL + Build.PRODUCT).hashCode());
    }
}
