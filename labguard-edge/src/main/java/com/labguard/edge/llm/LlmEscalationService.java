package com.labguard.edge.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.assess.Assessment;
import com.labguard.edge.assess.EnvAssessor;
import com.labguard.edge.audit.AuditEvent;
import com.labguard.edge.audit.AuditService;
import com.labguard.edge.command.CommandRequest;
import com.labguard.edge.command.CommandResult;
import com.labguard.edge.command.CommandService;
import com.labguard.edge.domain.EnvTargets;
import com.labguard.edge.domain.Telemetry;
import com.labguard.edge.runtime.EdgeRuntimeState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 云端大模型升级复核服务（模式 A：仅 ESCALATE 异步触发，产出建议卡片，人工一键采纳下发）。
 *
 * <p>设计约束：
 * <ul>
 *   <li>严禁在 MQTT 回调线程同步等待云端 LLM，所有自动升级均提交独立单线程执行器并受冷却时间保护；</li>
 *   <li>安全联锁优先于一切模型；采纳下发前再次核查现场急停态，防止越权下发；</li>
 *   <li>复核结果与采纳/忽略动作全量写入审计服务，满足赛题全程留痕要求。</li>
 * </ul>
 */
@Service
public class LlmEscalationService {

    private static final Logger log = LoggerFactory.getLogger(LlmEscalationService.class);
    private static final int MAX_REVIEWS = 30;

