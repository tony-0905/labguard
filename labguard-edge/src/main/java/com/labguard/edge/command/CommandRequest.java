package com.labguard.edge.command;

import com.fasterxml.jackson.annotation.JsonAlias;

/** 手动命令请求体，对齐 ESP32 v1.1：set 必须带三路执行器目标，stop/get 不需要。 */
public class CommandRequest {

    private String op = "set";
    @JsonAlias("window_pct")
    private Integer windowPct;
    @JsonAlias("fan_pct")
    private Integer fanPct;
    @JsonAlias("light_pct")
    private Integer lightPct;
    private String reason;

    /**
     * 旧协议字段，仅用于兼容历史调用；新命令不会把它们写进 payload。
     */
    @Deprecated
    private String module;
    @Deprecated
    private Object value;

    public String getOp() {
        return op;
    }

    public void setOp(String op) {
        this.op = op;
    }

    public Integer getWindowPct() {
        return windowPct;
    }

    public void setWindowPct(Integer windowPct) {
        this.windowPct = windowPct;
    }

    public Integer getFanPct() {
        return fanPct;
    }

    public void setFanPct(Integer fanPct) {
        this.fanPct = fanPct;
    }

    public Integer getLightPct() {
        return lightPct;
    }

    public void setLightPct(Integer lightPct) {
        this.lightPct = lightPct;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public String getModule() {
        return module;
    }

    public void setModule(String module) {
        this.module = module;
    }

    public Object getValue() {
        return value;
    }

    public void setValue(Object value) {
        this.value = value;
    }
}
