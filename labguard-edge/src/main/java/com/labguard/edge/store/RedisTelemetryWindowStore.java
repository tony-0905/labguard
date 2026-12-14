package com.labguard.edge.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.config.LabGuardRedisProperties;
import com.labguard.edge.domain.Telemetry;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 基于 Redis List 的最新遥测窗口实现。
 *
 * <p>用 {@code LPUSH} 把最新一条推到头部，{@code LTRIM} 裁到容量上限，{@code EXPIRE} 保证
 * 长时间无写入时窗口自动过期，避免陈旧数据。遥测以 JSON 存储，结构随 {@link Telemetry} 演进。
 */
@Component
public class RedisTelemetryWindowStore implements TelemetryWindowStore {

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final LabGuardRedisProperties properties;

    public RedisTelemetryWindowStore(StringRedisTemplate redis, ObjectMapper mapper,
                                     LabGuardRedisProperties properties) {
        this.redis = redis;
        this.mapper = mapper;
        this.properties = properties;
    }

    @Override
    public void push(Telemetry telemetry) {
        String key = key();
        redis.opsForList().leftPush(key, toJson(telemetry));
        redis.opsForList().trim(key, 0, properties.getTelemetryWindowCapacity() - 1);
        redis.expire(key, Duration.ofSeconds(properties.getTelemetryWindowTtlSeconds()));
    }

    @Override
    public List<Telemetry> recent(int limit) {
        if (limit <= 0) {
            return Collections.emptyList();
        }
        List<String> raw = redis.opsForList().range(key(), 0, limit - 1);
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyList();
        }
        List<Telemetry> result = new ArrayList<>(raw.size());
        for (String item : raw) {
            result.add(fromJson(item));
        }
        return result;
    }

    @Override
    public String key() {
        return properties.getTelemetryWindowKey();
    }

    private String toJson(Telemetry telemetry) {
        try {
            return mapper.writeValueAsString(telemetry);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("遥测序列化失败", e);
        }
    }

    private Telemetry fromJson(String json) {
        try {
            return mapper.readValue(json, Telemetry.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("遥测反序列化失败", e);
        }
    }
}