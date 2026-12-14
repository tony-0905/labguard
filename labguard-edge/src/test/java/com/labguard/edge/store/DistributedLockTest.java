package com.labguard.edge.store;

import com.labguard.edge.config.LabGuardRedisProperties;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DistributedLockTest {

    @SuppressWarnings("unchecked")
    private static ValueOperations<String, String> mockValueOps(StringRedisTemplate redis) {
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        return ops;
    }

    @Test
    void tryLockReturnsTokenWhenAcquired() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mockValueOps(redis);
        when(ops.setIfAbsent(eq("labguard:lock:t1"), anyString(), any(Duration.class))).thenReturn(true);

        DistributedLock lock = new DistributedLock(redis, new LabGuardRedisProperties());
        assertNotNull(lock.tryLock("t1"));
    }

    @Test
    void tryLockReturnsNullWhenBusy() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mockValueOps(redis);
        when(ops.setIfAbsent(eq("labguard:lock:t1"), anyString(), any(Duration.class))).thenReturn(false);

        DistributedLock lock = new DistributedLock(redis, new LabGuardRedisProperties());
        assertNull(lock.tryLock("t1"));
    }

    @SuppressWarnings("unchecked")
    @Test
    void unlockReturnsTrueWhenScriptDeletesKey() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any())).thenReturn(1L);

        DistributedLock lock = new DistributedLock(redis, new LabGuardRedisProperties());
        assertTrue(lock.unlock("t1", "token"));
    }

    @SuppressWarnings("unchecked")
    @Test
    void unlockReturnsFalseWhenScriptDeletesNothing() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), any())).thenReturn(0L);

        DistributedLock lock = new DistributedLock(redis, new LabGuardRedisProperties());
        assertFalse(lock.unlock("t1", "token"));
    }
}