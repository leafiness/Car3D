package com.xlsyn.light;

import com.xlsyn.light.bean.GuideInfoResult;
import com.xlsyn.light.bean.LightInfoResult;
import com.xlsyn.light.bean.LLPoint;

/**
 * 摩尔星红绿灯 SDK 的 JNI 入口（从发行版 com.xlsyn.light.LightHandler 原样还原）。
 * 方法名/签名必须与 liblight.so 里的 Java_com_xlsyn_light_LightHandler_* 对应，勿改。
 */
public class LightHandler {
    static { System.loadLibrary("light"); }

    private static final String TAG = "LightHandler";
    private static LightHandler lightHandler;

    private LightHandler() { }

    public static synchronized LightHandler getInstance() {
        if (lightHandler == null) lightHandler = new LightHandler();
        return lightHandler;
    }

    public synchronized native void nativeDestroy();
    public synchronized native GuideInfoResult nativeGetGuideInfo();
    public synchronized native LightInfoResult nativeGetLightInfo();
    public synchronized native String nativeGetVersion();
    public synchronized native boolean nativeInit(String token, long deviceId, int coordType, int cacheDirType, String cacheDir);
    public synchronized native boolean nativeSetRoute(LLPoint[] points, int count);
    public synchronized native boolean nativeSetTTSLevel(int level);
    public synchronized native boolean nativeUpdateGeoPos(long time, int lat, int lon, int a, int b, int c, int d);
}
