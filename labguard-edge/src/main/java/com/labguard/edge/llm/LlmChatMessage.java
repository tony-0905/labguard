package com.labguard.edge.llm;

import java.util.ArrayList;
import java.util.List;

/**
 * 控制台 DeepSeek AI 助手对话时间线中的单条消息（支持用户指令、助手回复与边缘/云端主动盯盘预警）。
 */
public class LlmChatMessage {

    private String id;
    /** user | assistant | alert */
    private String role;
    private String content;
    private String model;
    private String riskLevel;
    private long createdAt;
    private Long latencyMs;
    private List<WatchRule> addedRules = new ArrayList<>();
    private List<String> removedRuleIds = new ArrayList<>();
    private boolean clearedAllRules;
    private LlmSuggestedAction suggestedAction;
    private WatchAlert alert;
    private String error;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public String getRiskLevel() {
        return riskLevel;
    }

    public void setRiskLevel(String riskLevel) {
        this.riskLevel = riskLevel;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(long createdAt) {
        this.createdAt = createdAt;
    }

    public Long getLatencyMs() {
        return latencyMs;
    }

    public void setLatencyMs(Long latencyMs) {
        this.latencyMs = latencyMs;
    }

    public List<WatchRule> getAddedRules() {
        return addedRules;
    }

    public void setAddedRules(List<WatchRule> addedRules) {
        this.addedRules = addedRules == null ? new ArrayList<>() : addedRules;
    }

    public List<String> getRemovedRuleIds() {
        return removedRuleIds;
    }

    public void setRemovedRuleIds(List<String> removedRuleIds) {
        this.removedRuleIds = removedRuleIds == null ? new ArrayList<>() : removedRuleIds;
    }

    public boolean isClearedAllRules() {
        return clearedAllRules;
    }

    public void setClearedAllRules(boolean clearedAllRules) {
        this.clearedAllRules = clearedAllRules;
    }

    public LlmSuggestedAction getSuggestedAction() {
        return suggestedAction;
    }

    public void setSuggestedAction(LlmSuggestedAction suggestedAction) {
        this.suggestedAction = suggestedAction;
    }

    public WatchAlert getAlert() {
        return alert;
    }

    public void setAlert(WatchAlert alert) {
        this.alert = alert;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }
}
