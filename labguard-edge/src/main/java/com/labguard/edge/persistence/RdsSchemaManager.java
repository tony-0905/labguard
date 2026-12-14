package com.labguard.edge.persistence;

import com.labguard.edge.audit.AuditProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.util.regex.Pattern;

/**
 * RDS 表结构懒初始化与健康态管理。
 *
 * <p>启动时尝试建表，但异常只降级记日志、绝不抛出阻断启动；
 * 数据库恢复后在首次写入或查询时自动完成建表并恢复健康标记。
 */
@Component
@ConditionalOnProperty(prefix = "labguard.rds", name = "enabled", havingValue = "true")
public class RdsSchemaManager {

    private static final Logger log = LoggerFactory.getLogger(RdsSchemaManager.class);
    private static final Pattern TABLE_NAME = Pattern.compile("[A-Za-z0-9_]+");
    private static final long RETRY_COOLDOWN_MILLIS = 5_000L;

    private final JdbcTemplate jdbc;
    private final String auditTable;

    private volatile boolean initialized;
    private volatile boolean healthy;
    private volatile long lastAttemptMillis;

    public RdsSchemaManager(JdbcTemplate jdbc, AuditProperties properties) {
        String table = properties.getTable();
        if (table == null || !TABLE_NAME.matcher(table).matches()) {
            throw new IllegalArgumentException("非法的审计表名：" + table);
        }
        this.jdbc = jdbc;
        this.auditTable = table;
    }

    @PostConstruct
    public void initQuietly() {
        ensureInitialized();
    }

    /** 确保三张核心持久化表已就绪；数据库不可达时返回 false 并限频重试。 */
    public boolean ensureInitialized() {
        if (initialized) {
            return true;
        }
        synchronized (this) {
            if (initialized) {
                return true;
            }
            long now = System.currentTimeMillis();
            if (lastAttemptMillis > 0 && now - lastAttemptMillis < RETRY_COOLDOWN_MILLIS) {
                return false;
            }
            lastAttemptMillis = now;
            try {
                createTelemetryTable();
                createCommandTable();
                createAuditTable();
                initialized = true;
                healthy = true;
                log.info("RDS 持久化表已就绪：labguard_telemetry / labguard_command / {}", auditTable);
                return true;
            } catch (Exception e) {
                healthy = false;
                log.warn("RDS 初始化建表暂不可用（将自动降级并在恢复后重试）：{}", e.getMessage());
                return false;
            }
        }
    }

    private void createTelemetryTable() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS labguard_telemetry ("
                + "id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                + "seq BIGINT,"
                + "temp_c DECIMAL(5,2),"
                + "humidity_pct DECIMAL(5,2),"
                + "light_lux INT,"
                + "smoke_pct INT,"
                + "window_pct INT,"
                + "fan_pct INT,"
                + "light_pct INT,"
                + "safety VARCHAR(16),"
                + "source VARCHAR(16),"
                + "decision_action VARCHAR(16),"
                + "decision_confidence DECIMAL(4,3),"
                + "degrade_risk DECIMAL(4,3),"
                + "received_at BIGINT NOT NULL,"
                + "INDEX idx_telemetry_ts (received_at),"
                + "INDEX idx_telemetry_seq (seq)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
    }

    private void createCommandTable() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS labguard_command ("
                + "id VARCHAR(40) PRIMARY KEY,"
                + "op VARCHAR(8) NOT NULL,"
                + "window_pct INT,"
                + "fan_pct INT,"
                + "light_pct INT,"
                + "state VARCHAR(16) NOT NULL,"
                + "source VARCHAR(16),"
                + "reason VARCHAR(255),"
                + "ack_status VARCHAR(16),"
                + "ack_source VARCHAR(32),"
                + "error VARCHAR(255),"
                + "created_at BIGINT NOT NULL,"
                + "updated_at BIGINT NOT NULL,"
                + "INDEX idx_command_created (created_at)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
    }

    private void createAuditTable() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS " + auditTable + " ("
                + "id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                + "event_type VARCHAR(64) NOT NULL,"
                + "device_id VARCHAR(64),"
                + "module VARCHAR(64),"
                + "payload TEXT,"
                + "created_at BIGINT NOT NULL,"
                + "INDEX idx_" + auditTable + "_created (created_at),"
                + "INDEX idx_" + auditTable + "_type_created (event_type, created_at)"
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
    }

    public String getAuditTable() {
        return auditTable;
    }

    public boolean isHealthy() {
        return healthy;
    }

    public void markHealthy(boolean state) {
        this.healthy = state;
    }
}
