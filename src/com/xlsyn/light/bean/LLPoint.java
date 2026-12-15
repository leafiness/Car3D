package com.xlsyn.light.bean;

/** 路径点（经纬度，SDK 的整数坐标口径）。 */
public class LLPoint {
    public int lat;
    public int lon;

    public LLPoint() { }

    public LLPoint(int lat, int lon) {
        this.lat = lat;
        this.lon = lon;
    }
}
