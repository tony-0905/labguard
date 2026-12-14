package com.labguard.edge.event;

/** 设备事件（烟雾报警、急停、复位、看门狗复位等），payload 保持原始 JSON。 */
public class DeviceEventReceivedEvent {

    private final String topic;
    private final String payload;

    public DeviceEventReceivedEvent(String topic, String payload) {
        this.topic = topic;
        this.payload = payload;
    }

    public String getTopic() {
        return topic;
    }

    public String getPayload() {
        return payload;
    }
}
