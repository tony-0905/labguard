package com.labguard.edge.persistence;

import com.labguard.edge.audit.AuditProperties;
import com.labguard.edge.command.CommandRecord;
import com.labguard.edge.command.CommandState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 命令记录异步持久化服务（{@code labguard_command}）：仅在 {@code labguard.rds.enabled=true} 时生效。
 *
 * <p>使用 {@code INSERT ... ON DUPLICATE KEY UPDATE} 追踪同一命令 ID 从 PUBLISHED 到 APPLIED/REJECTED/TIMEOUT 的全生命周期；
 * 写入走独立有界队列，数据库故障时只降级计数，不阻塞命令下发和 ACK 回调线程。
 */
@Service
@ConditionalOnProperty(prefix = "labguard.rds", name = "enabled", havingValue = "true")
public class CommandPersistenceService {

    private static final Logger log = LoggerFactory.getLogger(CommandPersistenceService.class);
    private static final long WARN_INTERVAL_MILLIS = 10_000L;
    private static final String UPSERT_SQL = "INSERT INTO labguard_command ("
            + "id, op, window_pct, fan_pct, light_pct, state, source, reason, "
            + "ack_status, ack_source, error, created_at, updated_at"
            + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON DUPLICATE KEY UPDATE "
            + "state = VALUES(state), "
            + "ack_status = COALESCE(VALUES(ack_status), ack_status), "
            + "ack_source = COALESCE(VALUES(ack_source), ack_source), "
            + "error = COALESCE(VALUES(error), error), "
            + "updated_at = GREATEST(updated_at, VALUES(updated_at))";

    private final JdbcTemplate jdbc;
    private final RdsSchemaManager schemaManager;
    private final BlockingQueue<CommandRecord> queue;

    private final AtomicLong writtenCount = new AtomicLong();
    private final AtomicLong droppedCount = new AtomicLong();
    private volatile long lastWarnMillis;
    private volatile boolean running;
    private Thread worker;

    public CommandPersistenceService(JdbcTemplate jdbc, RdsSchemaManager schemaManager,
                                     AuditProperties properties) {
        this.jdbc = jdbc;
        this.schemaManager = schemaManager;
        this.queue = new ArrayBlockingQueue<>(Math.max(50, properties.getQueueCapacity()));
    }

    @PostConstruct
    public void start() {
        running = true;
        worker = new Thread(this::runLoop, "labguard-command-writer");
        worker.setDaemon(true);
        worker.start();
    }

    /** 拷贝快照后非阻塞入队，避免后续对象修改与后台写库并发竞争。 */
    public boolean saveAsync(CommandRecord record) {
        if (record == null || record.getId() == null) {
            return false;
        }
        CommandRecord snapshot = copyOf(record);
        if (!queue.offer(snapshot)) {
            long dropped = droppedCount.incrementAndGet();
            warnThrottled("命令落库队列已满，累计丢弃=" + dropped);
            return false;
        }
        return true;
    }

    private void runLoop() {
        while (running || !queue.isEmpty()) {
            try {
                CommandRecord record = queue.poll(500L, TimeUnit.MILLISECONDS);
                if (record != null) {
                    upsert(record);
                }
            } catch (InterruptedException e) {
                if (!running) {
                    break;
                }
            } catch (Exception e) {
                warnThrottled("命令异步落库线程异常：" + e.getMessage());
            }
        }
    }

    void upsert(CommandRecord r) {
        if (!schemaManager.ensureInitialized()) {
            long dropped = droppedCount.incrementAndGet();
            warnThrottled("RDS 未就绪，跳过命令落库（累计丢弃=" + dropped + "）");
            return;
        }
        try {
            jdbc.update(UPSERT_SQL,
                    truncate(r.getId(), 40),
                    truncate(r.getOp(), 8),
                    r.getWindowPct(),
                    r.getFanPct(),
                    r.getLightPct(),
                    r.getState() == null ? CommandState.PENDING.name() : r.getState().name(),
                    truncate(r.getSource(), 16),
                    truncate(r.getReason(), 255),
                    truncate(r.getAckStatus(), 16),
                    truncate(r.getAckSource(), 32),
                    truncate(r.getError(), 255),
                    r.getCreatedAt(),
                    r.getUpdatedAt());
            writtenCount.incrementAndGet();
            schemaManager.markHealthy(true);
        } catch (Exception e) {
            schemaManager.markHealthy(false);
            long dropped = droppedCount.incrementAndGet();
            warnThrottled("命令落库失败（累计丢弃=" + dropped + "）：" + e.getMessage());
        }
    }

