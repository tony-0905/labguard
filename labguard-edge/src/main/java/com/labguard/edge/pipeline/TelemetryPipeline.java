package com.labguard.edge.pipeline;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.assess.Action;
import com.labguard.edge.assess.Assessment;
import com.labguard.edge.assess.EnvAssessor;
import com.labguard.edge.audit.AuditEvent;
import com.labguard.edge.audit.AuditProperties;
import com.labguard.edge.audit.AuditService;
import com.labguard.edge.command.CommandService;
import com.labguard.edge.domain.EnvTargets;
import com.labguard.edge.domain.Telemetry;
import com.labguard.edge.event.TelemetryReceivedEvent;
import com.labguard.edge.llm.LlmAssistantService;
import com.labguard.edge.llm.LlmEscalationService;
import com.labguard.edge.persistence.TelemetryPersistenceService;
import com.labguard.edge.runtime.EdgeRuntimeState;
import com.labguard.edge.safety.InterlockResult;
import com.labguard.edge.safety.SafetyInterlock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 遥测处理流水线：同步毫秒级联锁 -> 异步不确定性评估（不阻塞 MQTT 回调）-> 落库/审计/云端升级 -> 自动命令。
 *
 * <p>架构铁律：
 * <ul>
 *   <li>{@link SafetyInterlock} 始终在收到遥测的同一线程内同步毫秒级执行（零 IO、零模型）；</li>
 *   <li>{@link EnvAssessor}（可能调用 1.5~2.5s 的本地 CPU Laya HTTP 推理）在独立单线程队列中运行，
 *       确保 Paho MQTT 回调线程在 1ms 内返回，绝不阻塞 STM32 ACK 回执与急停事件接收。</li>
 * </ul>
 */
@Component
public class TelemetryPipeline {

    private static final Logger log = LoggerFactory.getLogger(TelemetryPipeline.class);
    private static final int ASSESS_QUEUE_CAPACITY = 32;

    private final SafetyInterlock interlock;
    private final EnvAssessor assessor;
    private final EnvTargets targets;
    private final CommandService commandService;
    private final PipelineProperties properties;
    private final AuditService auditService;
    private final ObjectMapper mapper;
    private final EdgeRuntimeState runtimeState;
    private final TelemetryPersistenceService telemetryPersistence;
    private final LlmEscalationService llmEscalation;
    private final LlmAssistantService llmAssistant;
    private final long noopAuditIntervalMillis;
    private final boolean asyncAssess;

    private final BlockingQueue<PendingItem> assessQueue = new ArrayBlockingQueue<>(ASSESS_QUEUE_CAPACITY);
    private volatile boolean running;
    private Thread assessWorker;
    private volatile long lastNoopAuditMillis;

    public TelemetryPipeline(SafetyInterlock interlock, EnvAssessor assessor, EnvTargets targets,
                             CommandService commandService, PipelineProperties properties,
                             AuditService auditService, ObjectMapper mapper) {
        this(interlock, assessor, targets, commandService, properties, auditService, mapper,
                null, null, null, null, 0L, false);
    }

    @Autowired
    public TelemetryPipeline(SafetyInterlock interlock, EnvAssessor assessor, EnvTargets targets,
                             CommandService commandService, PipelineProperties properties,
                             AuditService auditService, ObjectMapper mapper,
                             ObjectProvider<EdgeRuntimeState> runtimeStateProvider,
                             ObjectProvider<TelemetryPersistenceService> telemetryPersistenceProvider,
                             ObjectProvider<LlmEscalationService> llmEscalationProvider,
                             ObjectProvider<LlmAssistantService> llmAssistantProvider,
                             AuditProperties auditProperties) {
        this(interlock, assessor, targets, commandService, properties, auditService, mapper,
                runtimeStateProvider.getIfAvailable(),
                telemetryPersistenceProvider.getIfAvailable(),
                llmEscalationProvider.getIfAvailable(),
                llmAssistantProvider == null ? null : llmAssistantProvider.getIfAvailable(),
                auditProperties == null ? 0L : Math.max(0L, auditProperties.getNoopAuditIntervalSeconds() * 1000L),
                properties != null && properties.isAsyncAssessEnabled());
    }

