package com.labguard.edge.audit;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * RDS（MySQL）持久化与审计配置；默认关闭，本地开发与单元测试不依赖外部数据库。
 *
 * <p>本地联调默认指向虚拟机 192.168.100.101:3307 的 Docker MySQL，
 * 上云时通过环境变量切换为华为云 RDS for MySQL 连接串。
 */
@ConfigurationProperties(prefix = "labguard.rds")
public class AuditProperties {

    private boolean enabled = false;
    private String url = "";
    private String username = "";
    private String password = "";
    private String table = "labguard_audit";
    private int telemetryRetentionDays = 30;
    private int auditRetentionDays = 90;
    private int commandRetentionDays = 90;
    /** 稳态 NOOP 评估写入审计表的最小间隔（秒），0 表示每条都写；非 NOOP 与联锁事件始终立即写入。 */
    private int noopAuditIntervalSeconds = 60;
    private int poolMaxSize = 5;
    private int connectionTimeoutMillis = 2000;
    private int queueCapacity = 1000;
    private int batchSize = 20;
    private long flushIntervalMillis = 1000L;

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

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public String getTable() {
        return table;
    }

    public void setTable(String table) {
        this.table = table;
    }

    public int getTelemetryRetentionDays() {
        return telemetryRetentionDays;
    }

    public void setTelemetryRetentionDays(int telemetryRetentionDays) {
        this.telemetryRetentionDays = telemetryRetentionDays;
    }

    public int getAuditRetentionDays() {
        return auditRetentionDays;
    }

    public void setAuditRetentionDays(int auditRetentionDays) {
        this.auditRetentionDays = auditRetentionDays;
    }

    public int getCommandRetentionDays() {
        return commandRetentionDays;
    }

    public void setCommandRetentionDays(int commandRetentionDays) {
        this.commandRetentionDays = commandRetentionDays;
    }

    public int getNoopAuditIntervalSeconds() {
        return noopAuditIntervalSeconds;
    }

    public void setNoopAuditIntervalSeconds(int noopAuditIntervalSeconds) {
        this.noopAuditIntervalSeconds = noopAuditIntervalSeconds;
    }

    public int getPoolMaxSize() {
        return poolMaxSize;
    }

    public void setPoolMaxSize(int poolMaxSize) {
        this.poolMaxSize = poolMaxSize;
    }

    public int getConnectionTimeoutMillis() {
        return connectionTimeoutMillis;
    }

    public void setConnectionTimeoutMillis(int connectionTimeoutMillis) {
        this.connectionTimeoutMillis = connectionTimeoutMillis;
    }

    public int getQueueCapacity() {
        return queueCapacity;
    }

    public void setQueueCapacity(int queueCapacity) {
        this.queueCapacity = queueCapacity;
    }

    public int getBatchSize() {
        return batchSize;
    }

    public void setBatchSize(int batchSize) {
        this.batchSize = batchSize;
    }

    public long getFlushIntervalMillis() {
        return flushIntervalMillis;
    }

    public void setFlushIntervalMillis(long flushIntervalMillis) {
        this.flushIntervalMillis = flushIntervalMillis;
    }
}
