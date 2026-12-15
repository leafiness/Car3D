package com.ljone.car3d.traffic;

/** 一个要显示的灯态：方向、状态（1等待/2通行/3注意/4黄闪）、剩余秒、文字标签。 */
public final class LightDisp {
    public final int dir;
    public final int state;
    public final int seconds;
    public final String label;

    public LightDisp(int dir, int state, int seconds, String label) {
        this.dir = dir;
        this.state = state;
        this.seconds = seconds;
        this.label = (label == null || label.length() == 0) ? null : label;
    }
}