    TelemetryPipeline(SafetyInterlock interlock, EnvAssessor assessor, EnvTargets targets,
                      CommandService commandService, PipelineProperties properties,
                      AuditService auditService, ObjectMapper mapper,
                      EdgeRuntimeState runtimeState,
                      TelemetryPersistenceService telemetryPersistence,
                      LlmEscalationService llmEscalation,
                      long noopAuditIntervalMillis,
                      boolean asyncAssess) {
        this(interlock, assessor, targets, commandService, properties, auditService, mapper,
                runtimeState, telemetryPersistence, llmEscalation, null, noopAuditIntervalMillis, asyncAssess);
    }

    TelemetryPipeline(SafetyInterlock interlock, EnvAssessor assessor, EnvTargets targets,
                      CommandService commandService, PipelineProperties properties,
                      AuditService auditService, ObjectMapper mapper,
                      EdgeRuntimeState runtimeState,
                      TelemetryPersistenceService telemetryPersistence,
                      LlmEscalationService llmEscalation,
                      LlmAssistantService llmAssistant,
                      long noopAuditIntervalMillis,
                      boolean asyncAssess) {
        this.interlock = interlock;
        this.assessor = assessor;
        this.targets = targets;
        this.commandService = commandService;
        this.properties = properties;
        this.auditService = auditService;
        this.mapper = mapper;
        this.runtimeState = runtimeState;
        this.telemetryPersistence = telemetryPersistence;
        this.llmEscalation = llmEscalation;
        this.llmAssistant = llmAssistant;
        this.noopAuditIntervalMillis = noopAuditIntervalMillis;
        this.asyncAssess = asyncAssess;
    }

    @PostConstruct
    public void start() {
        if (!asyncAssess) {
            return;
        }
        running = true;
        assessWorker = new Thread(this::runAssessLoop, "labguard-assess-worker");
        assessWorker.setDaemon(true);
        assessWorker.start();
    }

    @EventListener
    public void onTelemetry(TelemetryReceivedEvent event) {
        Telemetry telemetry = event.getTelemetry();
        if (telemetry == null) {
            return;
        }
        try {
            // 第一层：同步无 IO 毫秒级安全联锁（严禁排在任何模型推理队列之后）
            InterlockResult interlockResult = interlock.check(telemetry, targets);
            if (interlockResult.isTriggered() && properties.isAutoCommandEnabled()) {
                if (telemetry.isEmergencyStop()) {
                    log.warn("现场急停已锁存，不下发远程命令：{}", String.join("；", interlockResult.getReasons()));
                } else {
                    commandService.sendStop("联锁触发：" + String.join("；", interlockResult.getReasons()));
                }
            }
            // 第二层：认知评估与落库（独立工作线程异步执行，避免阻塞 MQTT 回调与 ACK 处理）
            if (asyncAssess && running && assessWorker != null) {
                PendingItem item = new PendingItem(event, interlockResult);
                if (!assessQueue.offer(item)) {
                    // 队列满时丢弃最旧待评估帧，确保最新状态优先得到评估
                    assessQueue.poll();
                    assessQueue.offer(item);
                    log.warn("遥测评估队列繁忙，已淘汰最旧积压帧以保实时性");
                }
            } else {
                assessAndDispatch(event, interlockResult);
            }
        } catch (Exception e) {
            // 决策链异常不能反向影响 MQTT 回调线程
            log.error("遥测流水线处理失败：{}", e.getMessage());
        }
    }

    private void runAssessLoop() {
        while (running) {
            try {
                PendingItem item = assessQueue.poll(500L, TimeUnit.MILLISECONDS);
                if (item != null) {
                    assessAndDispatch(item.event, item.interlockResult);
                }
            } catch (InterruptedException e) {
                if (!running) {
                    break;
                }
            } catch (Exception e) {
                log.error("异步遥测评估线程异常：{}", e.getMessage());
            }
        }
    }

