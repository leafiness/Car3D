package com.xlsyn.light.bean;

/** 诱导/播报信息结果。 */
public class GuideInfoResult {
    public int guideState;
    public int status;
    public String ttsMsg = "";

    public GuideInfoResult() { }

    public GuideInfoResult(int guideState, int status, String ttsMsg) {
        this.guideState = guideState;
        this.status = status;
        this.ttsMsg = ttsMsg;
    }
}
