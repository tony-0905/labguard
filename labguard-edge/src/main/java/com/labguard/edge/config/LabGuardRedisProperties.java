package com.labguard.edge.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Redis 相关配置：窗口键名、容量、TTL、锁 TTL，全部从 application.yml 注入。 */
@ConfigurationProperties(prefix = "labguard.redis")
public class LabGuardRedisProperties {

    private String telemetryWindowKey = "labguard:telemetry:window";
    private int telemetryWindowCapacity = 180;
    private long telemetryWindowTtlSeconds = 180;
    private long taskStateTtlSeconds = 3600;
    private long lockTtlSeconds = 10;

    public String getTelemetryWindowKey() {
        return telemetryWindowKey;
    }

    public void setTelemetryWindowKey(String telemetryWindowKey) {
        this.telemetryWindowKey = telemetryWindowKey;
    }

    public int getTelemetryWindowCapacity() {
        return telemetryWindowCapacity;
    }

    public void setTelemetryWindowCapacity(int telemetryWindowCapacity) {
        this.telemetryWindowCapacity = telemetryWindowCapacity;
    }

    public long getTelemetryWindowTtlSeconds() {
        return telemetryWindowTtlSeconds;
    }

    public void setTelemetryWindowTtlSeconds(long telemetryWindowTtlSeconds) {
        this.telemetryWindowTtlSeconds = telemetryWindowTtlSeconds;
    }

    public long getTaskStateTtlSeconds() {
        return taskStateTtlSeconds;
    }

    public void setTaskStateTtlSeconds(long taskStateTtlSeconds) {
        this.taskStateTtlSeconds = taskStateTtlSeconds;
    }

    public long getLockTtlSeconds() {
        return lockTtlSeconds;
    }

    public void setLockTtlSeconds(long lockTtlSeconds) {
        this.lockTtlSeconds = lockTtlSeconds;
    }
}