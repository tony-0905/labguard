package com.labguard.edge.persistence;

import com.labguard.edge.audit.AuditProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 定时保留清理任务：每日凌晨按保留天数清理过期遥测、审计与命令记录，
 * 冷数据由 OBS / 本地归档长期留存。
 */
@Component
@ConditionalOnProperty(prefix = "labguard.rds", name = "enabled", havingValue = "true")
public class RetentionCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(RetentionCleanupJob.class);

    private final JdbcTemplate jdbc;
    private final RdsSchemaManager schemaManager;
    private final AuditProperties properties;

    public RetentionCleanupJob(JdbcTemplate jdbc, RdsSchemaManager schemaManager, AuditProperties properties) {
        this.jdbc = jdbc;
        this.schemaManager = schemaManager;
        this.properties = properties;
    }

    @Scheduled(cron = "${labguard.rds.cleanup-cron:0 0 3 * * *}")
    public void cleanup() {
        if (!schemaManager.ensureInitialized()) {
            return;
        }
        long now = System.currentTimeMillis();
        try {
            long telemetryCutoff = now - Duration.ofDays(Math.max(1, properties.getTelemetryRetentionDays())).toMillis();
            long auditCutoff = now - Duration.ofDays(Math.max(1, properties.getAuditRetentionDays())).toMillis();
            long commandCutoff = now - Duration.ofDays(Math.max(1, properties.getCommandRetentionDays())).toMillis();

            int tDeleted = jdbc.update("DELETE FROM labguard_telemetry WHERE received_at < ?", telemetryCutoff);
            int aDeleted = jdbc.update("DELETE FROM " + schemaManager.getAuditTable() + " WHERE created_at < ?", auditCutoff);
            int cDeleted = jdbc.update("DELETE FROM labguard_command WHERE created_at < ?", commandCutoff);
            if (tDeleted > 0 || aDeleted > 0 || cDeleted > 0) {
                log.info("RDS 保留策略清理完成：telemetry={} audit={} command={}", tDeleted, aDeleted, cDeleted);
            }
        } catch (Exception e) {
            log.warn("RDS 保留策略清理失败（已忽略）：{}", e.getMessage());
        }
    }
}
