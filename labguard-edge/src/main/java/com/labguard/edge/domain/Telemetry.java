package com.labguard.edge.domain;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * 一条归一化遥测。
 *
 * <p>单位说明（对齐 ESP32 v1.1 契约）：
 * <ul>
 *   <li>{@code tempC}：摄氏度</li>
 *   <li>{@code humidityPct}：相对湿度百分比</li>
 *   <li>{@code lux}：字段名沿用历史协议，实际是 0~100 的相对亮度百分比</li>
 *   <li>{@code smokePpm}：字段名沿用历史协议，实际是 MQ-2 的 0~100 百分比，&gt;=50 报警</li>
 *   <li>{@code gasPpm}：新协议没有独立可燃气通道，仅兼容旧数据</li>
 * </ul>
 *
 * <p>缺失值用 NaN 表示，不能当成 0。字段公开是为了 Jackson 绑定，业务逻辑请用方法。
 */
public class Telemetry {

    @JsonAlias({"temp_c", "celsius", "temperature"})
    public double tempC = Double.NaN;
    @JsonAlias({"humidity_pct", "humidity"})
    public double humidityPct = Double.NaN;
    @JsonAlias({"light_lux", "illuminance"})
    public double lux = Double.NaN;
    @JsonAlias({"smoke_pct", "smoke"})
    public double smokePpm = Double.NaN;
    @JsonAlias({"gas_ppm", "gas", "combustible"})
    public double gasPpm = Double.NaN;
    @JsonAlias("window_pct")
    public double windowPct = Double.NaN;
    @JsonAlias("fan_pct")
    public double fanPct = Double.NaN;
    @JsonAlias("light_pct")
    public double lightPct = Double.NaN;
    public String safety = "ok";
    public Long seq;
    public String source;
    public long timestampMillis;

    public Telemetry() {
    }

    public static Telemetry of(double tempC, double humidityPct, double lux,
                               double smokePpm, double gasPpm, long timestampMillis) {
        Telemetry t = new Telemetry();
        t.tempC = tempC;
        t.humidityPct = humidityPct;
        t.lux = lux;
        t.smokePpm = smokePpm;
        t.gasPpm = gasPpm;
        t.timestampMillis = timestampMillis;
        return t;
    }

    public static boolean missing(double value) {
        return Double.isNaN(value);
    }

    @JsonIgnore
    public boolean isEmergencyStop() {
        return safety != null && "estop".equalsIgnoreCase(safety);
    }
}
