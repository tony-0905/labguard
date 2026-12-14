package com.labguard.edge.audit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * RDS 关闭时的审计实现：不连接数据库，但仍通过异步有界队列把事件交给 {@link ArchiveService}，
 * 保证本地 {@code data/archive} JSONL 归档持续可用且不阻塞 MQTT 主链路。
 */
@Component
@ConditionalOnProperty(prefix = "labguard.rds", name = "enabled", havingValue = "false", matchIfMissing = true)
public class NoopAuditService implements AuditService {

    private static final Logger log = LoggerFactory.getLogger(NoopAuditService.class);

    private final ArchiveService archive;
    private final boolean archiveEnabled;
    private final BlockingQueue<AuditEvent> queue = new ArrayBlockingQueue<>(1000);
    private volatile boolean running;
    private Thread worker;

    public NoopAuditService() {
        this((ArchiveService) null, false);
    }

    @Autowired
    public NoopAuditService(ObjectProvider<ArchiveService> archiveProvider,
                            @Value("${labguard.obs.archive-when-rds-disabled:true}") boolean archiveEnabled) {
        this(archiveProvider.getIfAvailable(), archiveEnabled);
    }

    NoopAuditService(ArchiveService archive, boolean archiveEnabled) {
        this.archive = archive;
        this.archiveEnabled = archiveEnabled;
    }

    @PostConstruct
    public void start() {
        if (archive == null || !archiveEnabled) {
            return;
        }
        running = true;
        worker = new Thread(this::runLoop, "labguard-local-archive-writer");
        worker.setDaemon(true);
        worker.start();
    }

    @Override
    public void record(AuditEvent event) {
        if (event == null) {
            return;
        }
        log.debug("RDS 审计未启用，仅走本地归档：{} {}", event.getEventType(), event.getModule());
        if (archive == null || !archiveEnabled) {
            return;
        }
        if (worker != null && running) {
            if (!queue.offer(event)) {
                log.warn("本地归档队列已满，丢弃事件：{}", event.getEventType());
            }
        } else {
            archiveQuietly(event);
        }
    }

    private void runLoop() {
        while (running || !queue.isEmpty()) {
            try {
                AuditEvent event = queue.poll(500L, TimeUnit.MILLISECONDS);
                if (event != null) {
                    archiveQuietly(event);
                }
            } catch (InterruptedException e) {
                if (!running) {
                    break;
                }
            }
        }
    }

    private void archiveQuietly(AuditEvent event) {
        try {
            archive.archive(event);
        } catch (Exception e) {
            log.warn("本地归档写入失败：{}", e.getMessage());
        }
    }

    @PreDestroy
    public void stop() {
        running = false;
        if (worker != null) {
            worker.interrupt();
            try {
                worker.join(1500L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
