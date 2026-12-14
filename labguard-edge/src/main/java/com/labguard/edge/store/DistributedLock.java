package com.labguard.edge.store;

import com.labguard.edge.config.LabGuardRedisProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collections;
import java.util.UUID;

/**
 * 基于 Redis 的简单分布式锁（单实例 SET NX PX + Lua 安全释放）。
 *
 * <p>释放时用 Lua 比较 token 再删除，避免误删别人的锁。注意：这是单主 Redis 的近似互斥，
 * 跨实例强一致场景应换 Redisson / RedLock。加锁失败返回 null，由调用方决定重试或放弃。
 */
@Component
public class DistributedLock {

    private static final String PREFIX = "labguard:lock:";

    private static final RedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then "
                    + "return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redis;
    private final LabGuardRedisProperties properties;

    public DistributedLock(StringRedisTemplate redis, LabGuardRedisProperties properties) {
        this.redis = redis;
        this.properties = properties;
    }

    /** 尝试加锁，成功返回持有 token，失败返回 null。 */
    public String tryLock(String name) {
        String token = UUID.randomUUID().toString();
        Boolean acquired = redis.opsForValue().setIfAbsent(PREFIX + name, token,
                Duration.ofSeconds(properties.getLockTtlSeconds()));
        return Boolean.TRUE.equals(acquired) ? token : null;
    }

    /** 只有持有对应 token 时才释放，防止误删他人锁。 */
    public boolean unlock(String name, String token) {
        Long deleted = redis.execute(UNLOCK_SCRIPT, Collections.singletonList(PREFIX + name), token);
        return deleted != null && deleted > 0;
    }
}