    private void assessAndDispatch(TelemetryReceivedEvent event, InterlockResult interlockResult) {
        Telemetry telemetry = event.getTelemetry();
        try {
            Assessment assessment = assessor.assess(telemetry, event.getPrevious(), targets);
            if (runtimeState != null) {
                runtimeState.recordPipelineResult(telemetry, interlockResult, assessment);
            }
            if (telemetryPersistence != null) {
                telemetryPersistence.enqueue(telemetry, assessment);
            }
            auditIfNeeded(event, interlockResult, assessment);
            // 边缘自定义盯盘巡检（毫秒级纯内存判定，不阻塞主链路；越界立即发告警并按需异步唤起 DeepSeek）
            if (llmAssistant != null) {
                llmAssistant.evaluateTelemetry(telemetry, assessment);
            }
            // 模式 A：仅在非联锁且边缘判定 ESCALATE 时异步调用云端大模型生成建议卡片
            if (!interlockResult.isTriggered() && assessment.getAction() == Action.ESCALATE && llmEscalation != null) {
                llmEscalation.onEscalateAsync(telemetry, assessment);
            }
            if (!properties.isAutoCommandEnabled()) {
                return;
            }
            if (!interlockResult.isTriggered() && assessment.getAction() == Action.ACT) {
                int[] plan = planActuators(telemetry);
                commandService.sendActuatorsIfChanged(plan[0], plan[1], plan[2],
                        "评估 ACT：" + String.join("；", assessment.getReasons()));
            }
        } catch (Exception e) {
            log.error("遥测评估分发失败：{}", e.getMessage());
        }
    }

    /**
     * 极简自动策略：热/湿 -> 开窗 + 风扇；低温 -> 关窗关扇；暗 -> 开灯；太亮 -> 关灯。
     * 真实策略应结合设备能力和实验场景调整，这里保证绝对目标值且可解释。
     */
    int[] planActuators(Telemetry telemetry) {
        int window = 0;
        int fan = 0;
        int light = 0;
        boolean hot = (!Telemetry.missing(telemetry.tempC) && telemetry.tempC > targets.tempMax)
                || (!Telemetry.missing(telemetry.humidityPct) && telemetry.humidityPct > targets.humidityMax);
        if (hot) {
            window = 100;
            fan = 80;
        }
        if (!Telemetry.missing(telemetry.lux)) {
            if (telemetry.lux < targets.luxMin) {
                light = 100;
            } else if (telemetry.lux > targets.luxMax) {
                light = 0;
            }
        }
        return new int[]{window, fan, light};
    }

    private void auditIfNeeded(TelemetryReceivedEvent event, InterlockResult interlockResult, Assessment assessment) {
        boolean important = interlockResult.isTriggered() || assessment.getAction() != Action.NOOP;
        long now = System.currentTimeMillis();
        if (!important && noopAuditIntervalMillis > 0 && now - lastNoopAuditMillis < noopAuditIntervalMillis) {
            return;
        }
        if (!important) {
            lastNoopAuditMillis = now;
        }
        audit(event, interlockResult, assessment);
    }

    private void audit(TelemetryReceivedEvent event, InterlockResult interlockResult, Assessment assessment) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("topic", event.getTopic());
            body.put("telemetry", event.getTelemetry());
            body.put("interlock", interlockResult);
            body.put("assessment", assessment);
            String payload = mapper.writeValueAsString(body);
            auditService.record(new AuditEvent("assessment", "stm32", moduleOf(event.getTopic()),
                    payload, System.currentTimeMillis()));
        } catch (Exception e) {
            log.warn("审计事件序列化失败：{}", e.getMessage());
        }
    }

    private static String moduleOf(String topic) {
        if (topic == null || topic.isEmpty()) {
            return "";
        }
        int index = topic.lastIndexOf('/');
        return index < 0 ? topic : topic.substring(index + 1);
    }

    @PreDestroy
    public void stop() {
        running = false;
        if (assessWorker != null) {
            assessWorker.interrupt();
            try {
                assessWorker.join(1500L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static final class PendingItem {
        final TelemetryReceivedEvent event;
        final InterlockResult interlockResult;

        PendingItem(TelemetryReceivedEvent event, InterlockResult interlockResult) {
            this.event = event;
            this.interlockResult = interlockResult;
        }
    }
}
