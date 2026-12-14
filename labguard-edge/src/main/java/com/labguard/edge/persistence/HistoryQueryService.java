package com.labguard.edge.persistence;

import com.labguard.edge.command.CommandRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 历史数据查询服务：覆盖遥测历史（支持大时间窗按桶均匀抽样）、审计事件历史和命令历史。
 *
 * <p>当 {@code labguard.rds.enabled=false} 或数据库不可达时，抛出 {@link RdsUnavailableException}，
 * 由 Controller 层统一返回 HTTP 503 与明确错误码。
 */
@Service
public class HistoryQueryService {

    private static final Logger log = LoggerFactory.getLogger(HistoryQueryService.class);
    private static final int MAX_TELEMETRY_LIMIT = 2000;
    private static final int MAX_LIST_LIMIT = 500;
    private static final long DEFAULT_WINDOW_MILLIS = 3_600_000L;

    private final JdbcTemplate jdbc;
    private final RdsSchemaManager schemaManager;

    @Autowired
    public HistoryQueryService(ObjectProvider<JdbcTemplate> jdbcProvider,
                               ObjectProvider<RdsSchemaManager> schemaProvider) {
        this(jdbcProvider.getIfAvailable(), schemaProvider.getIfAvailable());
    }

    HistoryQueryService(JdbcTemplate jdbc, RdsSchemaManager schemaManager) {
        this.jdbc = jdbc;
        this.schemaManager = schemaManager;
    }

    /** 查询指定时间范围内的遥测历史，按时间倒序返回；行数超过 limit 时自动分桶抽样保留全时段趋势。 */
    public Map<String, Object> queryTelemetry(Long fromParam, Long toParam, int limitParam) {
        requireReady();
        long now = System.currentTimeMillis();
        long to = toParam != null && toParam > 0 ? toParam : now;
        long from = fromParam != null && fromParam > 0 ? fromParam : (to - DEFAULT_WINDOW_MILLIS);
        if (from > to) {
            long tmp = from;
            from = to;
            to = tmp;
        }
        int limit = clamp(limitParam, 1, MAX_TELEMETRY_LIMIT);

        try {
            long[] stats = jdbc.queryForObject(
                    "SELECT COUNT(*), MIN(received_at), MAX(received_at) "
                            + "FROM labguard_telemetry WHERE received_at BETWEEN ? AND ?",
                    (rs, rowNum) -> new long[]{
                            rs.getLong(1),
                            rs.getObject(2) == null ? 0L : rs.getLong(2),
                            rs.getObject(3) == null ? 0L : rs.getLong(3)
                    },
                    from, to);
            long total = stats == null ? 0L : stats[0];
            long minTs = stats == null ? from : stats[1];
            long maxTs = stats == null ? to : stats[2];

            List<TelemetryRecord> items;
            boolean sampled = false;
            if (total <= limit || maxTs <= minTs) {
                items = jdbc.query(
                        "SELECT id, seq, temp_c, humidity_pct, light_lux, smoke_pct, "
                                + "window_pct, fan_pct, light_pct, safety, source, "
                                + "decision_action, decision_confidence, degrade_risk, received_at "
                                + "FROM labguard_telemetry WHERE received_at BETWEEN ? AND ? "
                                + "ORDER BY received_at DESC LIMIT ?",
                        (rs, rowNum) -> mapTelemetry(rs),
                        from, to, limit);
            } else {
                sampled = true;
                long bucketMs = Math.max(1L, (maxTs - minTs) / limit);
                items = jdbc.query(
                        "SELECT t.id, t.seq, t.temp_c, t.humidity_pct, t.light_lux, t.smoke_pct, "
                                + "t.window_pct, t.fan_pct, t.light_pct, t.safety, t.source, "
                                + "t.decision_action, t.decision_confidence, t.degrade_risk, t.received_at "
                                + "FROM labguard_telemetry t "
                                + "INNER JOIN ("
                                + "  SELECT MAX(id) AS id FROM labguard_telemetry "
                                + "  WHERE received_at BETWEEN ? AND ? "
                                + "  GROUP BY FLOOR((received_at - ?) / ?)"
                                + ") s ON t.id = s.id "
                                + "ORDER BY t.received_at DESC LIMIT ?",
                        (rs, rowNum) -> mapTelemetry(rs),
                        from, to, minTs, bucketMs, limit);
            }
            schemaManager.markHealthy(true);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("from", from);
            result.put("to", to);
            result.put("limit", limit);
            result.put("total", total);
            result.put("sampled", sampled);
            result.put("items", items);
            return result;
        } catch (Exception e) {
            schemaManager.markHealthy(false);
            log.warn("查询遥测历史失败：{}", e.getMessage());
            throw new RdsUnavailableException("RDS_QUERY_FAILED", "遥测历史查询失败：" + e.getMessage());
        }
    }

