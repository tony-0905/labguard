package com.labguard.edge.store;

import com.labguard.edge.config.LabGuardRedisProperties;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisTaskStateStoreTest {

    @SuppressWarnings("unchecked")
    private static ValueOperations<String, String> mockValueOps(StringRedisTemplate redis) {
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        return ops;
    }

    @Test
    void saveWritesPrefixedKeyWithTtl() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mockValueOps(redis);
        LabGuardRedisProperties properties = new LabGuardRedisProperties();
        properties.setTaskStateTtlSeconds(3600);
        RedisTaskStateStore store = new RedisTaskStateStore(redis, properties);

        store.save("t1", "running");

        verify(ops).set(eq("labguard:task:t1"), eq("running"), eq(Duration.ofSeconds(3600)));
    }

    @Test
    void loadReadsPrefixedKey() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mockValueOps(redis);
        when(ops.get("labguard:task:t1")).thenReturn("running");
        RedisTaskStateStore store = new RedisTaskStateStore(redis, new LabGuardRedisProperties());

        assertEquals("running", store.load("t1"));
    }

    @SuppressWarnings("unused")
    private static Duration unused(Duration d) {
        return d;
    }
}