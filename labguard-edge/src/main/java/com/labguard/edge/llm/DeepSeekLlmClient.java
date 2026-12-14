package com.labguard.edge.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.assess.Assessment;
import com.labguard.edge.domain.EnvTargets;
import com.labguard.edge.domain.Telemetry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * DeepSeek / OpenAI 兼容 Chat Completions 客户端。
 *
 * <p>严格复用边缘侧 {@code BuildStateText.build} 产出的唯一化状态文本，禁止重新内联拼装传感文本；
 * 要求云端返回严格结构化 JSON，并在解析阶段清理可能的 markdown 代码块或思维链标签，同时对三路目标做 0~100 安全截断。
 */
@Component
public class DeepSeekLlmClient {

    private static final String SYSTEM_PROMPT = "你是 LabGuard 实验室环境云端复核专家。"
            + "边缘侧小模型在置信度不足或代价受限时将异常升级给你复核。"
            + "请严格基于给定的结构化状态文本、当前执行器状态与安全边界，只返回一个合法 JSON 对象，字段必须完整："
            + "{\"diagnosis\":\"一句话中文根因判断\","
            + "\"risk_level\":\"LOW|MEDIUM|HIGH|CRITICAL\","
            + "\"recommended_action\":\"SET|STOP|NOOP\","
            + "\"window_pct\":0,\"fan_pct\":0,\"light_pct\":0,"
            + "\"reasoning\":\"简要中文处置建议与安全说明\"}。"
            + "硬约束：1) window_pct/fan_pct/light_pct 必须为 0~100 整数；"
            + "2) 烟雾浓度 >= 50% 或 safety=estop 时严禁建议开启加热/照明，优先 STOP 或保持观察并提示现场排查；"
            + "3) 温度偏高/湿度偏高优先建议开窗与排风，光照偏低建议补光，不要输出 JSON 以外的任何文字。";

    private final LlmProperties properties;
    private final ObjectMapper mapper;
    private final RestTemplate restTemplate;

    @Autowired
    public DeepSeekLlmClient(LlmProperties properties, ObjectMapper mapper) {
        this(properties, mapper, createRestTemplate(properties.getTimeoutMillis()));
    }

    DeepSeekLlmClient(LlmProperties properties, ObjectMapper mapper, RestTemplate restTemplate) {
        this.properties = properties;
        this.mapper = mapper;
        this.restTemplate = restTemplate;
    }

