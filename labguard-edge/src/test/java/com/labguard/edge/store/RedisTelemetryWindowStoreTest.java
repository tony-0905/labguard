package com.labguard.edge.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.config.LabGuardRedisProperties;
import com.labguard.edge.domain.Telemetry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisTelemetryWindowStoreTest {

    @SuppressWarnings("unchecked")
    private static ListOperations<String, String> mockListOps(StringRedisTemplate redis) {
        ListOperations<String, String> ops = mock(ListOperations.class);
        when(redis.opsForList()).thenReturn(ops);
        return ops;
    }

    private static LabGuardRedisProperties properties() {
        LabGuardRedisProperties properties = new LabGuardRedisProperties();
        properties.setTelemetryWindowKey("k");
        properties.setTelemetryWindowCapacity(5);
        properties.setTelemetryWindowTtlSeconds(60);
        return properties;
    }

    @Test
    void pushLeftPushTrimAndExpire() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ListOperations<String, String> ops = mockListOps(redis);
        RedisTelemetryWindowStore store = new RedisTelemetryWindowStore(redis, new ObjectMapper(), properties());

        store.push(Telemetry.of(24.0, 45.0, 500.0, 10.0, 10.0, 1_000L));

        verify(ops).leftPush(eq("k"), anyString());
        verify(ops).trim(eq("k"), eq(0L), eq(4L));
        verify(redis).expire(eq("k"), eq(Duration.ofSeconds(60)));
    }

    @Test
    void recentDeserializesItems() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ListOperations<String, String> ops = mockListOps(redis);
        ObjectMapper mapper = new ObjectMapper();
        String json = mapper.writeValueAsString(Telemetry.of(24.0, 45.0, 500.0, 10.0, 10.0, 1_000L));
        when(ops.range("k", 0, 1)).thenReturn(Collections.singletonList(json));

        RedisTelemetryWindowStore store = new RedisTelemetryWindowStore(redis, mapper, properties());
        List<Telemetry> recent = store.recent(2);

        assertEquals(1, recent.size());
        assertEquals(24.0, recent.get(0).tempC, 1e-9);
    }

    @Test
    void recentWithZeroOrNegativeLimitReturnsEmpty() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RedisTelemetryWindowStore store = new RedisTelemetryWindowStore(redis, new ObjectMapper(), properties());
        assertEquals(0, store.recent(0).size());
        verify(redis, org.mockito.Mockito.never()).opsForList();
    }
}