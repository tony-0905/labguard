package com.labguard.edge.api;

import com.labguard.edge.llm.LlmAssistantService;
import com.labguard.edge.llm.LlmChatMessage;
import com.labguard.edge.llm.LlmEscalationService;
import com.labguard.edge.llm.LlmReviewRecord;
import com.labguard.edge.llm.WatchRule;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 云端大语言模型（DeepSeek / 华为云 ModelArts MaaS）升级复核、对话控制与边缘自定义盯盘接口。
 */
@RestController
@RequestMapping("/api/llm")
public class LlmReviewController {

    private final LlmEscalationService llmService;
    private final LlmAssistantService assistantService;

    public LlmReviewController(LlmEscalationService llmService) {
        this.llmService = llmService;
        this.assistantService = null;
    }

    @Autowired
    public LlmReviewController(LlmEscalationService llmService,
                               ObjectProvider<LlmAssistantService> assistantProvider) {
        this.llmService = llmService;
        this.assistantService = assistantProvider == null ? null : assistantProvider.getIfAvailable();
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return llmService.getStatus();
    }

    @GetMapping("/reviews")
    public List<LlmReviewRecord> reviews(@RequestParam(defaultValue = "10") int limit) {
        return llmService.recentReviews(limit);
    }

    @PostMapping("/review")
    public LlmReviewRecord triggerReview(@RequestBody(required = false) AssessRequest request) {
        if (request == null) {
            return llmService.triggerManualReview(null, null);
        }
        return llmService.triggerManualReview(request.telemetry, request.previous);
    }

    @PostMapping("/reviews/{id}/adopt")
    public Map<String, Object> adopt(@PathVariable String id) {
        return llmService.adopt(id);
    }

    @PostMapping("/reviews/{id}/dismiss")
    public LlmReviewRecord dismiss(@PathVariable String id) {
        return llmService.dismiss(id);
    }

    // ==================== 对话控制、自定义盯盘与系统提示词接口 ====================

    @GetMapping("/assistant/state")
    public Map<String, Object> assistantState() {
        return requireAssistant().getState();
    }

    @PostMapping("/chat")
    public Map<String, Object> chat(@RequestBody Map<String, Object> body) {
        String message = body == null || body.get("message") == null ? "" : String.valueOf(body.get("message"));
        return requireAssistant().chat(message);
    }

    @DeleteMapping("/chat")
    public Map<String, Object> clearChat() {
        requireAssistant().clearChatHistory();
        return requireAssistant().getState();
    }

    @PostMapping("/chat/{messageId}/adopt")
    public Map<String, Object> adoptChatAction(@PathVariable String messageId) {
        return requireAssistant().adoptChatAction(messageId);
    }

    @PostMapping("/chat/{messageId}/dismiss")
    public LlmChatMessage dismissChatAction(@PathVariable String messageId) {
        return requireAssistant().dismissChatAction(messageId);
    }

    @GetMapping("/watch-rules")
    public List<WatchRule> listWatchRules() {
        return requireAssistant().listRules();
    }

    @PostMapping("/watch-rules/{id}/toggle")
    public WatchRule toggleWatchRule(@PathVariable String id,
                                     @RequestBody(required = false) Map<String, Object> body) {
        boolean enabled = body != null && Boolean.TRUE.equals(body.get("enabled"));
        return requireAssistant().toggleRule(id, enabled);
    }

    @DeleteMapping("/watch-rules/{id}")
    public Map<String, Object> deleteWatchRule(@PathVariable String id) {
        requireAssistant().deleteRule(id);
        return Collections.singletonMap("deleted", id);
    }

    @DeleteMapping("/watch-rules")
    public Map<String, Object> clearWatchRules() {
        int cleared = requireAssistant().clearAllRules();
        return Collections.singletonMap("clearedCount", cleared);
    }

    @PostMapping("/alerts/ack")
    public Map<String, Object> ackAlerts(@RequestBody(required = false) Map<String, Object> body) {
        String id = body == null || body.get("id") == null ? null : String.valueOf(body.get("id"));
        int acked = requireAssistant().acknowledgeAlerts(id);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("acknowledgedCount", acked);
        resp.put("summary", requireAssistant().getDashboardSummary());
        return resp;
    }

    @GetMapping("/system-prompt")
    public Map<String, Object> getSystemPrompt() {
        return requireAssistant().getSystemPromptInfo();
    }

    @PostMapping("/system-prompt")
    public Map<String, Object> updateSystemPrompt(@RequestBody(required = false) Map<String, Object> body) {
        String extra = body == null || body.get("extraPrompt") == null ? "" : String.valueOf(body.get("extraPrompt"));
        return requireAssistant().updateExtraSystemPrompt(extra);
    }

    private LlmAssistantService requireAssistant() {
        if (assistantService == null) {
            throw new IllegalStateException("DeepSeek 对话与盯盘服务未就绪");
        }
        return assistantService;
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleBadRequest(IllegalArgumentException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "INVALID_REQUEST");
        body.put("message", ex.getMessage());
        HttpStatus status = ex.getMessage() != null && ex.getMessage().contains("未找到")
                ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST;
        return ResponseEntity.status(status).body(body);
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, Object>> handleInvalidState(IllegalStateException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", "LLM_REJECTED");
        body.put("message", ex.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }
}
