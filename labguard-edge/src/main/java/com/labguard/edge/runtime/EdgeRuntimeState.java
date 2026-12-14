package com.labguard.edge.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.assess.Assessment;
import com.labguard.edge.domain.Telemetry;
import com.labguard.edge.safety.InterlockResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 边缘实时态势内存快照：缓存最新遥测、Laya 决策评估、安全联锁、设备在线态与最近硬件事件。
 *
 * <p>前端轮询 {@code /api/dashboard/status} 时直接读内存快照，避免重复触发 Laya 推理或高频率打 DB；
 * 若进程刚重启尚未收到在线状态报文，则降级回查 Redis 中的最新快照。
 */
@Component
public class EdgeRuntimeState {

    private static final Logger log = LoggerFactory.getLogger(EdgeRuntimeState.class);
    private static final String STATUS_KEY_PREFIX = "labguard:device:status:";
    private static final String LAST_EVENT_KEY = "labguard:device:event:last";

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    private volatile Telemetry latestTelemetry;
    private volatile Assessment latestAssessment;
    private volatile InterlockResult latestInterlock;
    private volatile boolean layaLastHit;
    private volatile long lastTelemetryAt;
    private volatile long lastAssessmentAt;
    private volatile Boolean esp32Online;
    private volatile Boolean stm32Online;
    private volatile Map<String, Object> lastDeviceEvent;

    public EdgeRuntimeState() {
        this((StringRedisTemplate) null, new ObjectMapper());
    }

    @Autowired
    public EdgeRuntimeState(ObjectProvider<StringRedisTemplate> redisProvider, ObjectMapper mapper) {
        this(redisProvider.getIfAvailable(), mapper);
    }

    EdgeRuntimeState(StringRedisTemplate redis, ObjectMapper mapper) {
        this.redis = redis;
        this.mapper = mapper == null ? new ObjectMapper() : mapper;
    }

    /** 记录最新一次流水线处理完成的遥测、联锁与评估结果。 */
    public void recordPipelineResult(Telemetry telemetry, InterlockResult interlock, Assessment assessment) {
        long now = System.currentTimeMillis();
        if (telemetry != null) {
            this.latestTelemetry = telemetry;
            this.lastTelemetryAt = telemetry.timestampMillis > 0 ? telemetry.timestampMillis : now;
        }
        if (interlock != null) {
            this.latestInterlock = interlock;
        }
        if (assessment != null) {
            this.latestAssessment = assessment;
            this.lastAssessmentAt = now;
            this.layaLastHit = assessment.getReasons() != null
                    && assessment.getReasons().stream().anyMatch(r -> r != null && r.startsWith("laya "));
        }
    }

    /** 更新设备在线状态（esp32 / stm32）。 */
    public void updateDeviceStatus(String device, boolean online) {
        if ("esp32".equalsIgnoreCase(device)) {
            this.esp32Online = online;
        } else if ("stm32".equalsIgnoreCase(device)) {
            this.stm32Online = online;
        }
    }

    /** 记录最新一次硬件安全/系统事件。 */
    public void recordDeviceEvent(String code, String message, String rawPayload, long receivedAt) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("code", code);
        event.put("message", message);
        event.put("payload", rawPayload);
        event.put("receivedAt", receivedAt);
        this.lastDeviceEvent = Collections.unmodifiableMap(event);
    }

    public Telemetry getLatestTelemetry() {
        return latestTelemetry;
    }

    public Assessment getLatestAssessment() {
        return latestAssessment;
    }

    public InterlockResult getLatestInterlock() {
        return latestInterlock;
    }

    public boolean isLayaLastHit() {
        return layaLastHit;
    }

    public long getLastTelemetryAt() {
        return lastTelemetryAt;
    }

    public long getLastAssessmentAt() {
        return lastAssessmentAt;
    }

    public Boolean getEsp32Online() {
        if (esp32Online != null) {
            return esp32Online;
        }
        return readOnlineFromRedis("esp32");
    }

    public Boolean getStm32Online() {
        if (stm32Online != null) {
            return stm32Online;
        }
        return readOnlineFromRedis("stm32");
    }

    public Map<String, Object> getLastDeviceEvent() {
        if (lastDeviceEvent != null) {
            return lastDeviceEvent;
        }
        return readLastEventFromRedis();
    }

    private Boolean readOnlineFromRedis(String device) {
        if (redis == null) {
            return null;
        }
        try {
            String value = redis.opsForValue().get(STATUS_KEY_PREFIX + device);
            if (value == null) {
                return null;
            }
            return "online".equalsIgnoreCase(value.trim());
        } catch (Exception e) {
            log.debug("读取 Redis 设备在线状态失败（{}）：{}", device, e.getMessage());
            return null;
        }
    }

    private Map<String, Object> readLastEventFromRedis() {
        if (redis == null) {
            return null;
        }
        try {
            String raw = redis.opsForValue().get(LAST_EVENT_KEY);
            if (raw == null || raw.isEmpty()) {
                return null;
            }
            JsonNode root = mapper.readTree(raw);
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("code", root.has("code") ? root.get("code").asText() : null);
            event.put("message", root.has("message") ? root.get("message").asText() : null);
            event.put("payload", raw);
            event.put("receivedAt", null);
            return Collections.unmodifiableMap(event);
        } catch (Exception e) {
            log.debug("读取 Redis 最近设备事件失败：{}", e.getMessage());
            return null;
        }
    }
}
