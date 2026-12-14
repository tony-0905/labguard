package com.labguard.edge.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.assess.Assessment;
import com.labguard.edge.audit.AuditEvent;
import com.labguard.edge.audit.AuditService;
import com.labguard.edge.command.CommandRequest;
import com.labguard.edge.command.CommandResult;
import com.labguard.edge.command.CommandService;
import com.labguard.edge.domain.EnvTargets;
import com.labguard.edge.domain.Telemetry;
import com.labguard.edge.feature.BuildStateText;
import com.labguard.edge.runtime.EdgeRuntimeState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Service;
import org.springframework.util.StreamUtils;

import javax.annotation.PreDestroy;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * DeepSeek 对话控制与边缘自定义盯盘协同服务。
 *
 * <p>核心云边协同设计：
 * <ul>
 *   <li>系统提示词注入：加载 {@code prompts/deepseek-labguard-system.txt} 基础提示词，并在每次请求动态注入
 *       {@link BuildStateText} 唯一化状态文本、Laya 边缘决策门控态、当前活跃盯盘规则与可选附加守则；</li>
 *   <li>意图下沉边缘盯盘：用户以自然语言下达监控阈值，DeepSeek 编译为结构化 {@link WatchRule} 后由边缘侧在每帧遥测
 *       纯内存毫秒级巡检（零 token 消耗、绝不阻塞 {@code SafetyInterlock} 或 MQTT 回调）；</li>
 *   <li>越界秒级通知 + 按需云端研判：规则触发后立即生成边缘预警并写入审计库，同时按冷却间隔异步唤醒 DeepSeek 生成处置建议；</li>
 *   <li>安全闭环：所有由对话或主动预警给出的执行器建议均需人工一键采纳并经急停态校验后由 {@link CommandService} 安全下发。</li>
 * </ul>
 */
@Service
public class LlmAssistantService {

    private static final Logger log = LoggerFactory.getLogger(LlmAssistantService.class);
    private static final int MAX_MESSAGES = 60;
    private static final int MAX_RULES = 20;
    private static final int MAX_ALERTS = 30;
    private static final int MAX_HISTORY_TURNS = 8;

    private static final String FALLBACK_SYSTEM_PROMPT =
            "你是 LabGuard 实验室环境云边协同 AI 助手，协同边缘侧 Laya 模型与 ESP32/STM32 v1.1 硬件。"
                    + "请严格返回 JSON：{\"reply\":\"中文回复\",\"risk_level\":\"LOW|MEDIUM|HIGH|CRITICAL\","
                    + "\"watch_rules_to_add\":[],\"watch_rule_ids_to_remove\":[],\"clear_all_watch_rules\":false,"
                    + "\"suggested_action\":null}。严禁违背硬件 50% 烟雾联锁与急停红线。";

    private final LlmProperties properties;
    private final DeepSeekLlmClient client;
    private final EdgeRuntimeState runtimeState;
    private final EnvTargets targets;
    private final CommandService commandService;
    private final AuditService auditService;
    private final ObjectMapper mapper;
    private final String baseSystemPrompt;

    private final Object stateLock = new Object();
    private final List<LlmChatMessage> messages = new ArrayList<>();
    private final LinkedHashMap<String, WatchRule> rules = new LinkedHashMap<>();
    private final List<WatchAlert> alerts = new ArrayList<>();
    private volatile String extraSystemPrompt;

    private final AtomicBoolean chatInFlight = new AtomicBoolean(false);
    private final AtomicBoolean alertLlmInFlight = new AtomicBoolean(false);
    private final AtomicLong stateVersion = new AtomicLong(1L);
    private volatile long lastAlertLlmMillis;

