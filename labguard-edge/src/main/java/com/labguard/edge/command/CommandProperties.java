package com.labguard.edge.command;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 命令通道配置：命令 id 前缀、ACK 超时、payload 上限与自动去重窗口。
 *
 * <p>协议 v1 要求整条命令不超过 256 字节，超出时直接拒绝而不是截断。
 */
@ConfigurationProperties(prefix = "labguard.command")
public class CommandProperties {

    private String idPrefix = "pc-";
    private int ackTimeoutSeconds = 10;
    private int maxPayloadBytes = 256;
    private long dedupeTtlSeconds = 60;

    public String getIdPrefix() {
        return idPrefix;
    }

    public void setIdPrefix(String idPrefix) {
        this.idPrefix = idPrefix;
    }

    public int getAckTimeoutSeconds() {
        return ackTimeoutSeconds;
    }

    public void setAckTimeoutSeconds(int ackTimeoutSeconds) {
        this.ackTimeoutSeconds = ackTimeoutSeconds;
    }

    public int getMaxPayloadBytes() {
        return maxPayloadBytes;
    }

    public void setMaxPayloadBytes(int maxPayloadBytes) {
        this.maxPayloadBytes = maxPayloadBytes;
    }

    public long getDedupeTtlSeconds() {
        return dedupeTtlSeconds;
    }

    public void setDedupeTtlSeconds(long dedupeTtlSeconds) {
        this.dedupeTtlSeconds = dedupeTtlSeconds;
    }
}
