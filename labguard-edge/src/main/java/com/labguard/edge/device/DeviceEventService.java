package com.labguard.edge.device;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.audit.AuditEvent;
import com.labguard.edge.audit.AuditService;
import com.labguard.edge.event.DeviceEventReceivedEvent;
import com.labguard.edge.event.DeviceStatusEvent;
import com.labguard.edge.runtime.EdgeRuntimeState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * 设备事件与在线状态处理：写审计、更新内存实时快照与 Redis 快照。
 *
 * <p>急停/烟雾事件是后端必须显式响应的一级告警，这里只负责记录和暴露状态，
 * 不直接下发命令；远程控制由 {@code TelemetryPipeline} 与人工接口决定。
 */
@Service
public class DeviceEventService {

    private static final Logger log = LoggerFactory.getLogger(DeviceEventService.class);
    private static final String STATUS_KEY_PREFIX = "labguard:device:status:";
    private static final String LAST_EVENT_KEY = "labguard:device:event:last";

    private final AuditService auditService;
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final EdgeRuntimeState runtimeState;

    public DeviceEventService(AuditService auditService, StringRedisTemplate redis, ObjectMapper mapper) {
        this(auditService, redis, mapper, (EdgeRuntimeState) null);
    }

    @Autowired
    public DeviceEventService(AuditService auditService, StringRedisTemplate redis, ObjectMapper mapper,
                              ObjectProvider<EdgeRuntimeState> runtimeStateProvider) {
        this(auditService, redis, mapper, runtimeStateProvider.getIfAvailable());
    }

    DeviceEventService(AuditService auditService, StringRedisTemplate redis, ObjectMapper mapper,
                       EdgeRuntimeState runtimeState) {
        this.auditService = auditService;
        this.redis = redis;
        this.mapper = mapper;
        this.runtimeState = runtimeState;
    }

    @EventListener
    public void onStatus(DeviceStatusEvent event) {
        log.info("设备在线状态：{} = {}", event.getDevice(), event.isOnline() ? "online" : "offline");
        if (runtimeState != null) {
            runtimeState.updateDeviceStatus(event.getDevice(), event.isOnline());
        }
        auditService.record(new AuditEvent("device_status", event.getDevice(), event.getDevice(),
                event.getPayload(), System.currentTimeMillis()));
        try {
            redis.opsForValue().set(STATUS_KEY_PREFIX + event.getDevice(),
                    event.isOnline() ? "online" : "offline");
        } catch (Exception e) {
            log.warn("设备状态写入 Redis 失败：{}", e.getMessage());
        }
    }

    @EventListener
    public void onEvent(DeviceEventReceivedEvent event) {
        String code = null;
        String message = null;
        try {
            JsonNode root = mapper.readTree(event.getPayload());
            code = text(root, "code");
            message = text(root, "message");
        } catch (Exception e) {
            log.warn("设备事件解析失败：{}", e.getMessage());
        }
        long now = System.currentTimeMillis();
        log.info("设备事件：code={} message={}", code, message);
        if (runtimeState != null) {
            runtimeState.recordDeviceEvent(code, message, event.getPayload(), now);
        }
        auditService.record(new AuditEvent("device_event", "stm32", code,
                event.getPayload(), now));
        try {
            redis.opsForValue().set(LAST_EVENT_KEY, event.getPayload());
        } catch (Exception e) {
            log.warn("设备事件写入 Redis 失败：{}", e.getMessage());
        }
    }

    private static String text(JsonNode root, String field) {
        JsonNode node = root.get(field);
        return node == null || node.isNull() ? null : node.asText();
    }
}
