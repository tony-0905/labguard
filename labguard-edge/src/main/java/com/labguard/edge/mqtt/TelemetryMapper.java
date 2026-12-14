package com.labguard.edge.mqtt;

import com.labguard.edge.domain.Telemetry;

/**
 * 把 MQTT 主题 + 原始 payload 映射为标准 {@link Telemetry}。
 * 返回 null 表示该消息不是可入库的遥测（如在线状态、PING/PONG、无物理量的模拟 demo）。
 */
public interface TelemetryMapper {

    Telemetry map(String topic, byte[] payload);
}