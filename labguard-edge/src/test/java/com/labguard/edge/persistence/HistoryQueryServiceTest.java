package com.labguard.edge.persistence;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HistoryQueryServiceTest {

    @Test
    void throws503CodeWhenRdsDisabled() {
        HistoryQueryService service = new HistoryQueryService((JdbcTemplate) null, null);
        RdsUnavailableException ex = assertThrows(RdsUnavailableException.class,
                () -> service.queryTelemetry(null, null, 100));
        assertEquals("RDS_DISABLED", ex.getCode());
    }

    @Test
    void throwsUnavailableWhenSchemaNotReady() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        RdsSchemaManager schema = mock(RdsSchemaManager.class);
        when(schema.ensureInitialized()).thenReturn(false);
        HistoryQueryService service = new HistoryQueryService(jdbc, schema);

        RdsUnavailableException ex = assertThrows(RdsUnavailableException.class,
                () -> service.queryEvents(null, null, null, true, 50));
        assertEquals("RDS_UNAVAILABLE", ex.getCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void queryTelemetryUsesDirectQueryBelowLimitAndDownsamplesAboveLimit() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        RdsSchemaManager schema = mock(RdsSchemaManager.class);
        when(schema.ensureInitialized()).thenReturn(true);
        HistoryQueryService service = new HistoryQueryService(jdbc, schema);

        when(jdbc.queryForObject(anyString(), any(RowMapper.class), any(), any()))
                .thenReturn(new long[]{50L, 1_000L, 100_000L});
        when(jdbc.query(anyString(), any(RowMapper.class), any(), any(), any()))
                .thenReturn(Collections.emptyList());

        Map<String, Object> direct = service.queryTelemetry(1_000L, 100_000L, 600);
        assertEquals(50L, direct.get("total"));
        assertFalse((Boolean) direct.get("sampled"));

        when(jdbc.queryForObject(anyString(), any(RowMapper.class), any(), any()))
                .thenReturn(new long[]{5_000L, 10_000L, 86_400_000L});
        when(jdbc.query(anyString(), any(RowMapper.class), any(), any(), any(), any(), any()))
                .thenReturn(Collections.emptyList());

        Map<String, Object> sampled = service.queryTelemetry(1_000L, 86_400_000L, 600);
        assertEquals(5_000L, sampled.get("total"));
        assertTrue((Boolean) sampled.get("sampled"));
        verify(jdbc).query(contains("GROUP BY FLOOR"), any(RowMapper.class), any(), any(), eq(10_000L), any(), eq(600));
    }
}
