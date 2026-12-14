package com.labguard.edge.event;

/** 收到 ESP32 的 ACK 原始 payload，由命令服务解析并关联命令 id。 */
public class AckReceivedEvent {

    private final String payload;

    public AckReceivedEvent(String payload) {
        this.payload = payload;
    }

    public String getPayload() {
        return payload;
    }
}