    private final LlmProperties properties;
    private final DeepSeekLlmClient client;
    private final EdgeRuntimeState runtimeState;
    private final EnvAssessor assessor;
    private final EnvTargets targets;
    private final CommandService commandService;
    private final AuditService auditService;
    private final ObjectMapper mapper;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "labguard-llm-reviewer");
        t.setDaemon(true);
        return t;
    });

    private final Deque<String> reviewIds = new ConcurrentLinkedDeque<>();
    private final ConcurrentHashMap<String, LlmReviewRecord> reviewStore = new ConcurrentHashMap<>();
    private final AtomicBoolean inFlight = new AtomicBoolean(false);
    private final AtomicLong totalCalls = new AtomicLong();
    private final AtomicLong successCalls = new AtomicLong();
    private final AtomicLong failedCalls = new AtomicLong();
    private final AtomicLong throttledCalls = new AtomicLong();
    private volatile long lastAutoTriggerMillis;

    public LlmEscalationService(LlmProperties properties,
                                DeepSeekLlmClient client,
                                EdgeRuntimeState runtimeState,
                                EnvAssessor assessor,
                                EnvTargets targets,
                                CommandService commandService,
                                AuditService auditService,
                                ObjectMapper mapper) {
        this.properties = properties;
        this.client = client;
        this.runtimeState = runtimeState;
        this.assessor = assessor;
        this.targets = targets;
        this.commandService = commandService;
        this.auditService = auditService;
        this.mapper = mapper;
    }

    /**
     * 遥测流水线判定为 {@code Action.ESCALATE} 时非阻塞触发异步复核。
     * 未启用、未配 Key、已有在途请求或处于冷却期内时直接跳过，绝不阻塞主链路。
     */
    public boolean onEscalateAsync(Telemetry telemetry, Assessment assessment) {
        if (!properties.isEnabled() || !properties.isConfigured() || assessment == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        long cooldownMs = Math.max(1L, properties.getCooldownSeconds()) * 1000L;
        if (lastAutoTriggerMillis > 0 && now - lastAutoTriggerMillis < cooldownMs) {
            throttledCalls.incrementAndGet();
            return false;
        }
        if (!inFlight.compareAndSet(false, true)) {
            throttledCalls.incrementAndGet();
            return false;
        }
        lastAutoTriggerMillis = now;
        executor.submit(() -> {
            try {
                executeReview(telemetry, assessment, "escalate");
            } finally {
                inFlight.set(false);
            }
        });
        return true;
    }

    /** 控制台人工触发一次 DeepSeek 云端深度复核（用于实时态复核或演练验证）。 */
    public LlmReviewRecord triggerManualReview(Telemetry inputTelemetry, Telemetry inputPrevious) {
        Telemetry telemetry = inputTelemetry != null ? inputTelemetry : runtimeState.getLatestTelemetry();
        if (telemetry == null) {
            throw new IllegalStateException("当前尚无可用遥测数据，请等待硬件上报或传入模拟遥测");
        }
        Assessment assessment = inputTelemetry != null
                ? assessor.assess(telemetry, inputPrevious, targets)
                : (runtimeState.getLatestAssessment() != null
                        ? runtimeState.getLatestAssessment()
                        : assessor.assess(telemetry, inputPrevious, targets));
        if (!properties.isEnabled()) {
            throw new IllegalStateException("云端大模型复核未启用（请设置 LABGUARD_LLM_ENABLED=true）");
        }
        if (!properties.isConfigured()) {
            throw new IllegalStateException("未配置 DeepSeek API Key（请设置环境变量 LABGUARD_LLM_API_KEY）");
        }
        if (!inFlight.compareAndSet(false, true)) {
            throw new IllegalStateException("已有云端大模型复核请求正在执行，请稍候");
        }
        try {
            return executeReview(telemetry, assessment, "manual");
        } finally {
            inFlight.set(false);
        }
    }

    LlmReviewRecord executeReview(Telemetry telemetry, Assessment assessment, String trigger) {
        long now = System.currentTimeMillis();
        LlmReviewRecord record = new LlmReviewRecord();
        record.setId("llm-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        record.setTrigger(trigger);
        record.setProvider(properties.getProvider());
        record.setModel(properties.getModel());
        record.setTelemetrySeq(telemetry == null ? null : telemetry.seq);
        record.setStateText(assessment.getStateText());
        record.setEdgeAction(assessment.getAction() == null ? null : assessment.getAction().name());
        record.setEdgeDegradeRisk(assessment.getDegradeRisk());
        record.setEdgeConfidence(assessment.getConfidence());
        record.setCreatedAt(now);
        record.setUpdatedAt(now);

        totalCalls.incrementAndGet();
        try {
            client.review(telemetry, assessment, targets, record);
            record.setStatus(LlmReviewStatus.PENDING);
            record.setUpdatedAt(System.currentTimeMillis());
            successCalls.incrementAndGet();
            log.info("云端大模型复核完成：id={} model={} action={} risk={} latency={}ms",
                    record.getId(), record.getModel(), record.getRecommendedAction(),
                    record.getRiskLevel(), record.getLatencyMs());
        } catch (Exception e) {
            record.setStatus(LlmReviewStatus.FAILED);
            record.setError(e.getMessage());
            record.setUpdatedAt(System.currentTimeMillis());
            failedCalls.incrementAndGet();
            log.warn("云端大模型复核失败（已降级，不影响边缘主链路）：{}", e.getMessage());
        }
        remember(record);
        audit("llm_review", record);
        return record;
    }

    /** 人工一键采纳某条云端复核建议：校验安全态后调用 CommandService 下发并留痕。 */
    public Map<String, Object> adopt(String reviewId) {
        LlmReviewRecord record = reviewStore.get(reviewId);
        if (record == null) {
            throw new IllegalArgumentException("未找到复核记录：" + reviewId);
        }
        if (record.getStatus() == LlmReviewStatus.FAILED) {
            throw new IllegalStateException("该复核记录执行失败，无法采纳");
        }
        Telemetry latest = runtimeState.getLatestTelemetry();
        String action = record.getRecommendedAction();
        if ("SET".equalsIgnoreCase(action) && latest != null && latest.isEmergencyStop()) {
            throw new IllegalStateException("硬件现场物理急停（safety=estop）已锁存，禁止采纳并下发 SET 指令");
        }

        CommandResult commandResult = null;
        if ("SET".equalsIgnoreCase(action)) {
            CommandRequest req = new CommandRequest();
            req.setOp("set");
            req.setWindowPct(record.getWindowPct() == null ? 0 : record.getWindowPct());
            req.setFanPct(record.getFanPct() == null ? 0 : record.getFanPct());
            req.setLightPct(record.getLightPct() == null ? 0 : record.getLightPct());
            req.setReason("llm_adopt:" + record.getId());
            commandResult = commandService.send(req);
            if (!commandResult.isPublished()) {
                throw new IllegalStateException("采纳下发未成功：" + commandResult.getMessage());
            }
            record.setAdoptedCommandId(commandResult.getCommand().getId());
        } else if ("STOP".equalsIgnoreCase(action)) {
            CommandRequest req = new CommandRequest();
            req.setOp("stop");
            req.setReason("llm_adopt:" + record.getId());
            commandResult = commandService.send(req);
            if (!commandResult.isPublished()) {
                throw new IllegalStateException("采纳急停下发未成功：" + commandResult.getMessage());
            }
            record.setAdoptedCommandId(commandResult.getCommand().getId());
        }

        record.setStatus(LlmReviewStatus.ADOPTED);
        record.setUpdatedAt(System.currentTimeMillis());
        audit("llm_adopt", record);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("review", record);
        resp.put("commandResult", commandResult);
        return resp;
    }

    /** 忽略一条云端复核建议。 */
    public LlmReviewRecord dismiss(String reviewId) {
        LlmReviewRecord record = reviewStore.get(reviewId);
        if (record == null) {
            throw new IllegalArgumentException("未找到复核记录：" + reviewId);
        }
        record.setStatus(LlmReviewStatus.DISMISSED);
        record.setUpdatedAt(System.currentTimeMillis());
        audit("llm_dismiss", record);
        return record;
    }

    public List<LlmReviewRecord> recentReviews(int limit) {
        int safe = Math.max(1, Math.min(limit, MAX_REVIEWS));
        List<LlmReviewRecord> list = new ArrayList<>(safe);
        for (String id : reviewIds) {
            if (list.size() >= safe) {
                break;
            }
            LlmReviewRecord r = reviewStore.get(id);
            if (r != null) {
                list.add(r);
            }
        }
        return list;
    }

    public LlmReviewRecord getLatestReview() {
        String id = reviewIds.peekFirst();
        return id == null ? null : reviewStore.get(id);
    }

    public boolean isInFlight() {
        return inFlight.get();
    }

    public Map<String, Object> getStatus() {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("totalCalls", totalCalls.get());
        stats.put("successCalls", successCalls.get());
        stats.put("failedCalls", failedCalls.get());
        stats.put("throttledCalls", throttledCalls.get());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", properties.isEnabled());
        body.put("configured", properties.isConfigured());
        body.put("provider", properties.getProvider());
        body.put("model", properties.getModel());
        body.put("cooldownSeconds", properties.getCooldownSeconds());
        body.put("inFlight", inFlight.get());
        body.put("stats", stats);
        body.put("latestReview", getLatestReview());
        return body;
    }

    private void remember(LlmReviewRecord record) {
        boolean isNew = reviewStore.put(record.getId(), record) == null;
        if (isNew) {
            reviewIds.addFirst(record.getId());
            while (reviewIds.size() > MAX_REVIEWS) {
                String evicted = reviewIds.pollLast();
                if (evicted != null) {
                    reviewStore.remove(evicted);
                }
            }
        }
    }

    private void audit(String eventType, LlmReviewRecord record) {
        try {
            auditService.record(new AuditEvent(eventType, "cloud-llm", properties.getModel(),
                    mapper.writeValueAsString(record), System.currentTimeMillis()));
        } catch (Exception e) {
            log.warn("云端复核审计写入失败：{}", e.getMessage());
        }
    }

    @PreDestroy
    public void stop() {
        executor.shutdownNow();
    }
}