    /** 非阻断读取最近命令，用于服务重启后预热内存环形缓存。 */
    public List<CommandRecord> findRecentQuietly(int limit) {
        if (limit <= 0 || !schemaManager.ensureInitialized()) {
            return Collections.emptyList();
        }
        try {
            List<CommandRecord> list = jdbc.query(
                    "SELECT id, op, window_pct, fan_pct, light_pct, state, source, reason, "
                            + "ack_status, ack_source, error, created_at, updated_at "
                            + "FROM labguard_command ORDER BY created_at DESC LIMIT ?",
                    (rs, rowNum) -> mapRow(rs),
                    Math.min(limit, 200));
            schemaManager.markHealthy(true);
            return list;
        } catch (Exception e) {
            schemaManager.markHealthy(false);
            warnThrottled("预热最近命令失败（已降级）：" + e.getMessage());
            return Collections.emptyList();
        }
    }

    static CommandRecord mapRow(ResultSet rs) throws SQLException {
        CommandRecord record = new CommandRecord();
        record.setId(rs.getString("id"));
        record.setOp(rs.getString("op"));
        record.setWindowPct(nullableInt(rs, "window_pct"));
        record.setFanPct(nullableInt(rs, "fan_pct"));
        record.setLightPct(nullableInt(rs, "light_pct"));
        String stateText = rs.getString("state");
        if (stateText != null) {
            try {
                record.setState(CommandState.valueOf(stateText));
            } catch (IllegalArgumentException ignored) {
                record.setState(CommandState.PENDING);
            }
        }
        record.setSource(rs.getString("source"));
        record.setReason(rs.getString("reason"));
        record.setAckStatus(rs.getString("ack_status"));
        record.setAckSource(rs.getString("ack_source"));
        record.setError(rs.getString("error"));
        record.setCreatedAt(rs.getLong("created_at"));
        record.setUpdatedAt(rs.getLong("updated_at"));
        return record;
    }

    private static Integer nullableInt(ResultSet rs, String col) throws SQLException {
        int val = rs.getInt(col);
        return rs.wasNull() ? null : val;
    }

    public static CommandRecord copyOf(CommandRecord src) {
        CommandRecord dst = new CommandRecord();
        dst.setId(src.getId());
        dst.setOp(src.getOp());
        dst.setWindowPct(src.getWindowPct());
        dst.setFanPct(src.getFanPct());
        dst.setLightPct(src.getLightPct());
        dst.setState(src.getState());
        dst.setSource(src.getSource());
        dst.setReason(src.getReason());
        dst.setCreatedAt(src.getCreatedAt());
        dst.setUpdatedAt(src.getUpdatedAt());
        dst.setAckStatus(src.getAckStatus());
        dst.setAckSource(src.getAckSource());
        dst.setError(src.getError());
        return dst;
    }

    private static String truncate(String text, int maxLen) {
        if (text == null) {
            return null;
        }
        return text.length() <= maxLen ? text : text.substring(0, maxLen);
    }

    private void warnThrottled(String message) {
        long now = System.currentTimeMillis();
        if (now - lastWarnMillis >= WARN_INTERVAL_MILLIS) {
            lastWarnMillis = now;
            log.warn(message);
        }
    }

    public long getWrittenCount() {
        return writtenCount.get();
    }

    public long getDroppedCount() {
        return droppedCount.get();
    }

    @PreDestroy
    public void stop() {
        running = false;
        if (worker != null) {
            worker.interrupt();
            try {
                worker.join(2000L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
