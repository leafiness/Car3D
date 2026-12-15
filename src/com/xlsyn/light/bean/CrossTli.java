package com.xlsyn.light.bean;

/** 一个路口的灯态数据：距离、方位、经纬度、灯型、各相位。字段布局与 JNI 一致，勿改顺序。 */
public class CrossTli {
    public int dist;
    public int inAngle;
    public int lat;
    public int lightType;
    public int lon;
    public LightPhase[] phases;

    public CrossTli() { }

    public CrossTli(int dist, int inAngle, int lat, int lightType, int lon, LightPhase[] phases) {
        this.dist = dist;
        this.inAngle = inAngle;
        this.lat = lat;
        this.lightType = lightType;
        this.lon = lon;
        this.phases = phases;
    }
}
