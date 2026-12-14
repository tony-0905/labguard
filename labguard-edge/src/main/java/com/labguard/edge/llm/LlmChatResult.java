package com.labguard.edge.llm;

import java.util.ArrayList;
import java.util.List;

/**
 * DeepSeek 对话结构化响应解析结果（含自然语言回复、增删改盯盘规则意图、可选控制建议）。
 */
public class LlmChatResult {

    private String reply;
    private String riskLevel;
    private long latencyMs;
    private List<WatchRule> rulesToAdd = new ArrayList<>();
    private List<String> ruleIdsToRemove = new ArrayList<>();
    private boolean clearAllRules;
    private LlmSuggestedAction suggestedAction;

    public String getReply() {
        return reply;
    }

    public void setReply(String reply) {
        this.reply = reply;
    }

    public String getRiskLevel() {
        return riskLevel;
    }

    public void setRiskLevel(String riskLevel) {
        this.riskLevel = riskLevel;
    }

    public long getLatencyMs() {
        return latencyMs;
    }

    public void setLatencyMs(long latencyMs) {
        this.latencyMs = latencyMs;
    }

    public List<WatchRule> getRulesToAdd() {
        return rulesToAdd;
    }

    public void setRulesToAdd(List<WatchRule> rulesToAdd) {
        this.rulesToAdd = rulesToAdd == null ? new ArrayList<>() : rulesToAdd;
    }

    public List<String> getRuleIdsToRemove() {
        return ruleIdsToRemove;
    }

    public void setRuleIdsToRemove(List<String> ruleIdsToRemove) {
        this.ruleIdsToRemove = ruleIdsToRemove == null ? new ArrayList<>() : ruleIdsToRemove;
    }

    public boolean isClearAllRules() {
        return clearAllRules;
    }

    public void setClearAllRules(boolean clearAllRules) {
        this.clearAllRules = clearAllRules;
    }

    public LlmSuggestedAction getSuggestedAction() {
        return suggestedAction;
    }

    public void setSuggestedAction(LlmSuggestedAction suggestedAction) {
        this.suggestedAction = suggestedAction;
    }
}
