package com.labguard.edge.domain;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 目标区间与安全阈值，默认值对齐实验室实机基线（ESP32 v1.1 契约）：
 * 温度约 21.0℃、湿度约 41%、亮度约 35%、烟雾底噪约 27%，烟雾 >=50% 报警。
 *
 * <p>支持通过 {@code application.yml} 的 {@code labguard.targets.*} 动态覆盖以匹配季节与现场室温，
 * 同时保留公开字段与无参默认值以兼容所有既有单元测试。
 */
@ConfigurationProperties(prefix = "labguard.targets")
public class EnvTargets {

    public double tempMin = 19.5;
    public double tempMax = 23.0;
    public double humidityMin = 36.0;
    public double humidityMax = 47.0;
    /** 字段名沿用历史协议，实际是 0~100 的相对亮度百分比。 */
    public double luxMin = 24.0;
    public double luxMax = 55.0;
    /** MQ-2 烟雾百分比，STM32 固件 >=50 报警、<40 解除。 */
    public double smokeThresholdPpm = 50.0;
    /** 新协议没有独立可燃气通道；保留字段并置顶，避免旧数据误触发。 */
    public double gasThresholdPpm = 100.0;

    public double getTempMin() {
        return tempMin;
    }

    public void setTempMin(double tempMin) {
        this.tempMin = tempMin;
    }

    public double getTempMax() {
        return tempMax;
    }

    public void setTempMax(double tempMax) {
        this.tempMax = tempMax;
    }

    public double getHumidityMin() {
        return humidityMin;
    }

    public void setHumidityMin(double humidityMin) {
        this.humidityMin = humidityMin;
    }

    public double getHumidityMax() {
        return humidityMax;
    }

    public void setHumidityMax(double humidityMax) {
        this.humidityMax = humidityMax;
    }

    public double getLuxMin() {
        return luxMin;
    }

    public void setLuxMin(double luxMin) {
        this.luxMin = luxMin;
    }

    public double getLuxMax() {
        return luxMax;
    }

    public void setLuxMax(double luxMax) {
        this.luxMax = luxMax;
    }

    public double getSmokeThresholdPpm() {
        return smokeThresholdPpm;
    }

    public void setSmokeThresholdPpm(double smokeThresholdPpm) {
        this.smokeThresholdPpm = smokeThresholdPpm;
    }

    public double getGasThresholdPpm() {
        return gasThresholdPpm;
    }

    public void setGasThresholdPpm(double gasThresholdPpm) {
        this.gasThresholdPpm = gasThresholdPpm;
    }
}
