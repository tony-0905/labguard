package com.labguard.edge.persistence;

import com.labguard.edge.audit.AuditProperties;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * RDS（MySQL）共享连接池配置：仅在 {@code labguard.rds.enabled=true} 时生效。
 *
 * <p>使用 HikariCP 连接池取代无池化的 {@code DriverManagerDataSource}，
 * 并将 {@code initializationFailTimeout} 设为 -1，确保数据库暂时不可达时不阻断边缘进程启动。
 */
@Configuration
@ConditionalOnProperty(prefix = "labguard.rds", name = "enabled", havingValue = "true")
public class LabGuardRdsConfig {

    /** 创建共享 HikariCP 数据源，供遥测、命令、审计和历史查询复用。 */
    @Bean(destroyMethod = "close")
    public HikariDataSource labguardDataSource(AuditProperties properties) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("labguard-rds-pool");
        config.setJdbcUrl(properties.getUrl());
        config.setUsername(properties.getUsername());
        config.setPassword(properties.getPassword());
        config.setMaximumPoolSize(Math.max(2, properties.getPoolMaxSize()));
        config.setMinimumIdle(1);
        config.setConnectionTimeout(Math.max(500, properties.getConnectionTimeoutMillis()));
        // 允许数据库尚未启动时先完成容器初始化，后续写入或查询时再懒重连建表
        config.setInitializationFailTimeout(-1);
        config.setConnectionTestQuery("SELECT 1");
        return new HikariDataSource(config);
    }

    /** 共享 JdbcTemplate。 */
    @Bean
    public JdbcTemplate labguardJdbcTemplate(DataSource labguardDataSource) {
        return new JdbcTemplate(labguardDataSource);
    }
}
