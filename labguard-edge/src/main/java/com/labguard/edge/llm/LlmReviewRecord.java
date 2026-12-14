package com.labguard.edge.llm;

/** 一次云端大模型（DeepSeek / ModelArts MaaS）深度复核的结构化结果与处置记录。 */
public class LlmReviewRecord {

    private String id;
    private String trigger;
    private LlmReviewStatus status = LlmReviewStatus.PENDING;
    private String provider;
    private String model;
    private Long telemetrySeq;
    private String stateText;
    private String edgeAction;
    private double edgeDegradeRisk;
    private double edgeConfidence;
    private String diagnosis;
    private String riskLevel;
    private String recommendedAction;
    private Integer windowPct;
    private Integer fanPct;
    private Integer lightPct;
    private String reasoning;
    private String adoptedCommandId;
    private String error;
    private long latencyMs;
    private long createdAt;
    private long updatedAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getTrigger() {
        return trigger;
    }

    public void setTrigger(String trigger) {
        this.trigger = trigger;
    }

    public LlmReviewStatus getStatus() {
        return status;
    }

    public void setStatus(LlmReviewStatus status) {
        this.status = status;
    }

    public String getProvider() {
        return provider;
    }

    public void setProvider(String provider) {
        this.provider = provider;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public Long getTelemetrySeq() {
        return telemetrySeq;
    }

    public void setTelemetrySeq(Long telemetrySeq) {
        this.telemetrySeq = telemetrySeq;
    }

    public String getStateText() {
        return stateText;
    }

    public void setStateText(String stateText) {
        this.stateText = stateText;
    }

    public String getEdgeAction() {
        return edgeAction;
    }

    public void setEdgeAction(String edgeAction) {
        this.edgeAction = edgeAction;
    }

    public double getEdgeDegradeRisk() {
        return edgeDegradeRisk;
    }

    public void setEdgeDegradeRisk(double edgeDegradeRisk) {
        this.edgeDegradeRisk = edgeDegradeRisk;
    }

    public double getEdgeConfidence() {
        return edgeConfidence;
    }

    public void setEdgeConfidence(double edgeConfidence) {
        this.edgeConfidence = edgeConfidence;
    }

    public String getDiagnosis() {
        return diagnosis;
    }

    public void setDiagnosis(String diagnosis) {
        this.diagnosis = diagnosis;
    }

    public String getRiskLevel() {
        return riskLevel;
    }

    public void setRiskLevel(String riskLevel) {
        this.riskLevel = riskLevel;
    }

    public String getRecommendedAction() {
        return recommendedAction;
    }

    public void setRecommendedAction(String recommendedAction) {
        this.recommendedAction = recommendedAction;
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

    public String getReasoning() {
        return reasoning;
    }

    public void setReasoning(String reasoning) {
        this.reasoning = reasoning;
    }

    public String getAdoptedCommandId() {
        return adoptedCommandId;
    }

    public void setAdoptedCommandId(String adoptedCommandId) {
        this.adoptedCommandId = adoptedCommandId;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }

    public long getLatencyMs() {
        return latencyMs;
    }

    public void setLatencyMs(long latencyMs) {
        this.latencyMs = latencyMs;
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
}
