package com.labguard.edge.audit;

import com.labguard.edge.persistence.RdsSchemaManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * RDS（MySQL）异步审计服务：共享 HikariCP 连接池与有界异步队列，同时把每条事件交给归档服务。
 *
 * <p>{@link #record(AuditEvent)} 完全非阻塞，确保数据库或 OBS 抖动时绝不卡死 Paho MQTT 回调线程
 * 与 HTTP 控制线程；队列满或数据库故障时降级计数并限频打印日志。
 */
@Component
@ConditionalOnProperty(prefix = "labguard.rds", name = "enabled", havingValue = "true")
public class JdbcAuditService implements AuditService {

    private static final Logger log = LoggerFactory.getLogger(JdbcAuditService.class);
    private static final long WARN_INTERVAL_MILLIS = 10_000L;

    private final JdbcTemplate jdbc;
    private final RdsSchemaManager schemaManager;
    private final ArchiveService archive;
    private final BlockingQueue<AuditEvent> queue;

    private final AtomicLong writtenCount = new AtomicLong();
    private final AtomicLong droppedCount = new AtomicLong();
    private volatile long lastWarnMillis;
    private volatile boolean running;
    private Thread worker;

    public JdbcAuditService(JdbcTemplate jdbc, RdsSchemaManager schemaManager,
                            ArchiveService archive, AuditProperties properties) {
        this.jdbc = jdbc;
        this.schemaManager = schemaManager;
        this.archive = archive;
        this.queue = new ArrayBlockingQueue<>(Math.max(50, properties.getQueueCapacity()));
    }

    @PostConstruct
    public void start() {
        running = true;
        worker = new Thread(this::runLoop, "labguard-audit-writer");
        worker.setDaemon(true);
        worker.start();
    }

    @Override
    public void record(AuditEvent event) {
        if (event == null) {
            return;
        }
        if (!queue.offer(event)) {
            long dropped = droppedCount.incrementAndGet();
            warnThrottled("审计写入队列已满，累计丢弃=" + dropped);
        }
    }

    private void runLoop() {
        while (running || !queue.isEmpty()) {
            try {
                AuditEvent event = queue.poll(500L, TimeUnit.MILLISECONDS);
                if (event != null) {
                    writeOne(event);
                }
            } catch (InterruptedException e) {
                if (!running) {
                    break;
                }
            } catch (Exception e) {
                warnThrottled("审计异步写入线程异常：" + e.getMessage());
            }
        }
    }

    void writeOne(AuditEvent event) {
        // 先归档（本地 JSONL / OBS），保证即使 RDS 宕机也不丢冷数据
        if (archive != null) {
            try {
                archive.archive(event);
            } catch (Exception e) {
                warnThrottled("审计归档失败：" + e.getMessage());
            }
        }
        if (!schemaManager.ensureInitialized()) {
            long dropped = droppedCount.incrementAndGet();
            warnThrottled("RDS 未就绪，跳过审计入库（累计丢弃=" + dropped + "）");
            return;
        }
        try {
            jdbc.update("INSERT INTO " + schemaManager.getAuditTable()
                            + " (event_type, device_id, module, payload, created_at) VALUES (?, ?, ?, ?, ?)",
                    event.getEventType(), event.getDeviceId(), event.getModule(),
                    event.getPayload(), event.getCreatedAt());
            writtenCount.incrementAndGet();
            schemaManager.markHealthy(true);
        } catch (Exception e) {
            schemaManager.markHealthy(false);
            long dropped = droppedCount.incrementAndGet();
            warnThrottled("RDS 审计写入失败（累计丢弃=" + dropped + "）：" + e.getMessage());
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
