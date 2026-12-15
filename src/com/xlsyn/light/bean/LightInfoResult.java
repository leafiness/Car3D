package com.xlsyn.light.bean;

/** 灯态查询结果。 */
public class LightInfoResult {
    public CrossTli[] crossTlis;
    public long lastReqTime;
    public int status;

    public LightInfoResult() { }

    public LightInfoResult(int status, long lastReqTime, CrossTli[] crossTlis) {
        this.status = status;
        this.lastReqTime = lastReqTime;
        this.crossTlis = crossTlis;
    }
}
