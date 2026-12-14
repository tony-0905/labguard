package com.labguard.edge.audit;

import com.labguard.edge.persistence.RdsSchemaManager;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AuditDegradationTest {

    @Test
    void noopAuditStillArchivesLocallyWhenRdsDisabled() {
        ArchiveService archive = mock(ArchiveService.class);
        NoopAuditService noop = new NoopAuditService(archive, true);
        AuditEvent event = new AuditEvent("device_event", "stm32", "smoke_alarm", "{}", 1_000L);

        noop.record(event);

        verify(archive).archive(event);
    }

    @Test
    void jdbcAuditStillArchivesWhenDatabaseFails() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        RdsSchemaManager schema = mock(RdsSchemaManager.class);
        ArchiveService archive = mock(ArchiveService.class);
        when(schema.ensureInitialized()).thenReturn(true);
        when(schema.getAuditTable()).thenReturn("labguard_audit");
        when(jdbc.update(anyString(), any(), any(), any(), any(), any()))
                .thenThrow(new DataAccessResourceFailureException("MySQL stopped"));

        JdbcAuditService service = new JdbcAuditService(jdbc, schema, archive, new AuditProperties());
        AuditEvent event = new AuditEvent("command", null, "set", "{}", 2_000L);
        service.writeOne(event);

        verify(archive).archive(event);
        verify(schema).markHealthy(false);
        assertEquals(1L, service.getDroppedCount());
        assertEquals(0L, service.getWrittenCount());
    }
}
