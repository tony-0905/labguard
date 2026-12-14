package com.labguard.edge.llm;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 云端大语言模型复核配置（兼容 DeepSeek 官方 API 与华为云 ModelArts MaaS OpenAI 兼容接口）。
 *
 * <p>默认关闭（{@code enabled=false}），API Key 仅由环境变量 {@code LABGUARD_LLM_API_KEY} 注入；
 * 仅在边缘决策判定为 {@code Action.ESCALATE} 或控制台人工触发复核时异步调用，绝不阻塞安全联锁与 MQTT 主链路。
 */
@ConfigurationProperties(prefix = "labguard.llm")
public class LlmProperties {

    private boolean enabled = false;
    private String provider = "deepseek";
    private String baseUrl = "https://api.deepseek.com";
    private String apiKey = "";
    private String model = "deepseek-chat";
    private int timeoutMillis = 15000;
    private double temperature = 0.1;
    private int maxTokens = 512;
    /** 连续 ESCALATE 触发时的最小调用冷却间隔（秒），防止高频刷接口。 */
    private int cooldownSeconds = 30;
    /** 注入 DeepSeek 对话与自定义盯盘助手的基础系统提示词路径。 */
    private String systemPromptPath = "classpath:prompts/deepseek-labguard-system.txt";
    /** 可选附加系统提示词（支持通过配置或控制台实时注入实验室专属守则）。 */
    private String extraSystemPrompt = "";
    private double chatTemperature = 0.2;
    private int chatMaxTokens = 768;
    /** 盯盘规则触发后，自动调用云端大模型做主动研判的最小冷却间隔（秒）。 */
    private int watchAlertLlmCooldownSeconds = 60;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getProvider() {
        return provider;
    }

    public void setProvider(String provider) {
        this.provider = provider;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public int getTimeoutMillis() {
        return timeoutMillis;
    }

    public void setTimeoutMillis(int timeoutMillis) {
        this.timeoutMillis = timeoutMillis;
    }

    public double getTemperature() {
        return temperature;
    }

    public void setTemperature(double temperature) {
        this.temperature = temperature;
    }

    public int getMaxTokens() {
        return maxTokens;
    }

    public void setMaxTokens(int maxTokens) {
        this.maxTokens = maxTokens;
    }

    public int getCooldownSeconds() {
        return cooldownSeconds;
    }

    public void setCooldownSeconds(int cooldownSeconds) {
        this.cooldownSeconds = cooldownSeconds;
    }

    public String getSystemPromptPath() {
        return systemPromptPath;
    }

    public void setSystemPromptPath(String systemPromptPath) {
        this.systemPromptPath = systemPromptPath;
    }

    public String getExtraSystemPrompt() {
        return extraSystemPrompt;
    }

    public void setExtraSystemPrompt(String extraSystemPrompt) {
        this.extraSystemPrompt = extraSystemPrompt;
    }

    public double getChatTemperature() {
        return chatTemperature;
    }

    public void setChatTemperature(double chatTemperature) {
        this.chatTemperature = chatTemperature;
    }

    public int getChatMaxTokens() {
        return chatMaxTokens;
    }

    public void setChatMaxTokens(int chatMaxTokens) {
        this.chatMaxTokens = chatMaxTokens;
    }

    public int getWatchAlertLlmCooldownSeconds() {
        return watchAlertLlmCooldownSeconds;
    }

    public void setWatchAlertLlmCooldownSeconds(int watchAlertLlmCooldownSeconds) {
        this.watchAlertLlmCooldownSeconds = watchAlertLlmCooldownSeconds;
    }

    /** 是否已配置非空 API Key。 */
    public boolean isConfigured() {
        return apiKey != null && !apiKey.trim().isEmpty();
    }

    /** 解析 Chat Completions 完整请求地址，兼容只填域名、带 /v1 或完整 URL 三种写法。 */
    public String resolveChatCompletionsUrl() {
        String raw = baseUrl == null ? "" : baseUrl.trim();
        while (raw.endsWith("/")) {
            raw = raw.substring(0, raw.length() - 1);
        }
        if (raw.endsWith("/chat/completions")) {
            return raw;
        }
        return raw + "/chat/completions";
    }
}
