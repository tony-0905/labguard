package com.labguard.edge.api;

import com.labguard.edge.assess.Assessment;
import com.labguard.edge.assess.AssessmentProperties;
import com.labguard.edge.audit.AuditEvent;
import com.labguard.edge.audit.AuditProperties;
import com.labguard.edge.audit.AuditService;
import com.labguard.edge.audit.JdbcAuditService;
import com.labguard.edge.audit.ObsProperties;
import com.labguard.edge.domain.EnvTargets;
import com.labguard.edge.domain.Telemetry;
import com.labguard.edge.iotda.IotdaProperties;
import com.labguard.edge.laya.LayaProperties;
import com.labguard.edge.llm.LlmAssistantService;
import com.labguard.edge.llm.LlmEscalationService;
import com.labguard.edge.llm.LlmProperties;
import com.labguard.edge.mqtt.MqttTelemetryIngestService;
import com.labguard.edge.persistence.CommandPersistenceService;
import com.labguard.edge.persistence.RdsSchemaManager;
import com.labguard.edge.persistence.TelemetryPersistenceService;
import com.labguard.edge.pipeline.PipelineProperties;
import com.labguard.edge.runtime.EdgeRuntimeState;
import com.labguard.edge.store.TelemetryWindowStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 控制台实时态势聚合接口：为华为云风格前端提供一站式连接态、最新遥测、Laya 实时决策、
 * 安全联锁、环境目标区间、帕累托门控参数及持久化监控指标。
 */
@RestController
@RequestMapping("/api/dashboard")
public class DashboardController {

    private final EdgeRuntimeState runtimeState;
    private final MqttTelemetryIngestService mqttIngest;
    private final TelemetryWindowStore windowStore;
    private final EnvTargets targets;
    private final AssessmentProperties assessmentProperties;
    private final PipelineProperties pipelineProperties;
    private final AuditProperties auditProperties;
    private final ObsProperties obsProperties;
    private final IotdaProperties iotdaProperties;
    private final LayaProperties layaProperties;
    private final AuditService auditService;
    private final RdsSchemaManager rdsSchemaManager;
    private final TelemetryPersistenceService telemetryPersistence;
    private final CommandPersistenceService commandPersistence;
    private final JdbcAuditService jdbcAuditService;
    private final LlmProperties llmProperties;
    private final LlmEscalationService llmEscalationService;
    private final LlmAssistantService llmAssistantService;

    public DashboardController(EdgeRuntimeState runtimeState,
                               MqttTelemetryIngestService mqttIngest,
                               TelemetryWindowStore windowStore,
                               EnvTargets targets,
                               AssessmentProperties assessmentProperties,
                               PipelineProperties pipelineProperties,
                               AuditProperties auditProperties,
                               ObsProperties obsProperties,
                               IotdaProperties iotdaProperties,
                               LayaProperties layaProperties,
                               AuditService auditService,
                               ObjectProvider<RdsSchemaManager> rdsSchemaProvider,
                               ObjectProvider<TelemetryPersistenceService> telemetryPersistenceProvider,
                               ObjectProvider<CommandPersistenceService> commandPersistenceProvider,
                               ObjectProvider<JdbcAuditService> jdbcAuditProvider) {
        this(runtimeState, mqttIngest, windowStore, targets, assessmentProperties, pipelineProperties,
                auditProperties, obsProperties, iotdaProperties, layaProperties, auditService,
                rdsSchemaProvider, telemetryPersistenceProvider, commandPersistenceProvider,
                jdbcAuditProvider, new LlmProperties(), (LlmEscalationService) null, (LlmAssistantService) null);
    }

