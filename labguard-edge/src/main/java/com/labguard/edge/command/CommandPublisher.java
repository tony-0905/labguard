package com.labguard.edge.command;

/** 命令发布通道抽象：由 MQTT 接入层实现，避免命令服务直接依赖具体传输。 */
public interface CommandPublisher {

    boolean publish(String topic, String payload);
}
