package com.labguard.edge.llm;

import com.labguard.edge.domain.Telemetry;

import java.util.Locale;

/**
 * 用户通过自然语言交由 DeepSeek 编译下沉至边缘侧的自定义盯盘规则。
 *
 * <p>边缘侧在每帧遥测到达时纯内存毫秒级巡检（零 token 消耗、不阻塞安全联锁与 MQTT 主链路），
 * 越界时立即发出告警通知并按冷却间隔按需唤醒云端大模型给出处置建议。
 */
public class WatchRule {

    private String id;
    private String name;
    /** temp_c | humidity_pct | light_lux | smoke_pct */
    private String metric;
    /** GT | GTE | LT | LTE */
    private String operator;
    private double threshold;
    /** INFO | WARN | CRITICAL */
    private String severity = "WARN";
    /** 同一规则连续触发的最小告警冷却秒数，默认 60 秒防止每 5 秒刷屏。 */
    private int cooldownSec = 60;
    private String advice;
    private boolean enabled = true;
    private long createdAt;
    private long lastTriggeredAt;
    private int triggerCount;
    private Double lastObservedValue;
    private boolean currentlyBreached;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getMetric() {
        return metric;
    }

    public void setMetric(String metric) {
        this.metric = metric;
    }

    public String getOperator() {
        return operator;
    }

    public void setOperator(String operator) {
        this.operator = operator;
    }

    public double getThreshold() {
        return threshold;
    }

    public void setThreshold(double threshold) {
        this.threshold = threshold;
    }

    public String getSeverity() {
        return severity;
    }

    public void setSeverity(String severity) {
        this.severity = severity;
    }

    public int getCooldownSec() {
        return cooldownSec;
    }

    public void setCooldownSec(int cooldownSec) {
        this.cooldownSec = cooldownSec;
    }

    public String getAdvice() {
        return advice;
    }

    public void setAdvice(String advice) {
        this.advice = advice;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(long createdAt) {
        this.createdAt = createdAt;
    }

    public long getLastTriggeredAt() {
        return lastTriggeredAt;
    }

    public void setLastTriggeredAt(long lastTriggeredAt) {
        this.lastTriggeredAt = lastTriggeredAt;
    }

    public int getTriggerCount() {
        return triggerCount;
    }

    public void setTriggerCount(int triggerCount) {
        this.triggerCount = triggerCount;
    }

    public Double getLastObservedValue() {
        return lastObservedValue;
    }

    public void setLastObservedValue(Double lastObservedValue) {
        this.lastObservedValue = lastObservedValue;
    }

    public boolean isCurrentlyBreached() {
        return currentlyBreached;
    }

    public void setCurrentlyBreached(boolean currentlyBreached) {
        this.currentlyBreached = currentlyBreached;
    }

    /** 读取规则对应传感通道的当前数值，缺失时返回 null。 */
    public Double extractValue(Telemetry telemetry) {
        if (telemetry == null || metric == null) {
            return null;
        }
        double v;
        switch (metric) {
            case "temp_c":
                v = telemetry.tempC;
                break;
            case "humidity_pct":
                v = telemetry.humidityPct;
                break;
            case "light_lux":
                v = telemetry.lux;
                break;
            case "smoke_pct":
                v = telemetry.smokePpm;
                break;
            default:
                return null;
        }
        return Telemetry.missing(v) ? null : v;
    }

    /** 判断给定实测值是否触发本条盯盘阈值。 */
    public boolean matches(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value) || operator == null) {
            return false;
        }
        switch (operator) {
            case "GT":
                return value > threshold;
            case "GTE":
                return value >= threshold;
            case "LT":
                return value < threshold;
            case "LTE":
                return value <= threshold;
            default:
                return false;
        }
    }

    /** 面向界面和提示词的人类可读条件表达式，如「温度 > 24.5°C」。 */
    public String getConditionText() {
        return metricLabel(metric) + " " + operatorSymbol(operator) + " "
                + formatThreshold(metric, threshold) + metricUnit(metric);
    }

    public static String normalizeMetric(String raw) {
        if (raw == null) {
            return null;
        }
        String key = raw.trim().toLowerCase(Locale.ROOT);
        if ("temp_c".equals(key) || "temp".equals(key) || "temperature".equals(key) || "温度".equals(key)) {
            return "temp_c";
        }
        if ("humidity_pct".equals(key) || "humidity".equals(key) || "hum".equals(key) || "湿度".equals(key)) {
            return "humidity_pct";
        }
        if ("light_lux".equals(key) || "light".equals(key) || "lux".equals(key) || "brightness".equals(key)
                || "光照".equals(key) || "亮度".equals(key)) {
            return "light_lux";
        }
        if ("smoke_pct".equals(key) || "smoke".equals(key) || "smoke_ppm".equals(key) || "烟雾".equals(key)) {
            return "smoke_pct";
        }
        return null;
    }

    public static String normalizeOperator(String raw) {
        if (raw == null) {
            return null;
        }
        String key = raw.trim().toUpperCase(Locale.ROOT);
        if ("GT".equals(key) || ">".equals(key) || "ABOVE".equals(key) || "大于".equals(key)) {
            return "GT";
        }
        if ("GTE".equals(key) || ">=".equals(key) || "GE".equals(key) || "≥".equals(key) || "不低于".equals(key)) {
            return "GTE";
        }
        if ("LT".equals(key) || "<".equals(key) || "BELOW".equals(key) || "小于".equals(key)) {
            return "LT";
        }
        if ("LTE".equals(key) || "<=".equals(key) || "LE".equals(key) || "≤".equals(key) || "不高于".equals(key)) {
            return "LTE";
        }
        return null;
    }

    public static String normalizeSeverity(String raw) {
        if (raw == null) {
            return "WARN";
        }
        String key = raw.trim().toUpperCase(Locale.ROOT);
        if ("INFO".equals(key) || "WARN".equals(key) || "CRITICAL".equals(key)) {
            return key;
        }
        if ("HIGH".equals(key) || "DANGER".equals(key)) {
            return "CRITICAL";
        }
        return "WARN";
    }

    public static String metricLabel(String metric) {
        if ("temp_c".equals(metric)) {
            return "温度";
        }
        if ("humidity_pct".equals(metric)) {
            return "湿度";
        }
        if ("light_lux".equals(metric)) {
            return "相对亮度";
        }
        if ("smoke_pct".equals(metric)) {
            return "烟雾浓度";
        }
        return metric == null ? "指标" : metric;
    }

    public static String metricUnit(String metric) {
        return "temp_c".equals(metric) ? "°C" : "%";
    }

    public static String operatorSymbol(String op) {
        if ("GT".equals(op)) {
            return ">";
        }
        if ("GTE".equals(op)) {
            return "≥";
        }
        if ("LT".equals(op)) {
            return "<";
        }
        if ("LTE".equals(op)) {
            return "≤";
        }
        return op == null ? "" : op;
    }

    public static String formatThreshold(String metric, double val) {
        if ("temp_c".equals(metric) || "humidity_pct".equals(metric)) {
            return Math.abs(val - Math.rint(val)) < 1e-6
                    ? String.format(Locale.ROOT, "%.0f", val)
                    : String.format(Locale.ROOT, "%.1f", val);
        }
        return Math.abs(val - Math.rint(val)) < 1e-6
                ? String.format(Locale.ROOT, "%.0f", val)
                : String.format(Locale.ROOT, "%.1f", val);
    }
}
