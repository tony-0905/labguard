package com.labguard.edge.laya;

import com.fasterxml.jackson.annotation.JsonAlias;

/** laya 推理服务返回的 typed decision，字段与 Python 服务保持一致。 */
public class LayaDecision {

    private String action;
    private double confidence;
    @JsonAlias("degrade_risk")
    private double degradeRisk;

    public String getAction() {
        return action;
    }

    public void setAction(String action) {
        this.action = action;
    }

    public double getConfidence() {
        return confidence;
    }

    public void setConfidence(double confidence) {
        this.confidence = confidence;
    }

    public double getDegradeRisk() {
        return degradeRisk;
    }

    public void setDegradeRisk(double degradeRisk) {
        this.degradeRisk = degradeRisk;
    }
}
