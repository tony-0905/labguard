package com.labguard.edge.llm;

/**
 * DeepSeek 在对话或盯盘主动研判中给出的三路执行器建议方案（需人工一键采纳后安全下发）。
 */
public class LlmSuggestedAction {

    /** SET | STOP | NOOP */
    private String action;
    private Integer windowPct;
    private Integer fanPct;
    private Integer lightPct;
    private String reason;
    private LlmReviewStatus status = LlmReviewStatus.PENDING;
    private String adoptedCommandId;

    public String getAction() {
        return action;
    }

    public void setAction(String action) {
        this.action = action;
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

    public LlmReviewStatus getStatus() {
        return status;
    }

    public void setStatus(LlmReviewStatus status) {
        this.status = status;
    }

    public String getAdoptedCommandId() {
        return adoptedCommandId;
    }

    public void setAdoptedCommandId(String adoptedCommandId) {
        this.adoptedCommandId = adoptedCommandId;
    }
}
