package com.xlsyn.light.bean;

/** 灯态相位：当前/下一状态与结束时间，流向。字段与 liblight.so 的 JNI 布局一致，勿改顺序。 */
public class LightPhase {
    public long curEndTime;
    public int curState;
    public int flowDir;
    public long nextEndTime;
    public int nextState;

    public LightPhase() { }

    public LightPhase(int curState, int flowDir, long curEndTime, long nextEndTime, int nextState) {
        this.curState = curState;
        this.flowDir = flowDir;
        this.curEndTime = curEndTime;
        this.nextEndTime = nextEndTime;
        this.nextState = nextState;
    }
}