    private final ExecutorService watchAlertExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "labguard-llm-watch-notifier");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public LlmAssistantService(LlmProperties properties,
                               DeepSeekLlmClient client,
                               EdgeRuntimeState runtimeState,
                               EnvTargets targets,
                               CommandService commandService,
                               AuditService auditService,
                               ObjectMapper mapper,
                               ResourceLoader resourceLoader) {
        this.properties = properties;
        this.client = client;
        this.runtimeState = runtimeState;
        this.targets = targets;
        this.commandService = commandService;
        this.auditService = auditService;
        this.mapper = mapper;
        this.baseSystemPrompt = loadBasePrompt(resourceLoader, properties.getSystemPromptPath());
        this.extraSystemPrompt = properties.getExtraSystemPrompt() == null ? "" : properties.getExtraSystemPrompt().trim();
    }

    public LlmAssistantService(LlmProperties properties,
                               DeepSeekLlmClient client,
                               EdgeRuntimeState runtimeState,
                               EnvTargets targets,
                               CommandService commandService,
                               AuditService auditService,
                               ObjectMapper mapper) {
        this(properties, client, runtimeState, targets, commandService, auditService, mapper,
                new DefaultResourceLoader());
    }

    private static String loadBasePrompt(ResourceLoader loader, String path) {
        if (loader != null && path != null && !path.trim().isEmpty()) {
            try {
                Resource resource = loader.getResource(path.trim());
                if (resource.exists()) {
                    try (InputStream in = resource.getInputStream()) {
                        String text = StreamUtils.copyToString(in, StandardCharsets.UTF_8).trim();
                        if (!text.isEmpty()) {
                            return text;
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("加载 DeepSeek 系统提示词文件失败（{}），回退内置提示词：{}", path, e.getMessage());
            }
        }
        return FALLBACK_SYSTEM_PROMPT;
    }

    /** 发送自然语言消息给 DeepSeek（注入完整系统提示词 + 实时环境快照 + 活跃盯盘规则 + 多轮历史）。 */
    public Map<String, Object> chat(String rawMessage) {
        String text = rawMessage == null ? "" : rawMessage.trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("请输入要发送给 DeepSeek 的内容");
        }
        if (text.length() > 1200) {
            throw new IllegalArgumentException("单次输入请控制在 1200 字以内");
        }
        if (!properties.isEnabled()) {
            throw new IllegalStateException("云端大模型未启用（请设置 LABGUARD_LLM_ENABLED=true）");
        }
        if (!properties.isConfigured()) {
            throw new IllegalStateException("未配置 DeepSeek API Key（请配置 .env.local 或 LABGUARD_LLM_API_KEY）");
        }
        if (!chatInFlight.compareAndSet(false, true)) {
            throw new IllegalStateException("DeepSeek 正在回复上一条指令，请稍候");
        }

        long now = System.currentTimeMillis();
        LlmChatMessage userMsg = new LlmChatMessage();
        userMsg.setId(newId("msg-"));
        userMsg.setRole("user");
        userMsg.setContent(text);
        userMsg.setCreatedAt(now);

        List<Map<String, String>> history;
        String systemPrompt;
        synchronized (stateLock) {
            history = buildHistoryForModel();
            systemPrompt = buildInjectedSystemPrompt(
                    runtimeState.getLatestTelemetry(), runtimeState.getLatestAssessment());
            appendMessageLocked(userMsg);
        }

        LlmChatMessage replyMsg = new LlmChatMessage();
        replyMsg.setId(newId("msg-"));
        replyMsg.setRole("assistant");
        replyMsg.setModel(properties.getModel());
        replyMsg.setCreatedAt(System.currentTimeMillis());

        try {
            LlmChatResult result = client.chat(systemPrompt, history, text);
            replyMsg.setContent(result.getReply());
            replyMsg.setRiskLevel(result.getRiskLevel());
            replyMsg.setLatencyMs(result.getLatencyMs());
            replyMsg.setSuggestedAction(result.getSuggestedAction());

            List<WatchRule> added = new ArrayList<>();
            List<String> removed = new ArrayList<>();
            boolean clearedAll = false;

            synchronized (stateLock) {
                if (result.isClearAllRules() && !rules.isEmpty()) {
                    removed.addAll(rules.keySet());
                    rules.clear();
                    clearedAll = true;
                }
                if (result.getRuleIdsToRemove() != null) {
                    for (String id : result.getRuleIdsToRemove()) {
                        if (rules.remove(id) != null && !removed.contains(id)) {
                            removed.add(id);
                        }
                    }
                }
                if (result.getRulesToAdd() != null) {
                    for (WatchRule candidate : result.getRulesToAdd()) {
                        WatchRule saved = upsertRuleLocked(candidate);
                        if (saved != null) {
                            added.add(copyRule(saved));
                        }
                    }
                }
                replyMsg.setAddedRules(added);
                replyMsg.setRemovedRuleIds(removed);
                replyMsg.setClearedAllRules(clearedAll);
                replyMsg.setCreatedAt(System.currentTimeMillis());
                appendMessageLocked(replyMsg);
            }

            auditChat("llm_chat", userMsg, replyMsg);
            if (!added.isEmpty() || !removed.isEmpty() || clearedAll) {
                auditSimple("watch_rule_update", "llm-chat", mapOf(
                        "added", added, "removedIds", removed, "clearedAll", clearedAll));
            }
            log.info("DeepSeek 对话完成：latency={}ms addedRules={} removedRules={} suggestedAction={}",
                    replyMsg.getLatencyMs(), added.size(), removed.size(),
                    replyMsg.getSuggestedAction() == null ? "NONE" : replyMsg.getSuggestedAction().getAction());
        } catch (Exception e) {
            replyMsg.setError(e.getMessage());
            replyMsg.setContent("云端 DeepSeek 调用失败（已降级，不影响本地边缘安全与盯盘巡检）：" + e.getMessage());
            replyMsg.setCreatedAt(System.currentTimeMillis());
            synchronized (stateLock) {
                appendMessageLocked(replyMsg);
            }
            auditChat("llm_chat_error", userMsg, replyMsg);
            log.warn("DeepSeek 对话调用失败：{}", e.getMessage());
        } finally {
            chatInFlight.set(false);
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("userMessage", userMsg);
        resp.put("assistantMessage", replyMsg);
        resp.put("state", getState());
        return resp;
    }

    /**
     * 每帧遥测进入流水线后在异步评估线程执行的毫秒级边缘盯盘巡检（零 IO、零阻塞）。
     * 越界时立即写入边缘通知与审计，并在冷却允许时异步唤醒 DeepSeek 追加处置建议。
     */
    public List<WatchAlert> evaluateTelemetry(Telemetry telemetry, Assessment assessment) {
        if (telemetry == null) {
            return Collections.emptyList();
        }
        long now = System.currentTimeMillis();
        List<WatchAlert> triggered = new ArrayList<>();

        synchronized (stateLock) {
            if (rules.isEmpty()) {
                return Collections.emptyList();
            }
            boolean stateChanged = false;
            for (WatchRule rule : rules.values()) {
                Double observed = rule.extractValue(telemetry);
                if (observed == null) {
                    continue;
                }
                double rounded = Math.round(observed * 100.0) / 100.0;
                boolean prevBreached = rule.isCurrentlyBreached();
                boolean breached = rule.isEnabled() && rule.matches(rounded);
                rule.setLastObservedValue(rounded);
                rule.setCurrentlyBreached(breached);
                if (prevBreached != breached) {
                    stateChanged = true;
                }
                if (!breached) {
                    continue;
                }
                long cooldownMs = Math.max(10L, rule.getCooldownSec()) * 1000L;
                if (rule.getLastTriggeredAt() > 0 && now - rule.getLastTriggeredAt() < cooldownMs) {
                    continue;
                }
                rule.setLastTriggeredAt(now);
                rule.setTriggerCount(rule.getTriggerCount() + 1);

                WatchAlert alert = new WatchAlert();
                alert.setId(newId("alert-"));
                alert.setRuleId(rule.getId());
                alert.setRuleName(rule.getName());
                alert.setMetric(rule.getMetric());
                alert.setOperator(rule.getOperator());
                alert.setThreshold(rule.getThreshold());
                alert.setObservedValue(rounded);
                alert.setSeverity(rule.getSeverity());
                alert.setAdvice(rule.getAdvice());
                alert.setTelemetrySeq(telemetry.seq);
                alert.setCreatedAt(now);
                alert.setAcknowledged(false);
                alert.setMessage(String.format(Locale.ROOT,
                        "自定义盯盘「%s」触发：%s当前 %s%s（阈值 %s %s%s）",
                        rule.getName(),
                        WatchRule.metricLabel(rule.getMetric()),
                        WatchRule.formatThreshold(rule.getMetric(), rounded),
                        WatchRule.metricUnit(rule.getMetric()),
                        WatchRule.operatorSymbol(rule.getOperator()),
                        WatchRule.formatThreshold(rule.getMetric(), rule.getThreshold()),
                        WatchRule.metricUnit(rule.getMetric())));

                alerts.add(0, alert);
                while (alerts.size() > MAX_ALERTS) {
                    alerts.remove(alerts.size() - 1);
                }

                LlmChatMessage notice = new LlmChatMessage();
                notice.setId(newId("msg-"));
                notice.setRole("alert");
                notice.setRiskLevel("CRITICAL".equals(rule.getSeverity()) ? "HIGH" : "MEDIUM");
                notice.setContent(alert.getMessage()
                        + (alert.getAdvice() != null && !alert.getAdvice().isEmpty()
                                ? "。预设提醒：" + alert.getAdvice() : ""));
                notice.setAlert(alert);
                notice.setCreatedAt(now);
                appendMessageLocked(notice);

                triggered.add(alert);
                stateChanged = true;
            }
            if (stateChanged) {
                stateVersion.incrementAndGet();
            }
        }

        if (!triggered.isEmpty()) {
            for (WatchAlert alert : triggered) {
                auditSimple("watch_alert", alert.getRuleId(), alert);
                log.warn("边缘自定义盯盘触发：{} (seq={})", alert.getMessage(), alert.getTelemetrySeq());
            }
            maybeTriggerProactiveLlmNotice(triggered, telemetry, assessment);
        }
        return triggered;
    }

    private void maybeTriggerProactiveLlmNotice(List<WatchAlert> triggered,
                                                Telemetry telemetry,
                                                Assessment assessment) {
        if (!properties.isEnabled() || !properties.isConfigured()) {
            return;
        }
        long now = System.currentTimeMillis();
        long cooldownMs = Math.max(10L, properties.getWatchAlertLlmCooldownSeconds()) * 1000L;
        if (lastAlertLlmMillis > 0 && now - lastAlertLlmMillis < cooldownMs) {
            return;
        }
        if (!alertLlmInFlight.compareAndSet(false, true)) {
            return;
        }
        lastAlertLlmMillis = now;
        List<WatchAlert> snapshotAlerts = new ArrayList<>(triggered);
        watchAlertExecutor.submit(() -> {
            try {
                String systemPrompt;
                synchronized (stateLock) {
                    systemPrompt = buildInjectedSystemPrompt(telemetry, assessment);
                }
                StringBuilder prompt = new StringBuilder(256);
                prompt.append("【系统自动通知 · 边缘自定义盯盘规则已触发】\n");
                for (WatchAlert a : snapshotAlerts) {
                    prompt.append("- ").append(a.getMessage());
                    if (a.getAdvice() != null && !a.getAdvice().isEmpty()) {
                        prompt.append("（备注：").append(a.getAdvice()).append("）");
                    }
                    prompt.append("\n");
                }
                prompt.append("请结合实时环境状态文本与当前执行器开度，在 reply 中用 1~2 句简洁中文向管理员主动汇报风险与处置建议；"
                        + "如需调节设备请在 suggested_action 给出三路目标，不要重复添加或删除规则。");

                LlmChatResult res = client.chat(systemPrompt, Collections.emptyList(), prompt.toString());
                LlmChatMessage aiMsg = new LlmChatMessage();
                aiMsg.setId(newId("msg-"));
                aiMsg.setRole("assistant");
                aiMsg.setModel(properties.getModel());
                aiMsg.setRiskLevel(res.getRiskLevel() == null ? "MEDIUM" : res.getRiskLevel());
                aiMsg.setContent("【盯盘主动研判】" + res.getReply());
                aiMsg.setLatencyMs(res.getLatencyMs());
                aiMsg.setSuggestedAction(res.getSuggestedAction());
                aiMsg.setAlert(snapshotAlerts.get(0));
                aiMsg.setCreatedAt(System.currentTimeMillis());

                synchronized (stateLock) {
                    appendMessageLocked(aiMsg);
                }
                auditSimple("watch_alert_llm", properties.getModel(), aiMsg);
            } catch (Exception e) {
                log.warn("盯盘触发后 DeepSeek 主动研判失败（已降级，边缘通知已送达）：{}", e.getMessage());
            } finally {
                alertLlmInFlight.set(false);
            }
        });
    }

    /** 人工一键采纳对话或主动预警消息中的执行器建议。 */
    public Map<String, Object> adoptChatAction(String messageId) {
        LlmChatMessage target;
        LlmSuggestedAction suggested;
        synchronized (stateLock) {
            target = findMessageLocked(messageId);
            if (target == null || target.getSuggestedAction() == null) {
                throw new IllegalArgumentException("未找到可采纳的建议消息：" + messageId);
            }
            suggested = target.getSuggestedAction();
            if (suggested.getStatus() == LlmReviewStatus.ADOPTED) {
                throw new IllegalStateException("该建议已经采纳执行");
            }
        }

        Telemetry latest = runtimeState.getLatestTelemetry();
        String action = suggested.getAction();
        if ("SET".equalsIgnoreCase(action) && latest != null && latest.isEmergencyStop()) {
            throw new IllegalStateException("硬件现场物理急停（safety=estop）已锁存，禁止采纳并下发 SET 指令");
        }

        CommandResult commandResult = null;
        if ("SET".equalsIgnoreCase(action)) {
            CommandRequest req = new CommandRequest();
            req.setOp("set");
            req.setWindowPct(suggested.getWindowPct() == null ? 0 : suggested.getWindowPct());
            req.setFanPct(suggested.getFanPct() == null ? 0 : suggested.getFanPct());
            req.setLightPct(suggested.getLightPct() == null ? 0 : suggested.getLightPct());
            req.setReason("llm_chat_adopt:" + messageId);
            commandResult = commandService.send(req);
            if (!commandResult.isPublished()) {
                throw new IllegalStateException("采纳下发未成功：" + commandResult.getMessage());
            }
            suggested.setAdoptedCommandId(commandResult.getCommand().getId());
        } else if ("STOP".equalsIgnoreCase(action)) {
            CommandRequest req = new CommandRequest();
            req.setOp("stop");
            req.setReason("llm_chat_adopt:" + messageId);
            commandResult = commandService.send(req);
            if (!commandResult.isPublished()) {
                throw new IllegalStateException("采纳急停下发未成功：" + commandResult.getMessage());
            }
            suggested.setAdoptedCommandId(commandResult.getCommand().getId());
        }

        synchronized (stateLock) {
            suggested.setStatus(LlmReviewStatus.ADOPTED);
            stateVersion.incrementAndGet();
        }
        auditSimple("llm_chat_adopt", messageId, mapOf("messageId", messageId, "suggestedAction", suggested));

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("message", target);
        resp.put("commandResult", commandResult);
        return resp;
    }

    /** 忽略对话消息中的建议动作。 */
    public LlmChatMessage dismissChatAction(String messageId) {
        LlmChatMessage target;
        synchronized (stateLock) {
            target = findMessageLocked(messageId);
            if (target == null || target.getSuggestedAction() == null) {
                throw new IllegalArgumentException("未找到可忽略的建议消息：" + messageId);
            }
            target.getSuggestedAction().setStatus(LlmReviewStatus.DISMISSED);
            stateVersion.incrementAndGet();
        }
        auditSimple("llm_chat_dismiss", messageId, mapOf("messageId", messageId));
        return target;
    }

    public WatchRule toggleRule(String ruleId, boolean enabled) {
        WatchRule saved;
        synchronized (stateLock) {
            WatchRule rule = rules.get(ruleId);
            if (rule == null) {
                throw new IllegalArgumentException("未找到盯盘规则：" + ruleId);
            }
            rule.setEnabled(enabled);
            if (!enabled) {
                rule.setCurrentlyBreached(false);
            }
            stateVersion.incrementAndGet();
            saved = copyRule(rule);
        }
        auditSimple("watch_rule_toggle", ruleId, saved);
        return saved;
    }

    public boolean deleteRule(String ruleId) {
        WatchRule removed;
        synchronized (stateLock) {
            removed = rules.remove(ruleId);
            if (removed != null) {
                stateVersion.incrementAndGet();
            }
        }
        if (removed == null) {
            throw new IllegalArgumentException("未找到盯盘规则：" + ruleId);
        }
        auditSimple("watch_rule_delete", ruleId, removed);
        return true;
    }

    public int clearAllRules() {
        int count;
        synchronized (stateLock) {
            count = rules.size();
            rules.clear();
            if (count > 0) {
                stateVersion.incrementAndGet();
            }
        }
        if (count > 0) {
            auditSimple("watch_rule_clear", "all", mapOf("clearedCount", count));
        }
        return count;
    }

    public int acknowledgeAlerts(String alertId) {
        int count = 0;
        synchronized (stateLock) {
            for (WatchAlert a : alerts) {
                if (!a.isAcknowledged() && (alertId == null || alertId.trim().isEmpty() || alertId.equals(a.getId()))) {
                    a.setAcknowledged(true);
                    count++;
                }
            }
            if (count > 0) {
                stateVersion.incrementAndGet();
            }
        }
        return count;
    }

    public void clearChatHistory() {
        synchronized (stateLock) {
            messages.clear();
            stateVersion.incrementAndGet();
        }
    }

    public List<WatchRule> listRules() {
        synchronized (stateLock) {
            List<WatchRule> copy = new ArrayList<>(rules.size());
            for (WatchRule r : rules.values()) {
                copy.add(copyRule(r));
            }
            return copy;
        }
    }

    public Map<String, Object> updateExtraSystemPrompt(String extra) {
        String clean = extra == null ? "" : extra.trim();
        if (clean.length() > 1500) {
            throw new IllegalArgumentException("附加系统提示词请控制在 1500 字以内");
        }
        synchronized (stateLock) {
            this.extraSystemPrompt = clean;
            stateVersion.incrementAndGet();
        }
        auditSimple("llm_system_prompt_update", "extra", mapOf("length", clean.length(), "extraPrompt", clean));
        return getSystemPromptInfo();
    }

    /** 供前端“系统提示词”弹窗检查当前完整注入内容（基础模板 + 附加守则 + 实时动态上下文）。 */
    public Map<String, Object> getSystemPromptInfo() {
        Telemetry latest = runtimeState.getLatestTelemetry();
        Assessment assessment = runtimeState.getLatestAssessment();
        String liveContext;
        String fullPrompt;
        synchronized (stateLock) {
            liveContext = buildLiveContextBlock(latest, assessment);
            fullPrompt = buildInjectedSystemPrompt(latest, assessment);
        }
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("promptPath", properties.getSystemPromptPath());
        info.put("basePrompt", baseSystemPrompt);
        info.put("extraPrompt", extraSystemPrompt);
        info.put("liveContextBlock", liveContext);
        info.put("fullPromptPreview", fullPrompt);
        return info;
    }

    /** 供 /api/dashboard/status 携带的轻量级摘要与版本号，减少无变更时的轮询负载。 */
    public Map<String, Object> getDashboardSummary() {
        int activeRules = 0;
        int breachedRules = 0;
        int unreadAlerts = 0;
        WatchAlert latestAlert = null;
        synchronized (stateLock) {
            for (WatchRule r : rules.values()) {
                if (r.isEnabled()) {
                    activeRules++;
                    if (r.isCurrentlyBreached()) {
                        breachedRules++;
                    }
                }
            }
            for (WatchAlert a : alerts) {
                if (!a.isAcknowledged()) {
                    unreadAlerts++;
                    if (latestAlert == null) {
                        latestAlert = a;
                    }
                }
            }
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("stateVersion", stateVersion.get());
        summary.put("activeRuleCount", activeRules);
        summary.put("totalRuleCount", rules.size());
        summary.put("breachedRuleCount", breachedRules);
        summary.put("unreadAlertCount", unreadAlerts);
        summary.put("latestUnreadAlert", latestAlert);
        summary.put("chatInFlight", chatInFlight.get());
        summary.put("alertLlmInFlight", alertLlmInFlight.get());
        return summary;
    }

    /** 返回完整助手状态（规则、消息、预警、摘要）。 */
    public Map<String, Object> getState() {
        List<WatchRule> ruleList;
        List<LlmChatMessage> messageList;
        List<WatchAlert> alertList;
        int unreadAlerts = 0;
        synchronized (stateLock) {
            ruleList = new ArrayList<>(rules.size());
            for (WatchRule r : rules.values()) {
                ruleList.add(copyRule(r));
            }
            messageList = new ArrayList<>(messages);
            alertList = new ArrayList<>(alerts);
            for (WatchAlert a : alerts) {
                if (!a.isAcknowledged()) {
                    unreadAlerts++;
                }
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("stateVersion", stateVersion.get());
        body.put("enabled", properties.isEnabled());
        body.put("configured", properties.isConfigured());
        body.put("model", properties.getModel());
        body.put("chatInFlight", chatInFlight.get());
        body.put("alertLlmInFlight", alertLlmInFlight.get());
        body.put("unreadAlertCount", unreadAlerts);
        body.put("rules", ruleList);
        body.put("messages", messageList);
        body.put("alerts", alertList);
        body.put("extraSystemPrompt", extraSystemPrompt);
        return body;
    }

    String buildInjectedSystemPrompt(Telemetry latest, Assessment assessment) {
        StringBuilder sb = new StringBuilder(1536);
        sb.append(baseSystemPrompt);
        if (extraSystemPrompt != null && !extraSystemPrompt.isEmpty()) {
            sb.append("\n\n【管理员附加自定义提示词（实时注入）】\n").append(extraSystemPrompt);
        }
        sb.append("\n\n").append(buildLiveContextBlock(latest, assessment));
        return sb.toString();
    }

    /**
     * 拼装动态注入上下文：遥测文本严格复用 {@link BuildStateText#build} 唯一化输出，禁止内联重写。
     */
    String buildLiveContextBlock(Telemetry latest, Assessment assessment) {
        StringBuilder sb = new StringBuilder(640);
        sb.append("【当前实验室实时态势快照（自动注入）】\n");
        if (assessment != null && assessment.getStateText() != null && !assessment.getStateText().isEmpty()) {
            sb.append("- BuildStateText 唯一化状态文本：").append(assessment.getStateText()).append("\n");
        } else if (latest != null) {
            sb.append("- BuildStateText 唯一化状态文本：")
                    .append(BuildStateText.build(latest, null, targets)).append("\n");
        } else {
            sb.append("- BuildStateText 唯一化状态文本：暂未收到硬件遥测帧\n");
        }

        if (latest != null) {
            sb.append("- 硬件执行器实测开度：window_pct=").append(fmtActuator(latest.windowPct))
                    .append("%, fan_pct=").append(fmtActuator(latest.fanPct))
                    .append("%, light_pct=").append(fmtActuator(latest.lightPct))
                    .append("%, safety=").append(latest.safety == null ? "ok" : latest.safety)
                    .append(", seq=").append(latest.seq == null ? "未知" : latest.seq).append("\n");
        }

        if (assessment != null) {
            sb.append(String.format(Locale.ROOT,
                    "- Laya 边缘评估决策：action=%s, degradeRisk=%.3f, confidence=%.3f, urgency=%.3f",
                    assessment.getAction(), assessment.getDegradeRisk(),
                    assessment.getConfidence(), assessment.getUrgency()));
            if (assessment.getReasons() != null && !assessment.getReasons().isEmpty()) {
                sb.append("（依据：").append(String.join("；", assessment.getReasons())).append("）");
            }
            sb.append("\n");
        }

        sb.append(String.format(Locale.ROOT,
                "- 系统默认目标区间：温度[%.1f, %.1f]°C，湿度[%.1f, %.1f]%%，相对亮度[%.1f, %.1f]%%，烟雾硬联锁>=%.1f%%\n",
                targets.tempMin, targets.tempMax, targets.humidityMin, targets.humidityMax,
                targets.luxMin, targets.luxMax, targets.smokeThresholdPpm));

        sb.append("\n【当前已生效边缘盯盘规则（共 ").append(rules.size()).append(" 条）】\n");
        if (rules.isEmpty()) {
            sb.append("- 无（等待管理员吩咐设置）\n");
        } else {
            for (WatchRule r : rules.values()) {
                sb.append("- id=").append(r.getId())
                        .append(" | 名称=").append(r.getName())
                        .append(" | 条件=").append(r.getConditionText())
                        .append(" | 级别=").append(r.getSeverity())
                        .append(" | 冷却=").append(r.getCooldownSec()).append("s")
                        .append(" | 状态=").append(r.isEnabled() ? (r.isCurrentlyBreached() ? "越界告警中" : "盯盘中") : "已暂停")
                        .append(" | 已触发=").append(r.getTriggerCount()).append("次\n");
            }
        }

        if (!alerts.isEmpty()) {
            sb.append("\n【最近盯盘预警（最多 3 条）】\n");
            int limit = Math.min(3, alerts.size());
            for (int i = 0; i < limit; i++) {
                WatchAlert a = alerts.get(i);
                sb.append("- ").append(a.getMessage())
                        .append(a.isAcknowledged() ? "（已阅）" : "（未阅）").append("\n");
            }
        }
        return sb.toString();
    }

    private List<Map<String, String>> buildHistoryForModel() {
        List<Map<String, String>> turns = new ArrayList<>();
        for (int i = messages.size() - 1; i >= 0 && turns.size() < MAX_HISTORY_TURNS; i--) {
            LlmChatMessage m = messages.get(i);
            if (m.getError() != null && !m.getError().isEmpty()) {
                continue;
            }
            if ("user".equals(m.getRole()) || "assistant".equals(m.getRole())) {
                Map<String, String> item = new LinkedHashMap<>();
                item.put("role", m.getRole());
                item.put("content", m.getContent());
                turns.add(item);
            }
        }
        Collections.reverse(turns);
        return turns;
    }

    private WatchRule upsertRuleLocked(WatchRule candidate) {
        if (candidate == null || candidate.getMetric() == null || candidate.getOperator() == null) {
            return null;
        }
        // 同指标同运算符同阈值做去重更新，避免重复挂多条等价规则
        for (WatchRule existing : rules.values()) {
            if (existing.getMetric().equals(candidate.getMetric())
                    && existing.getOperator().equals(candidate.getOperator())
                    && Math.abs(existing.getThreshold() - candidate.getThreshold()) < 1e-4) {
                existing.setName(candidate.getName());
                existing.setSeverity(candidate.getSeverity());
                existing.setCooldownSec(candidate.getCooldownSec());
                existing.setAdvice(candidate.getAdvice());
                existing.setEnabled(true);
                return existing;
            }
        }
        while (rules.size() >= MAX_RULES) {
            String oldestKey = rules.keySet().iterator().next();
            rules.remove(oldestKey);
        }
        candidate.setId(newId("watch-"));
        candidate.setCreatedAt(System.currentTimeMillis());
        candidate.setEnabled(true);
        rules.put(candidate.getId(), candidate);
        return candidate;
    }

    private void appendMessageLocked(LlmChatMessage msg) {
        messages.add(msg);
        while (messages.size() > MAX_MESSAGES) {
            messages.remove(0);
        }
        stateVersion.incrementAndGet();
    }

    private LlmChatMessage findMessageLocked(String messageId) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            LlmChatMessage m = messages.get(i);
            if (messageId.equals(m.getId())) {
                return m;
            }
        }
        return null;
    }

    private void auditChat(String eventType, LlmChatMessage userMsg, LlmChatMessage replyMsg) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("userMessage", userMsg.getContent());
        payload.put("reply", replyMsg.getContent());
        payload.put("riskLevel", replyMsg.getRiskLevel());
        payload.put("latencyMs", replyMsg.getLatencyMs());
        payload.put("addedRuleCount", replyMsg.getAddedRules().size());
        payload.put("removedRuleIds", replyMsg.getRemovedRuleIds());
        payload.put("suggestedAction", replyMsg.getSuggestedAction());
        payload.put("error", replyMsg.getError());
        auditSimple(eventType, properties.getModel(), payload);
    }

    private void auditSimple(String eventType, String module, Object payloadObj) {
        try {
            auditService.record(new AuditEvent(eventType, "cloud-llm", module,
                    mapper.writeValueAsString(payloadObj), System.currentTimeMillis()));
        } catch (Exception e) {
            log.warn("DeepSeek 助手审计写入失败：{}", e.getMessage());
        }
    }

    private static WatchRule copyRule(WatchRule r) {
        WatchRule c = new WatchRule();
        c.setId(r.getId());
        c.setName(r.getName());
        c.setMetric(r.getMetric());
        c.setOperator(r.getOperator());
        c.setThreshold(r.getThreshold());
        c.setSeverity(r.getSeverity());
        c.setCooldownSec(r.getCooldownSec());
        c.setAdvice(r.getAdvice());
        c.setEnabled(r.isEnabled());
        c.setCreatedAt(r.getCreatedAt());
        c.setLastTriggeredAt(r.getLastTriggeredAt());
        c.setTriggerCount(r.getTriggerCount());
        c.setLastObservedValue(r.getLastObservedValue());
        c.setCurrentlyBreached(r.isCurrentlyBreached());
        return c;
    }

    private static String newId(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private static String fmtActuator(double v) {
        return Telemetry.missing(v) ? "未知" : String.valueOf((int) Math.round(v));
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    @PreDestroy
    public void stop() {
        watchAlertExecutor.shutdownNow();
    }
}