    @Autowired
    public DashboardController(EdgeRuntimeState runtimeState,
                               MqttTelemetryIngestService mqttIngest,
                               TelemetryWindowStore windowStore,
                               EnvTargets targets,
                               AssessmentProperties assessmentProperties,
                               PipelineProperties pipelineProperties,
                               AuditProperties auditProperties,
                               ObsProperties obsProperties,
                               IotdaProperties iotdaProperties,
                               LayaProperties layaProperties,
                               AuditService auditService,
                               ObjectProvider<RdsSchemaManager> rdsSchemaProvider,
                               ObjectProvider<TelemetryPersistenceService> telemetryPersistenceProvider,
                               ObjectProvider<CommandPersistenceService> commandPersistenceProvider,
                               ObjectProvider<JdbcAuditService> jdbcAuditProvider,
                               LlmProperties llmProperties,
                               ObjectProvider<LlmEscalationService> llmEscalationProvider,
                               ObjectProvider<LlmAssistantService> llmAssistantProvider) {
        this(runtimeState, mqttIngest, windowStore, targets, assessmentProperties, pipelineProperties,
                auditProperties, obsProperties, iotdaProperties, layaProperties, auditService,
                rdsSchemaProvider, telemetryPersistenceProvider, commandPersistenceProvider,
                jdbcAuditProvider, llmProperties,
                llmEscalationProvider == null ? null : llmEscalationProvider.getIfAvailable(),
                llmAssistantProvider == null ? null : llmAssistantProvider.getIfAvailable());
    }

    private DashboardController(EdgeRuntimeState runtimeState,
                                MqttTelemetryIngestService mqttIngest,
                                TelemetryWindowStore windowStore,
                                EnvTargets targets,
                                AssessmentProperties assessmentProperties,
                                PipelineProperties pipelineProperties,
                                AuditProperties auditProperties,
                                ObsProperties obsProperties,
                                IotdaProperties iotdaProperties,
                                LayaProperties layaProperties,
                                AuditService auditService,
                                ObjectProvider<RdsSchemaManager> rdsSchemaProvider,
                                ObjectProvider<TelemetryPersistenceService> telemetryPersistenceProvider,
                                ObjectProvider<CommandPersistenceService> commandPersistenceProvider,
                                ObjectProvider<JdbcAuditService> jdbcAuditProvider,
                                LlmProperties llmProperties,
                                LlmEscalationService llmEscalationService,
                                LlmAssistantService llmAssistantService) {
        this.runtimeState = runtimeState;
        this.mqttIngest = mqttIngest;
        this.windowStore = windowStore;
        this.targets = targets;
        this.assessmentProperties = assessmentProperties;
        this.pipelineProperties = pipelineProperties;
        this.auditProperties = auditProperties;
        this.obsProperties = obsProperties;
        this.iotdaProperties = iotdaProperties;
        this.layaProperties = layaProperties;
        this.auditService = auditService;
        this.rdsSchemaManager = rdsSchemaProvider.getIfAvailable();
        this.telemetryPersistence = telemetryPersistenceProvider.getIfAvailable();
        this.commandPersistence = commandPersistenceProvider.getIfAvailable();
        this.jdbcAuditService = jdbcAuditProvider.getIfAvailable();
        this.llmProperties = llmProperties == null ? new LlmProperties() : llmProperties;
        this.llmEscalationService = llmEscalationService;
        this.llmAssistantService = llmAssistantService;
    }

