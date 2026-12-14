package com.labguard.edge.persistence;

import com.labguard.edge.assess.Action;
import com.labguard.edge.assess.Assessment;
import com.labguard.edge.audit.AuditProperties;
import com.labguard.edge.domain.Telemetry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.PreparedStatement;
import java.sql.Types;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TelemetryPersistenceServiceTest {

    @Test
    void nanFieldsAreConvertedToNullInRecordAndJdbcBinding() throws Exception {
        Telemetry telemetry = new Telemetry();
        telemetry.tempC = 23.156;
        telemetry.humidityPct = Double.NaN;
        telemetry.lux = Double.POSITIVE_INFINITY;
        telemetry.smokePpm = 27.0;
        telemetry.seq = 1134L;
        telemetry.source = "stm32";
        telemetry.safety = "ok";

        Assessment assessment = new Assessment("state", 0.1234, 0.9612, 0.2,
                Action.NOOP, Collections.emptyList());

        TelemetryRecord record = TelemetryRecord.from(telemetry, assessment, 1_700_000_000_000L);
        assertEquals(1134L, record.getSeq());
        assertEquals(23.16, record.getTempC());
        assertNull(record.getHumidityPct());
        assertNull(record.getLightLux());
        assertEquals(27, record.getSmokePct());
        assertEquals("NOOP", record.getDecisionAction());
        assertEquals(0.961, record.getDecisionConfidence());
        assertEquals(0.123, record.getDegradeRisk());

        PreparedStatement ps = mock(PreparedStatement.class);
        TelemetryPersistenceService.bind(ps, record);
        verify(ps).setLong(1, 1134L);
        verify(ps).setNull(3, Types.DECIMAL);
        verify(ps).setNull(4, Types.INTEGER);
        verify(ps).setInt(5, 27);
        verify(ps).setLong(14, 1_700_000_000_000L);
    }

    @Test
    void boundedQueueDropsWithoutBlockingWhenFull() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        RdsSchemaManager schema = mock(RdsSchemaManager.class);
        AuditProperties props = new AuditProperties();
        props.setQueueCapacity(10);
        TelemetryPersistenceService service = new TelemetryPersistenceService(jdbc, schema, props);

        Telemetry sample = Telemetry.of(22.0, 40.0, 35.0, 26.0, 0.0, 1_000L);
        for (int i = 0; i < 10; i++) {
            assertTrue(service.enqueue(sample, null));
        }
        assertFalse(service.enqueue(sample, null));
        assertEquals(1L, service.getDroppedCount());
    }

    @Test
    void flushBatchDegradesOnDatabaseFailureAndRecoversOnSuccess() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        RdsSchemaManager schema = mock(RdsSchemaManager.class);
        when(schema.ensureInitialized()).thenReturn(true);
        AuditProperties props = new AuditProperties();
        TelemetryPersistenceService service = new TelemetryPersistenceService(jdbc, schema, props);

        TelemetryRecord record = TelemetryRecord.from(
                Telemetry.of(22.0, 40.0, 35.0, 26.0, 0.0, 1_000L), null, 1_000L);

        when(jdbc.batchUpdate(anyString(), any(BatchPreparedStatementSetter.class)))
                .thenThrow(new DataAccessResourceFailureException("MySQL down"));
        service.flushBatch(Collections.singletonList(record));
        assertEquals(1L, service.getDroppedCount());
        assertEquals(0L, service.getWrittenCount());
        verify(schema).markHealthy(false);

        when(jdbc.batchUpdate(anyString(), any(BatchPreparedStatementSetter.class)))
                .thenReturn(new int[]{1});
        service.flushBatch(Collections.singletonList(record));
        assertEquals(1L, service.getWrittenCount());
        verify(schema).markHealthy(true);
    }
}
