package com.labguard.edge.persistence;

import com.labguard.edge.assess.Assessment;
import com.labguard.edge.audit.AuditProperties;
import com.labguard.edge.domain.Telemetry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 遥测异步批量持久化服务：仅在 {@code labguard.rds.enabled=true} 时启用。
 *
 * <p>设计约束：
 * <ul>
 *   <li>入队完全非阻塞（有界队列，默认 1000），绝不回压 MQTT 回调或决策主链路；</li>
 *   <li>单守护线程按“满 20 条或间隔 1 秒”批量写入 {@code labguard_telemetry}；</li>
 *   <li>队列满或 MySQL 不可用时丢弃并原子计数，限频打印 WARN 日志，DB 恢复后自动续写。</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(prefix = "labguard.rds", name = "enabled", havingValue = "true")
public class TelemetryPersistenceService {

    private static final Logger log = LoggerFactory.getLogger(TelemetryPersistenceService.class);
    private static final long WARN_INTERVAL_MILLIS = 10_000L;
    private static final String INSERT_SQL = "INSERT INTO labguard_telemetry ("
            + "seq, temp_c, humidity_pct, light_lux, smoke_pct, "
            + "window_pct, fan_pct, light_pct, safety, source, "
            + "decision_action, decision_confidence, degrade_risk, received_at"
            + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private final JdbcTemplate jdbc;
    private final RdsSchemaManager schemaManager;
    private final int batchSize;
    private final long flushIntervalMillis;
    private final BlockingQueue<TelemetryRecord> queue;

    private final AtomicLong writtenCount = new AtomicLong();
    private final AtomicLong droppedCount = new AtomicLong();
    private volatile long lastWarnMillis;
    private volatile boolean running;
    private Thread worker;

    public TelemetryPersistenceService(JdbcTemplate jdbc, RdsSchemaManager schemaManager,
                                       AuditProperties properties) {
        this.jdbc = jdbc;
        this.schemaManager = schemaManager;
        this.batchSize = Math.max(1, properties.getBatchSize());
        this.flushIntervalMillis = Math.max(100L, properties.getFlushIntervalMillis());
        this.queue = new ArrayBlockingQueue<>(Math.max(10, properties.getQueueCapacity()));
    }

    @PostConstruct
    public void start() {
        running = true;
        worker = new Thread(this::runLoop, "labguard-telemetry-writer");
        worker.setDaemon(true);
        worker.start();
    }

    /** 非阻塞入队；队列满时丢弃并计数，绝不阻塞调用线程。 */
    public boolean enqueue(Telemetry telemetry, Assessment assessment) {
        if (telemetry == null) {
            return false;
        }
        long ts = telemetry.timestampMillis > 0 ? telemetry.timestampMillis : System.currentTimeMillis();
        TelemetryRecord record = TelemetryRecord.from(telemetry, assessment, ts);
        if (!queue.offer(record)) {
            long dropped = droppedCount.incrementAndGet();
            warnThrottled("遥测落库队列已满，已丢弃累计 " + dropped + " 条");
            return false;
        }
        return true;
    }

    private void runLoop() {
        List<TelemetryRecord> batch = new ArrayList<>(batchSize);
        long batchStartMillis = 0L;
        while (running || !queue.isEmpty()) {
            try {
                long waitMs = batch.isEmpty()
                        ? flushIntervalMillis
                        : Math.max(50L, flushIntervalMillis - (System.currentTimeMillis() - batchStartMillis));
                TelemetryRecord item = queue.poll(waitMs, TimeUnit.MILLISECONDS);
                if (item != null) {
                    if (batch.isEmpty()) {
                        batchStartMillis = System.currentTimeMillis();
                    }
                    batch.add(item);
                    queue.drainTo(batch, batchSize - batch.size());
                }
                boolean due = !batch.isEmpty()
                        && (batch.size() >= batchSize
                        || !running
                        || System.currentTimeMillis() - batchStartMillis >= flushIntervalMillis);
                if (due) {
                    flushBatch(batch);
                    batch.clear();
                }
            } catch (InterruptedException e) {
                if (!running) {
                    break;
                }
            } catch (Exception e) {
                warnThrottled("遥测异步落库线程异常：" + e.getMessage());
            }
        }
        if (!batch.isEmpty()) {
            flushBatch(batch);
        }
    }

    /** 执行单次批量写入；数据库不可用时记录丢弃计数并降级。 */
    void flushBatch(List<TelemetryRecord> batch) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        if (!schemaManager.ensureInitialized()) {
            long dropped = droppedCount.addAndGet(batch.size());
            warnThrottled("RDS 尚未就绪，跳过遥测批次（size=" + batch.size() + "，累计丢弃=" + dropped + "）");
            return;
        }
        try {
            jdbc.batchUpdate(INSERT_SQL, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    bind(ps, batch.get(i));
                }

                @Override
                public int getBatchSize() {
                    return batch.size();
                }
            });
            writtenCount.addAndGet(batch.size());
            schemaManager.markHealthy(true);
        } catch (Exception e) {
            schemaManager.markHealthy(false);
            long dropped = droppedCount.addAndGet(batch.size());
            warnThrottled("遥测批量写入失败（累计丢弃=" + dropped + "）：" + e.getMessage());
        }
    }

    static void bind(PreparedStatement ps, TelemetryRecord r) throws SQLException {
        setLong(ps, 1, r.getSeq());
        setDecimal(ps, 2, r.getTempC());
        setDecimal(ps, 3, r.getHumidityPct());
        setInt(ps, 4, r.getLightLux());
        setInt(ps, 5, r.getSmokePct());
        setInt(ps, 6, r.getWindowPct());
        setInt(ps, 7, r.getFanPct());
        setInt(ps, 8, r.getLightPct());
        setString(ps, 9, r.getSafety());
        setString(ps, 10, r.getSource());
        setString(ps, 11, r.getDecisionAction());
        setDecimal(ps, 12, r.getDecisionConfidence());
        setDecimal(ps, 13, r.getDegradeRisk());
        ps.setLong(14, r.getReceivedAt());
    }

    private static void setLong(PreparedStatement ps, int idx, Long val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.BIGINT);
        } else {
            ps.setLong(idx, val);
        }
    }

    private static void setInt(PreparedStatement ps, int idx, Integer val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.INTEGER);
        } else {
            ps.setInt(idx, val);
        }
    }

    private static void setDecimal(PreparedStatement ps, int idx, Double val) throws SQLException {
        if (val == null || Double.isNaN(val) || Double.isInfinite(val)) {
            ps.setNull(idx, Types.DECIMAL);
        } else {
            ps.setBigDecimal(idx, BigDecimal.valueOf(val));
        }
    }

    private static void setString(PreparedStatement ps, int idx, String val) throws SQLException {
        if (val == null) {
            ps.setNull(idx, Types.VARCHAR);
        } else {
            ps.setString(idx, val);
        }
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

    public int getQueueSize() {
        return queue.size();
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
