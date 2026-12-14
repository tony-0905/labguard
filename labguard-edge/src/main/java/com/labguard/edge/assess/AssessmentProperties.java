package com.labguard.edge.assess;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 评估门控的可调参数：通过配置暴露 operating point，改配置不改代码。 */
@ConfigurationProperties(prefix = "labguard.assess")
public class AssessmentProperties {

    private double escalateCost = 1.0;
    private double costWrongAct = 5.0;
    private double confidenceThreshold = 0.6;

    public double getEscalateCost() {
        return escalateCost;
    }

    public void setEscalateCost(double escalateCost) {
        this.escalateCost = escalateCost;
    }

    public double getCostWrongAct() {
        return costWrongAct;
    }

    public void setCostWrongAct(double costWrongAct) {
        this.costWrongAct = costWrongAct;
    }

    public double getConfidenceThreshold() {
        return confidenceThreshold;
    }

    public void setConfidenceThreshold(double confidenceThreshold) {
        this.confidenceThreshold = confidenceThreshold;
    }
}