-- LabGuard 持久化表结构（兼容本地 192.168.100.101:3307 Docker MySQL 8 与华为云 RDS for MySQL 8.0）
-- RdsSchemaManager 启动及恢复时也会执行同样的 CREATE TABLE IF NOT EXISTS，这里保留给 DBA 预建表/审阅。

CREATE TABLE IF NOT EXISTS labguard_telemetry (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    seq BIGINT,
    temp_c DECIMAL(5,2),
    humidity_pct DECIMAL(5,2),
    light_lux INT,
    smoke_pct INT,
    window_pct INT,
    fan_pct INT,
    light_pct INT,
    safety VARCHAR(16),
    source VARCHAR(16),
    decision_action VARCHAR(16),
    decision_confidence DECIMAL(4,3),
    degrade_risk DECIMAL(4,3),
    received_at BIGINT NOT NULL,
    INDEX idx_telemetry_ts (received_at),
    INDEX idx_telemetry_seq (seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS labguard_command (
    id VARCHAR(40) PRIMARY KEY,
    op VARCHAR(8) NOT NULL,
    window_pct INT,
    fan_pct INT,
    light_pct INT,
    state VARCHAR(16) NOT NULL,
    source VARCHAR(16),
    reason VARCHAR(255),
    ack_status VARCHAR(16),
    ack_source VARCHAR(32),
    error VARCHAR(255),
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    INDEX idx_command_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS labguard_audit (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    event_type VARCHAR(64) NOT NULL,
    device_id VARCHAR(64),
    module VARCHAR(64),
    payload TEXT,
    created_at BIGINT NOT NULL,
    INDEX idx_labguard_audit_created (created_at),
    INDEX idx_labguard_audit_type_created (event_type, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
