package com.labguard.edge.laya;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 本地 laya 推理服务配置；服务不可用时评估自动回退到规则打分。 */
@ConfigurationProperties(prefix = "labguard.laya")
public class LayaProperties {

    private boolean enabled = false;
    private String url = "http://127.0.0.1:8765/predict";
    private String model = "laya";
    private int timeoutMillis = 2000;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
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
}
