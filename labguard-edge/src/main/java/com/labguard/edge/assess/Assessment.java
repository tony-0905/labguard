package com.labguard.edge.assess;

import java.util.Collections;
import java.util.List;

/** 一次评估的完整结果，含输入状态文本与决策依据，便于审计与回放。 */
public class Assessment {

    private final String stateText;
    private final double degradeRisk;
    private final double confidence;
    private final double urgency;
    private final Action action;
    private final List<String> reasons;

    public Assessment(String stateText, double degradeRisk, double confidence,
                      double urgency, Action action, List<String> reasons) {
        this.stateText = stateText;
        this.degradeRisk = degradeRisk;
        this.confidence = confidence;
        this.urgency = urgency;
        this.action = action;
        this.reasons = reasons == null ? Collections.emptyList()
                : Collections.unmodifiableList(reasons);
    }

    public String getStateText() {
        return stateText;
    }

    public double getDegradeRisk() {
        return degradeRisk;
    }

    public double getConfidence() {
        return confidence;
    }

    public double getUrgency() {
        return urgency;
    }

    public Action getAction() {
        return action;
    }

    public List<String> getReasons() {
        return reasons;
    }
}