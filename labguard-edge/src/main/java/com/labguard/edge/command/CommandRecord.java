package com.labguard.edge.command;

/** 命令记录：既用于 Redis 任务状态存储，也用于查询接口回放。 */
public class CommandRecord {

    private String id;
    private String op;
    private Integer windowPct;
    private Integer fanPct;
    private Integer lightPct;
    private CommandState state = CommandState.PENDING;
    private String source = "manual";
    private String reason;
    private long createdAt;
    private long updatedAt;
    private String ackStatus;
    private String ackSource;
    private String error;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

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

    public CommandState getState() {
        return state;
    }

    public void setState(CommandState state) {
        this.state = state;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(long createdAt) {
        this.createdAt = createdAt;
    }

    public long getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(long updatedAt) {
        this.updatedAt = updatedAt;
    }

    public String getAckStatus() {
        return ackStatus;
    }

    public void setAckStatus(String ackStatus) {
        this.ackStatus = ackStatus;
    }

    public String getAckSource() {
        return ackSource;
    }

    public void setAckSource(String ackSource) {
        this.ackSource = ackSource;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }
}
