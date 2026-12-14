package com.labguard.edge.event;

/** 设备在线状态（ESP32 网关 / STM32 串口链路）。 */
public class DeviceStatusEvent {

    private final String topic;
    private final String device;
    private final boolean online;
    private final String payload;

    public DeviceStatusEvent(String topic, String device, boolean online, String payload) {
        this.topic = topic;
        this.device = device;
        this.online = online;
        this.payload = payload;
    }

    public String getTopic() {
        return topic;
    }

    public String getDevice() {
        return device;
    }

    public boolean isOnline() {
        return online;
    }

    public String getPayload() {
        return payload;
    }
}
