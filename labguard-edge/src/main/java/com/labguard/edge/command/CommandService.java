package com.labguard.edge.command;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.audit.AuditEvent;
import com.labguard.edge.audit.AuditService;
import com.labguard.edge.config.MqttProperties;
import com.labguard.edge.event.AckReceivedEvent;
import com.labguard.edge.persistence.CommandPersistenceService;
import com.labguard.edge.store.DistributedLock;
import com.labguard.edge.store.TaskStateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * 命令服务：按 ESP32 v1.1 契约下发控制指令，维护内存环形缓存 + Redis 任务状态 + RDS 异步持久化。
 *
 * <p>契约要点：
 * <ul>
 *   <li>{@code set} 必须同时带 {@code window_pct}/{@code fan_pct}/{@code light_pct}（0~100 整数）</li>
 *   <li>{@code stop} 抢占，可随时插入；{@code get} 不返回 ACK</li>
 *   <li>同一时间只允许一条 {@code set} 等待 ACK，超时或 ACK 后才允许下一条</li>
 *   <li>命令禁止 retain，整条 payload 控制在 512 字节以内</li>
 * </ul>
 *
 * <p>数据库关闭或不可用时，仍通过内存环形缓存支持 {@link #recent(int)} 实时列表查询，绝不阻断控制链路。
 */
@Service
public class CommandService {

    private static final Logger log = LoggerFactory.getLogger(CommandService.class);
    private static final String LAST_ACTUATOR_KEY = "labguard:command:last:actuators";
    private static final String INFLIGHT_KEY = "labguard:command:inflight";
    private static final int MAX_RECENT_CACHE = 50;

    private final CommandPublisher publisher;
    private final TaskStateStore taskStateStore;
    private final DistributedLock lock;
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final CommandProperties properties;
    private final MqttProperties mqttProperties;
    private final AuditService auditService;
    private final CommandPersistenceService commandPersistence;

    private final Deque<String> recentIds = new ConcurrentLinkedDeque<>();
    private final ConcurrentHashMap<String, CommandRecord> recentCache = new ConcurrentHashMap<>();
    private volatile boolean warmedFromDb;

    public CommandService(CommandPublisher publisher, TaskStateStore taskStateStore,
                          DistributedLock lock, StringRedisTemplate redis, ObjectMapper mapper,
                          CommandProperties properties, MqttProperties mqttProperties,
                          AuditService auditService) {
        this(publisher, taskStateStore, lock, redis, mapper, properties, mqttProperties, auditService,
                (CommandPersistenceService) null);
    }

    @Autowired
    public CommandService(CommandPublisher publisher, TaskStateStore taskStateStore,
                          DistributedLock lock, StringRedisTemplate redis, ObjectMapper mapper,
                          CommandProperties properties, MqttProperties mqttProperties,
                          AuditService auditService,
                          ObjectProvider<CommandPersistenceService> commandPersistenceProvider) {
        this(publisher, taskStateStore, lock, redis, mapper, properties, mqttProperties, auditService,
                commandPersistenceProvider.getIfAvailable());
    }

    CommandService(CommandPublisher publisher, TaskStateStore taskStateStore,
                   DistributedLock lock, StringRedisTemplate redis, ObjectMapper mapper,
                   CommandProperties properties, MqttProperties mqttProperties,
                   AuditService auditService, CommandPersistenceService commandPersistence) {
        this.publisher = publisher;
        this.taskStateStore = taskStateStore;
        this.lock = lock;
        this.redis = redis;
        this.mapper = mapper;
        this.properties = properties;
        this.mqttProperties = mqttProperties;
        this.auditService = auditService;
        this.commandPersistence = commandPersistence;
    }

    /** 人工命令：始终下发（除 set 正等待上一条 ACK 时返回 busy）。 */
    public CommandResult send(CommandRequest request) {
        return doSend(request, "manual");
    }

    /** 急停：抢占，不参与 set 的串行 gate。 */
    public CommandResult sendStop(String reason) {
        CommandRequest request = new CommandRequest();
        request.setOp("stop");
        request.setReason(reason);
        return doSend(request, "auto");
    }

    /**
     * 自动控制：三路目标与上次相同则跳过，并用 Redis 锁避免多实例同时下发。
     *
     * @return 实际下发时返回结果；跳过、busy 或拿不到锁时返回 null
     */
    public CommandResult sendActuatorsIfChanged(int windowPct, int fanPct, int lightPct, String reason) {
        String lockName = "command:actuators";
        String token = lock.tryLock(lockName);
        if (token == null) {
            return null;
        }
        try {
            String signature = windowPct + "," + fanPct + "," + lightPct;
            String last = redis.opsForValue().get(LAST_ACTUATOR_KEY);
            if (signature.equals(last)) {
                return null;
            }
            CommandRequest request = new CommandRequest();
            request.setOp("set");
            request.setWindowPct(windowPct);
            request.setFanPct(fanPct);
            request.setLightPct(lightPct);
            request.setReason(reason);
            CommandResult result = doSend(request, "auto");
            if (result.isPublished()) {
                redis.opsForValue().set(LAST_ACTUATOR_KEY, signature,
                        Duration.ofSeconds(properties.getDedupeTtlSeconds()));
            }
            return result.isPublished() ? result : null;
        } catch (Exception e) {
            log.warn("自动命令去重检查失败，跳过本次下发：{}", e.getMessage());
            return null;
        } finally {
            lock.unlock(lockName, token);
        }
    }

    private CommandResult doSend(CommandRequest request, String source) {
        long now = System.currentTimeMillis();
        CommandRecord record = new CommandRecord();
        record.setId(newId());
        record.setOp(normalizeOp(request.getOp()));
        record.setWindowPct(request.getWindowPct());
        record.setFanPct(request.getFanPct());
        record.setLightPct(request.getLightPct());
        record.setSource(source);
        record.setReason(request.getReason());
        record.setCreatedAt(now);
        record.setUpdatedAt(now);

        String validation = validate(record);
        if (validation != null) {
            return fail(record, validation);
        }

        String payload;
        try {
            payload = toPayload(record);
        } catch (Exception e) {
            return fail(record, "命令序列化失败：" + e.getMessage());
        }
        if (payload.getBytes(StandardCharsets.UTF_8).length > properties.getMaxPayloadBytes()) {
            return fail(record, "命令超过 " + properties.getMaxPayloadBytes() + " 字节上限");
        }

        boolean isSet = "set".equals(record.getOp());
        if (isSet && !tryAcquireInflight(record.getId())) {
            return fail(record, "busy：上一条 set 尚未收到 ACK");
        }

        // 先落“已下发”状态再发布，避免设备 ACK 比状态写入更快导致“未知 id”
        record.setState(CommandState.PUBLISHED);
        record.setUpdatedAt(System.currentTimeMillis());
        saveAndTrack(record);

        boolean published = publisher.publish(mqttProperties.getCommandTopic(), payload);
        if (!published) {
            record.setState(CommandState.FAILED);
            record.setError("MQTT 未连接或发布失败");
            record.setUpdatedAt(System.currentTimeMillis());
            saveAndTrack(record);
            releaseInflight(record.getId());
        } else if ("stop".equals(record.getOp())) {
            // stop 抢占，旧 set 的 ACK 不再阻塞后续命令
            releaseInflight(record.getId());
        }
        audit(record);
        return new CommandResult(published, published ? "已下发" : record.getError(), record);
    }

    private CommandResult fail(CommandRecord record, String message) {
        record.setState(CommandState.FAILED);
        record.setError(message);
        record.setUpdatedAt(System.currentTimeMillis());
        saveAndTrack(record);
        audit(record);
        return new CommandResult(false, message, record);
    }

    /** 查询命令状态；set/stop 超过 ACK 超时时间返回 TIMEOUT，get 不等待 ACK。 */
    public CommandRecord get(String id) {
        CommandRecord record = load(id);
        if (record == null) {
            return null;
        }
        refreshTimeoutIfNeeded(record);
        return record;
    }

    /**
     * 查询最近命令列表（最新在前），同时实时刷新已超时的 PUBLISHED 命令状态。
     *
     * <p>内存环形缓存优先，即使 RDS/MySQL 停机也能返回实时命令记录；
     * 若重启后内存为空且启用了 RDS，则非阻断预热最近历史记录。
     */
    public List<CommandRecord> recent(int limit) {
        int safeLimit = Math.max(1, Math.min(limit, MAX_RECENT_CACHE));
        warmCacheIfEmpty();
        List<CommandRecord> result = new ArrayList<>(safeLimit);
        for (String id : recentIds) {
            if (result.size() >= safeLimit) {
                break;
            }
            CommandRecord cached = recentCache.get(id);
            if (cached == null) {
                continue;
            }
            CommandRecord copy = CommandPersistenceService.copyOf(cached);
            refreshTimeoutIfNeeded(copy);
            result.add(copy);
        }
        return result;
    }

    private void warmCacheIfEmpty() {
        if (warmedFromDb || !recentIds.isEmpty() || commandPersistence == null) {
            return;
        }
        synchronized (this) {
            if (warmedFromDb || !recentIds.isEmpty()) {
                return;
            }
            List<CommandRecord> rows = commandPersistence.findRecentQuietly(MAX_RECENT_CACHE);
            if (!rows.isEmpty()) {
                for (int i = rows.size() - 1; i >= 0; i--) {
                    CommandRecord row = rows.get(i);
                    rememberInMemory(row);
                }
                warmedFromDb = true;
            }
        }
    }

    private void refreshTimeoutIfNeeded(CommandRecord record) {
        boolean waitingAck = record.getState() == CommandState.PUBLISHED
                && !"get".equals(record.getOp());
        if (waitingAck && System.currentTimeMillis() - record.getCreatedAt()
                > properties.getAckTimeoutSeconds() * 1000L) {
            record.setState(CommandState.TIMEOUT);
            record.setUpdatedAt(System.currentTimeMillis());
            saveAndTrack(record);
            releaseInflight(record.getId());
        }
    }

    /** ACK 事件：按 id 关联命令，applied / accepted / rejected 分别落到对应状态。 */
    @EventListener
    public void handleAck(AckReceivedEvent event) {
        String payload = event.getPayload();
        if (payload == null || payload.isEmpty()) {
            return;
        }
        try {
            JsonNode root = mapper.readTree(payload);
            String id = text(root, "id");
            String status = text(root, "status");
            if (id == null || status == null) {
                return;
            }
            CommandRecord record = load(id);
            if (record == null) {
                log.warn("收到未知命令 id 的 ACK：{}（可能任务状态已过期）", id);
                return;
            }
            CommandState state = mapAck(status);
            if (state == null) {
                log.warn("收到无法识别的 ACK 状态：id={} status={}", id, status);
                return;
            }
            record.setState(state);
            record.setAckStatus(status);
            record.setAckSource(text(root, "source"));
            record.setUpdatedAt(System.currentTimeMillis());
            String error = text(root, "error");
            if (error != null) {
                record.setError(error);
            }
            saveAndTrack(record);
            releaseInflight(id);
            audit(record);
            log.info("命令 ACK：id={} status={} source={}", id, status, record.getAckSource());
        } catch (Exception e) {
            log.warn("ACK 解析失败：{}", e.getMessage());
        }
    }

    private static CommandState mapAck(String status) {
        switch (status.toLowerCase(Locale.ROOT)) {
            case "applied":
                return CommandState.APPLIED;
            case "accepted":
                return CommandState.ACCEPTED;
            case "rejected":
                return CommandState.REJECTED;
            default:
                return null;
        }
    }

    private String validate(CommandRecord record) {
        String op = record.getOp();
        if (!"set".equals(op) && !"stop".equals(op) && !"get".equals(op)) {
            return "op 只支持 set / stop / get";
        }
        if (!"set".equals(op)) {
            return null;
        }
        if (record.getWindowPct() == null || record.getFanPct() == null || record.getLightPct() == null) {
            return "set 必须同时携带 window_pct / fan_pct / light_pct";
        }
        for (Integer value : new Integer[]{record.getWindowPct(), record.getFanPct(), record.getLightPct()}) {
            if (value < 0 || value > 100) {
                return "执行器目标必须在 0~100 之间";
            }
        }
        return null;
    }

    private String toPayload(CommandRecord record) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("v", 1);
        body.put("id", record.getId());
        body.put("op", record.getOp());
        if ("set".equals(record.getOp())) {
            body.put("window_pct", record.getWindowPct());
            body.put("fan_pct", record.getFanPct());
            body.put("light_pct", record.getLightPct());
        }
        return mapper.writeValueAsString(body);
    }

    private String newId() {
        String uuid = UUID.randomUUID().toString().replace("-", "");
        return properties.getIdPrefix() + uuid.substring(0, 12);
    }

    private static String normalizeOp(String op) {
        return op == null ? "set" : op.toLowerCase(Locale.ROOT);
    }

    private static String text(JsonNode root, String field) {
        JsonNode node = root.get(field);
        return node == null || node.isNull() ? null : node.asText();
    }

    /** set 的串行 gate：同一时间只允许一条等待 ACK；Redis 不可用时放行，避免阻断人工命令。 */
    private boolean tryAcquireInflight(String id) {
        try {
            String current = redis.opsForValue().get(INFLIGHT_KEY);
            if (current != null) {
                CommandRecord record = load(current);
                boolean expired = record == null
                        || record.getState() != CommandState.PUBLISHED
                        || System.currentTimeMillis() - record.getCreatedAt()
                        > properties.getAckTimeoutSeconds() * 1000L;
                if (!expired) {
                    return false;
                }
            }
            redis.opsForValue().set(INFLIGHT_KEY, id,
                    Duration.ofSeconds(properties.getAckTimeoutSeconds() + 2L));
            return true;
        } catch (Exception e) {
            log.warn("inflight 检查失败，放行本次 set：{}", e.getMessage());
            return true;
        }
    }

    private void releaseInflight(String id) {
        try {
            String current = redis.opsForValue().get(INFLIGHT_KEY);
            if (id.equals(current)) {
                redis.delete(INFLIGHT_KEY);
            }
        } catch (Exception e) {
            log.warn("释放 inflight 失败：{}", e.getMessage());
        }
    }

    private CommandRecord load(String id) {
        try {
            String json = taskStateStore.load(id);
            if (json != null) {
                return mapper.readValue(json, CommandRecord.class);
            }
        } catch (Exception e) {
            log.warn("读取命令状态失败：id={} {}", id, e.getMessage());
        }
        CommandRecord cached = recentCache.get(id);
        return cached == null ? null : CommandPersistenceService.copyOf(cached);
    }

    private void saveAndTrack(CommandRecord record) {
        rememberInMemory(record);
        saveQuietly(record);
        if (commandPersistence != null) {
            commandPersistence.saveAsync(record);
        }
    }

    private void rememberInMemory(CommandRecord record) {
        if (record == null || record.getId() == null) {
            return;
        }
        boolean isNew = recentCache.put(record.getId(), CommandPersistenceService.copyOf(record)) == null;
        if (isNew) {
            recentIds.addFirst(record.getId());
            while (recentIds.size() > MAX_RECENT_CACHE) {
                String evicted = recentIds.pollLast();
                if (evicted != null) {
                    recentCache.remove(evicted);
                }
            }
        }
    }

    private void saveQuietly(CommandRecord record) {
        try {
            taskStateStore.save(record.getId(), mapper.writeValueAsString(record));
        } catch (Exception e) {
            log.warn("写入命令状态失败：id={} {}", record.getId(), e.getMessage());
        }
    }

    private void audit(CommandRecord record) {
        try {
            String eventType = record.getAckStatus() == null ? "command" : "ack";
            auditService.record(new AuditEvent(eventType, null, record.getOp(),
                    mapper.writeValueAsString(record), System.currentTimeMillis()));
        } catch (Exception e) {
            log.warn("命令审计写入失败：{}", e.getMessage());
        }
    }
}