    /** 查询审计与设备事件历史，支持按 event_type 过滤和默认排除稳态 NOOP 评估记录。 */
    public Map<String, Object> queryEvents(Long fromParam, Long toParam, String type,
                                           boolean excludeNoop, int limitParam) {
        requireReady();
        long now = System.currentTimeMillis();
        long to = toParam != null && toParam > 0 ? toParam : now;
        long from = fromParam != null && fromParam > 0 ? fromParam : (to - 24L * DEFAULT_WINDOW_MILLIS);
        if (from > to) {
            long tmp = from;
            from = to;
            to = tmp;
        }
        int limit = clamp(limitParam, 1, MAX_LIST_LIMIT);

        StringBuilder where = new StringBuilder(" WHERE created_at BETWEEN ? AND ?");
        List<Object> args = new ArrayList<>();
        args.add(from);
        args.add(to);
        if (type != null && !type.trim().isEmpty() && !"all".equalsIgnoreCase(type.trim())) {
            where.append(" AND event_type = ?");
            args.add(type.trim());
        }
        if (excludeNoop) {
            where.append(" AND NOT (event_type = 'assessment' AND payload LIKE '%\"action\":\"NOOP\"%' "
                    + "AND payload NOT LIKE '%\"triggered\":true%')");
        }
        args.add(limit);

        String table = schemaManager.getAuditTable();
        try {
            List<Map<String, Object>> items = jdbc.query(
                    "SELECT id, event_type, device_id, module, payload, created_at FROM "
                            + table + where + " ORDER BY created_at DESC, id DESC LIMIT ?",
                    (rs, rowNum) -> mapAuditRow(rs),
                    args.toArray());
            schemaManager.markHealthy(true);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("from", from);
            result.put("to", to);
            result.put("limit", limit);
            result.put("items", items);
            return result;
        } catch (Exception e) {
            schemaManager.markHealthy(false);
            log.warn("查询审计事件失败：{}", e.getMessage());
            throw new RdsUnavailableException("RDS_QUERY_FAILED", "审计事件查询失败：" + e.getMessage());
        }
    }

    /** 查询持久化的命令历史，按创建时间倒序。 */
    public Map<String, Object> queryCommands(Long fromParam, Long toParam, int limitParam) {
        requireReady();
        long now = System.currentTimeMillis();
        long to = toParam != null && toParam > 0 ? toParam : now;
        long from = fromParam != null && fromParam > 0 ? fromParam : (to - 7L * 24L * DEFAULT_WINDOW_MILLIS);
        if (from > to) {
            long tmp = from;
            from = to;
            to = tmp;
        }
        int limit = clamp(limitParam, 1, MAX_LIST_LIMIT);

        try {
            List<CommandRecord> items = jdbc.query(
                    "SELECT id, op, window_pct, fan_pct, light_pct, state, source, reason, "
                            + "ack_status, ack_source, error, created_at, updated_at "
                            + "FROM labguard_command WHERE created_at BETWEEN ? AND ? "
                            + "ORDER BY created_at DESC LIMIT ?",
                    (rs, rowNum) -> CommandPersistenceService.mapRow(rs),
                    from, to, limit);
            schemaManager.markHealthy(true);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("from", from);
            result.put("to", to);
            result.put("limit", limit);
            result.put("items", items);
            return result;
        } catch (Exception e) {
            schemaManager.markHealthy(false);
            log.warn("查询命令历史失败：{}", e.getMessage());
            throw new RdsUnavailableException("RDS_QUERY_FAILED", "命令历史查询失败：" + e.getMessage());
        }
    }

    private void requireReady() {
        if (jdbc == null || schemaManager == null) {
            throw new RdsUnavailableException("RDS_DISABLED",
                    "数据库持久化未启用（请设置 labguard.rds.enabled=true 后查看历史记录）");
        }
        if (!schemaManager.ensureInitialized()) {
            throw new RdsUnavailableException("RDS_UNAVAILABLE",
                    "数据库连接暂不可用（请检查 MySQL/RDS 实例是否可达）");
        }
    }

    private static TelemetryRecord mapTelemetry(ResultSet rs) throws SQLException {
        TelemetryRecord r = new TelemetryRecord();
        r.setId(rs.getLong("id"));
        long seqVal = rs.getLong("seq");
        r.setSeq(rs.wasNull() ? null : seqVal);
        r.setTempC(nullableDouble(rs, "temp_c"));
        r.setHumidityPct(nullableDouble(rs, "humidity_pct"));
        r.setLightLux(nullableInt(rs, "light_lux"));
        r.setSmokePct(nullableInt(rs, "smoke_pct"));
        r.setWindowPct(nullableInt(rs, "window_pct"));
        r.setFanPct(nullableInt(rs, "fan_pct"));
        r.setLightPct(nullableInt(rs, "light_pct"));
        r.setSafety(rs.getString("safety"));
        r.setSource(rs.getString("source"));
        r.setDecisionAction(rs.getString("decision_action"));
        r.setDecisionConfidence(nullableDouble(rs, "decision_confidence"));
        r.setDegradeRisk(nullableDouble(rs, "degrade_risk"));
        r.setReceivedAt(rs.getLong("received_at"));
        return r;
    }

    private static Map<String, Object> mapAuditRow(ResultSet rs) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getLong("id"));
        row.put("eventType", rs.getString("event_type"));
        row.put("deviceId", rs.getString("device_id"));
        row.put("module", rs.getString("module"));
        row.put("payload", rs.getString("payload"));
        row.put("createdAt", rs.getLong("created_at"));
        return row;
    }

    private static Double nullableDouble(ResultSet rs, String col) throws SQLException {
        double v = rs.getDouble(col);
        return rs.wasNull() ? null : v;
    }

    private static Integer nullableInt(ResultSet rs, String col) throws SQLException {
        int v = rs.getInt(col);
        return rs.wasNull() ? null : v;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
