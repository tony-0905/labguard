package com.labguard.edge.store;

import com.labguard.edge.config.LabGuardRedisProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 基于 Redis String 的任务状态存储：key 形如 {@code labguard:task:<taskId>}，
 * 每次写入刷新 TTL，任务长期无更新时自动过期，避免残留僵尸状态。
 */
@Component
public class RedisTaskStateStore implements TaskStateStore {

    private static final String PREFIX = "labguard:task:";

    private final StringRedisTemplate redis;
    private final LabGuardRedisProperties properties;

    public RedisTaskStateStore(StringRedisTemplate redis, LabGuardRedisProperties properties) {
        this.redis = redis;
        this.properties = properties;
    }

    @Override
    public void save(String taskId, String state) {
        redis.opsForValue().set(PREFIX + taskId, state,
                Duration.ofSeconds(properties.getTaskStateTtlSeconds()));
    }

    @Override
    public String load(String taskId) {
        return redis.opsForValue().get(PREFIX + taskId);
    }
}