    /** 实时态势全量快照；Redis 或 RDS 不可用时局部降级，不影响接口返回。 */
    @GetMapping("/status")
    public Map<String, Object> status() {
        long now = System.currentTimeMillis();
        Telemetry latest = runtimeState.getLatestTelemetry();
        boolean redisHealthy = true;
        if (latest == null) {
            try {
                List<Telemetry> recent = windowStore.recent(1);
                if (recent != null && !recent.isEmpty()) {
                    latest = recent.get(0);
                }
            } catch (Exception e) {
                redisHealthy = false;
            }
        }

        Map<String, Object> links = new LinkedHashMap<>();
        links.put("mqttConnected", mqttIngest.isConnected());
        links.put("esp32Online", runtimeState.getEsp32Online());
        links.put("stm32Online", runtimeState.getStm32Online());
        links.put("redisHealthy", redisHealthy);
        links.put("layaEnabled", layaProperties.isEnabled());
        links.put("layaActive", runtimeState.isLayaLastHit());
        links.put("rdsEnabled", auditProperties.isEnabled());
        links.put("rdsHealthy", rdsSchemaManager != null && rdsSchemaManager.isHealthy());
        links.put("obsEnabled", obsProperties.isEnabled());
        links.put("iotdaEnabled", iotdaProperties.isEnabled());
        links.put("autoCommandEnabled", pipelineProperties.isAutoCommandEnabled());
        links.put("llmEnabled", llmProperties.isEnabled());
        links.put("llmConfigured", llmProperties.isConfigured());
        links.put("llmProvider", llmProperties.getProvider());
        links.put("llmModel", llmProperties.getModel());
        links.put("llmInFlight", llmEscalationService != null && llmEscalationService.isInFlight());

        Map<String, Object> operatingPoint = new LinkedHashMap<>();
        operatingPoint.put("escalateCost", assessmentProperties.getEscalateCost());
        operatingPoint.put("costWrongAct", assessmentProperties.getCostWrongAct());
        operatingPoint.put("confidenceThreshold", assessmentProperties.getConfidenceThreshold());

        Assessment assessment = runtimeState.getLatestAssessment();
        Map<String, Object> gateMetrics = null;
        if (assessment != null) {
            double actLoss = round3(assessment.getDegradeRisk() * assessmentProperties.getCostWrongAct());
            double escalateLoss = round3(assessmentProperties.getEscalateCost()
                    * (1.0 + (1.0 - assessment.getConfidence())));
            gateMetrics = new LinkedHashMap<>();
            gateMetrics.put("actLoss", actLoss);
            gateMetrics.put("escalateLoss", escalateLoss);
            gateMetrics.put("assessedAt", runtimeState.getLastAssessmentAt());
            gateMetrics.put("layaHit", runtimeState.isLayaLastHit());
        }

        Map<String, Object> persistence = new LinkedHashMap<>();
        persistence.put("rdsEnabled", auditProperties.isEnabled());
        persistence.put("rdsHealthy", rdsSchemaManager != null && rdsSchemaManager.isHealthy());
        persistence.put("writtenTelemetry", telemetryPersistence == null ? 0L : telemetryPersistence.getWrittenCount());
        persistence.put("droppedTelemetry", telemetryPersistence == null ? 0L : telemetryPersistence.getDroppedCount());
        persistence.put("queuedTelemetry", telemetryPersistence == null ? 0 : telemetryPersistence.getQueueSize());
        persistence.put("writtenCommand", commandPersistence == null ? 0L : commandPersistence.getWrittenCount());
        persistence.put("droppedCommand", commandPersistence == null ? 0L : commandPersistence.getDroppedCount());
        persistence.put("writtenAudit", jdbcAuditService == null ? 0L : jdbcAuditService.getWrittenCount());
        persistence.put("droppedAudit", jdbcAuditService == null ? 0L : jdbcAuditService.getDroppedCount());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("serverTime", now);
        body.put("lastTelemetryAt", runtimeState.getLastTelemetryAt());
        body.put("links", links);
        body.put("latestTelemetry", latest);
        body.put("latestAssessment", assessment);
        body.put("gateMetrics", gateMetrics);
        body.put("latestInterlock", runtimeState.getLatestInterlock());
        body.put("lastDeviceEvent", runtimeState.getLastDeviceEvent());
        body.put("latestLlmReview", llmEscalationService == null ? null : llmEscalationService.getLatestReview());
        body.put("assistantSummary", llmAssistantService == null ? null : llmAssistantService.getDashboardSummary());
        body.put("targets", targets);
        body.put("operatingPoint", operatingPoint);
        body.put("persistenceStats", persistence);
        return body;
    }

    /** 运行时切换自动闭环下发开关，并写入审计记录。 */
    @PostMapping("/auto-command")
    public Map<String, Object> toggleAutoCommand(@RequestBody Map<String, Object> request) {
        boolean enabled = Boolean.TRUE.equals(request.get("enabled"));
        pipelineProperties.setAutoCommandEnabled(enabled);
        auditService.record(new AuditEvent("config_change", "edge", "auto_command",
                "{\"autoCommandEnabled\":" + enabled + "}", System.currentTimeMillis()));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("autoCommandEnabled", pipelineProperties.isAutoCommandEnabled());
        return body;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