    private static RestTemplate createRestTemplate(int timeoutMillis) {
        int safeTimeout = Math.max(1000, timeoutMillis);
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Math.min(5000, safeTimeout));
        factory.setReadTimeout(safeTimeout);
        return new RestTemplate(factory);
    }

    /** 调用 DeepSeek / ModelArts MaaS 完成一次结构化复核，异常直接抛出由上层降级记录。 */
    public LlmReviewRecord review(Telemetry telemetry, Assessment assessment, EnvTargets targets,
                                  LlmReviewRecord targetRecord) throws Exception {
        if (!properties.isConfigured()) {
            throw new IllegalStateException("未配置 LABGUARD_LLM_API_KEY");
        }
        String userPrompt = buildUserPrompt(telemetry, assessment, targets);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", properties.getModel());
        payload.put("temperature", properties.getTemperature());
        payload.put("max_tokens", properties.getMaxTokens());
        Map<String, Object> responseFormat = new LinkedHashMap<>();
        responseFormat.put("type", "json_object");
        payload.put("response_format", responseFormat);

        Map<String, String> sysMsg = new LinkedHashMap<>();
        sysMsg.put("role", "system");
        sysMsg.put("content", SYSTEM_PROMPT);
        Map<String, String> userMsg = new LinkedHashMap<>();
        userMsg.put("role", "user");
        userMsg.put("content", userPrompt);
        payload.put("messages", Arrays.asList(sysMsg, userMsg));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(properties.getApiKey().trim());

        long start = System.currentTimeMillis();
        String rawResponse = restTemplate.postForObject(
                properties.resolveChatCompletionsUrl(),
                new HttpEntity<>(payload, headers),
                String.class);
        targetRecord.setLatencyMs(System.currentTimeMillis() - start);

        if (rawResponse == null || rawResponse.trim().isEmpty()) {
            throw new IllegalStateException("大模型返回空响应");
        }
        JsonNode root = mapper.readTree(rawResponse);
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            throw new IllegalStateException("大模型响应缺少 choices 字段");
        }
        String content = choices.get(0).path("message").path("content").asText("");
        applyStructuredContent(content, targetRecord);
        return targetRecord;
    }

    /**
     * 调用 DeepSeek / ModelArts MaaS 执行带系统提示词与多轮上下文的对话/盯盘指令解析。
     */
    public LlmChatResult chat(String systemPrompt, List<Map<String, String>> historyMessages,
                              String userMessage) throws Exception {
        if (!properties.isConfigured()) {
            throw new IllegalStateException("未配置 LABGUARD_LLM_API_KEY");
        }

        List<Map<String, String>> messages = new ArrayList<>();
        Map<String, String> sysMsg = new LinkedHashMap<>();
        sysMsg.put("role", "system");
        sysMsg.put("content", systemPrompt == null ? "" : systemPrompt);
        messages.add(sysMsg);

        if (historyMessages != null) {
            for (Map<String, String> turn : historyMessages) {
                if (turn != null && turn.get("role") != null && turn.get("content") != null) {
                    messages.add(turn);
                }
            }
        }

        Map<String, String> userMsg = new LinkedHashMap<>();
        userMsg.put("role", "user");
        userMsg.put("content", userMessage == null ? "" : userMessage);
        messages.add(userMsg);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", properties.getModel());
        payload.put("temperature", properties.getChatTemperature());
        payload.put("max_tokens", properties.getChatMaxTokens());
        Map<String, Object> responseFormat = new LinkedHashMap<>();
        responseFormat.put("type", "json_object");
        payload.put("response_format", responseFormat);
        payload.put("messages", messages);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(properties.getApiKey().trim());

        long start = System.currentTimeMillis();
        String rawResponse = restTemplate.postForObject(
                properties.resolveChatCompletionsUrl(),
                new HttpEntity<>(payload, headers),
                String.class);
        long latencyMs = System.currentTimeMillis() - start;

        if (rawResponse == null || rawResponse.trim().isEmpty()) {
            throw new IllegalStateException("大模型返回空响应");
        }
        JsonNode root = mapper.readTree(rawResponse);
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            throw new IllegalStateException("大模型响应缺少 choices 字段");
        }
        String content = choices.get(0).path("message").path("content").asText("");
        LlmChatResult result = parseChatResponse(content);
        result.setLatencyMs(latencyMs);
        return result;
    }

    LlmChatResult parseChatResponse(String content) {
        LlmChatResult result = new LlmChatResult();
        String cleaned = content == null ? "" : content.replaceAll("(?s)<think>.*?</think>", "").trim();
        String json = extractJsonObject(cleaned);
        try {
            JsonNode parsed = mapper.readTree(json);
            if (parsed == null || !parsed.isObject()) {
                result.setReply(cleaned.isEmpty() ? "已收到指令，但模型未返回有效文本。" : cleaned);
                return result;
            }
            result.setReply(textOrDefault(parsed, "reply",
                    cleaned.isEmpty() ? "已完成分析。" : cleaned));
            JsonNode riskNode = parsed.get("risk_level");
            if (riskNode != null && !riskNode.isNull() && !riskNode.asText("").trim().isEmpty()) {
                result.setRiskLevel(normalizeRiskLevel(riskNode.asText()));
            }
            result.setClearAllRules(parsed.path("clear_all_watch_rules").asBoolean(false));

            JsonNode removeNode = parsed.path("watch_rule_ids_to_remove");
            if (removeNode.isArray()) {
                List<String> removes = new ArrayList<>();
                for (JsonNode item : removeNode) {
                    String id = item.asText("").trim();
                    if (!id.isEmpty()) {
                        removes.add(id);
                    }
                }
                result.setRuleIdsToRemove(removes);
            }

            JsonNode addNode = parsed.path("watch_rules_to_add");
            if (addNode.isArray()) {
                List<WatchRule> added = new ArrayList<>();
                for (JsonNode item : addNode) {
                    WatchRule parsedRule = parseWatchRule(item);
                    if (parsedRule != null) {
                        added.add(parsedRule);
                    }
                }
                result.setRulesToAdd(added);
            }

            JsonNode actionNode = parsed.get("suggested_action");
            if (actionNode != null && actionNode.isObject()) {
                String action = normalizeAction(textOrDefault(actionNode, "action", "NOOP"));
                if ("SET".equals(action) || "STOP".equals(action)) {
                    LlmSuggestedAction suggested = new LlmSuggestedAction();
                    suggested.setAction(action);
                    if ("SET".equals(action)) {
                        suggested.setWindowPct(clampPct(actionNode.path("window_pct").asInt(0)));
                        suggested.setFanPct(clampPct(actionNode.path("fan_pct").asInt(0)));
                        suggested.setLightPct(clampPct(actionNode.path("light_pct").asInt(0)));
                    } else {
                        suggested.setWindowPct(0);
                        suggested.setFanPct(0);
                        suggested.setLightPct(0);
                    }
                    suggested.setReason(textOrDefault(actionNode, "reason", "DeepSeek 对话建议"));
                    suggested.setStatus(LlmReviewStatus.PENDING);
                    result.setSuggestedAction(suggested);
                }
            }
            return result;
        } catch (Exception ignored) {
            result.setReply(cleaned.isEmpty() ? "模型返回内容无法解析，请重试。" : cleaned);
            return result;
        }
    }

    private static WatchRule parseWatchRule(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        String metric = WatchRule.normalizeMetric(node.path("metric").asText(""));
        String operator = WatchRule.normalizeOperator(node.path("operator").asText(""));
        JsonNode thresholdNode = node.get("threshold");
        if (metric == null || operator == null || thresholdNode == null || !thresholdNode.isNumber()) {
            return null;
        }
        double threshold = thresholdNode.asDouble(Double.NaN);
        if (Double.isNaN(threshold) || Double.isInfinite(threshold)) {
            return null;
        }
        if ("temp_c".equals(metric) && (threshold < -20.0 || threshold > 80.0)) {
            return null;
        }
        if (!"temp_c".equals(metric) && (threshold < 0.0 || threshold > 100.0)) {
            return null;
        }
        WatchRule rule = new WatchRule();
        rule.setMetric(metric);
        rule.setOperator(operator);
        rule.setThreshold(Math.round(threshold * 100.0) / 100.0);
        rule.setSeverity(WatchRule.normalizeSeverity(node.path("severity").asText("WARN")));
        int cooldown = node.path("cooldown_sec").asInt(60);
        rule.setCooldownSec(Math.max(10, Math.min(3600, cooldown)));
        String defaultName = WatchRule.metricLabel(metric) + WatchRule.operatorSymbol(operator)
                + WatchRule.formatThreshold(metric, rule.getThreshold()) + WatchRule.metricUnit(metric);
        rule.setName(textOrDefault(node, "name", defaultName));
        rule.setAdvice(textOrDefault(node, "advice", "触发自定义盯盘阈值，请关注实验室状态"));
        rule.setEnabled(true);
        return rule;
    }

    String buildUserPrompt(Telemetry telemetry, Assessment assessment, EnvTargets targets) {
        StringBuilder sb = new StringBuilder(384);
        sb.append("【唯一化环境状态文本】\n").append(assessment.getStateText()).append("\n\n");
        sb.append("【边缘评估与门控摘要】\n")
                .append("action=").append(assessment.getAction())
                .append(", degradeRisk=").append(assessment.getDegradeRisk())
                .append(", confidence=").append(assessment.getConfidence())
                .append(", urgency=").append(assessment.getUrgency()).append("\n");
        if (assessment.getReasons() != null && !assessment.getReasons().isEmpty()) {
            sb.append("reasons=").append(String.join("；", assessment.getReasons())).append("\n");
        }
        if (telemetry != null) {
            sb.append("\n【当前硬件执行器与安全态】\n")
                    .append("window_pct=").append(fmtActuator(telemetry.windowPct))
                    .append(", fan_pct=").append(fmtActuator(telemetry.fanPct))
                    .append(", light_pct=").append(fmtActuator(telemetry.lightPct))
                    .append(", safety=").append(telemetry.safety == null ? "ok" : telemetry.safety).append("\n");
        }
        if (targets != null) {
            sb.append("\n【目标区间与硬联锁】\n")
                    .append("温度[").append(targets.tempMin).append(",").append(targets.tempMax).append("]°C, ")
                    .append("湿度[").append(targets.humidityMin).append(",").append(targets.humidityMax).append("]%, ")
                    .append("亮度[").append(targets.luxMin).append(",").append(targets.luxMax).append("]%, ")
                    .append("烟雾硬联锁>=").append(targets.smokeThresholdPpm).append("%");
        }
        return sb.toString();
    }

    void applyStructuredContent(String content, LlmReviewRecord record) throws Exception {
        String json = extractJsonObject(content);
        JsonNode parsed = mapper.readTree(json);

        String diagnosis = textOrDefault(parsed, "diagnosis", "云端复核完成，请人工核对环境状态");
        String riskLevel = normalizeRiskLevel(textOrDefault(parsed, "risk_level", "MEDIUM"));
        String action = normalizeAction(textOrDefault(parsed, "recommended_action", "NOOP"));
        String reasoning = textOrDefault(parsed, "reasoning", diagnosis);

        record.setDiagnosis(diagnosis);
        record.setRiskLevel(riskLevel);
        record.setRecommendedAction(action);
        record.setReasoning(reasoning);
        if ("SET".equals(action)) {
            record.setWindowPct(clampPct(parsed.path("window_pct").asInt(0)));
            record.setFanPct(clampPct(parsed.path("fan_pct").asInt(0)));
            record.setLightPct(clampPct(parsed.path("light_pct").asInt(0)));
        } else if ("STOP".equals(action)) {
            record.setWindowPct(0);
            record.setFanPct(0);
            record.setLightPct(0);
        } else {
            record.setWindowPct(null);
            record.setFanPct(null);
            record.setLightPct(null);
        }
    }

    /** 清理 DeepSeek-R1 思维链标签或 markdown 代码块，提取最外层 JSON 对象。 */
    static String extractJsonObject(String raw) {
        if (raw == null) {
            return "{}";
        }
        String text = raw.replaceAll("(?s)<think>.*?</think>", "").trim();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }

    private static String normalizeAction(String raw) {
        String upper = raw == null ? "NOOP" : raw.trim().toUpperCase(Locale.ROOT);
        if ("SET".equals(upper) || "STOP".equals(upper) || "NOOP".equals(upper)) {
            return upper;
        }
        return "NOOP";
    }

    private static String normalizeRiskLevel(String raw) {
        String upper = raw == null ? "MEDIUM" : raw.trim().toUpperCase(Locale.ROOT);
        if ("LOW".equals(upper) || "MEDIUM".equals(upper) || "HIGH".equals(upper) || "CRITICAL".equals(upper)) {
            return upper;
        }
        return "MEDIUM";
    }

    private static int clampPct(int v) {
        return Math.max(0, Math.min(100, v));
    }

    private static String fmtActuator(double v) {
        return Telemetry.missing(v) ? "未知" : String.valueOf((int) Math.round(v));
    }

    private static String textOrDefault(JsonNode node, String field, String fallback) {
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return fallback;
        }
        String text = v.asText().trim();
        return text.isEmpty() ? fallback : text;
    }
}
