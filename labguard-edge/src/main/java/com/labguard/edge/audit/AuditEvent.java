package com.labguard.edge.audit;

/** 一条审计事件：遥测、评估、命令、ACK 都落到同一张表/同一份归档。 */
public class AuditEvent {

    private String eventType;
    private String deviceId;
    private String module;
    private String payload;
    private long createdAt;

    public AuditEvent() {
    }

    public AuditEvent(String eventType, String deviceId, String module, String payload, long createdAt) {
        this.eventType = eventType;
        this.deviceId = deviceId;
        this.module = module;
        this.payload = payload;
        this.createdAt = createdAt;
    }

    public String getEventType() {
        return eventType;
    }

    public void setEventType(String eventType) {
        this.eventType = eventType;
    }

    public String getDeviceId() {
        return deviceId;
    }

    public void setDeviceId(String deviceId) {
        this.deviceId = deviceId;
    }

    public String getModule() {
        return module;
    }

    public void setModule(String module) {
        this.module = module;
    }

    public String getPayload() {
        return payload;
    }

    public void setPayload(String payload) {
        this.payload = payload;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(long createdAt) {
        this.createdAt = createdAt;
    }
}
