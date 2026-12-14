package com.labguard.edge.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.assess.Action;
import com.labguard.edge.assess.Assessment;
import com.labguard.edge.assess.AssessmentProperties;
import com.labguard.edge.assess.EnvAssessor;
import com.labguard.edge.audit.AuditService;
import com.labguard.edge.command.CommandRecord;
import com.labguard.edge.command.CommandRequest;
import com.labguard.edge.command.CommandResult;
import com.labguard.edge.command.CommandService;
import com.labguard.edge.command.CommandState;
import com.labguard.edge.domain.EnvTargets;
import com.labguard.edge.domain.Telemetry;
import com.labguard.edge.runtime.EdgeRuntimeState;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.client.RestTemplate;

import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LlmEscalationServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void resolvesOpenAiCompatibleUrlsCleanly() {
        LlmProperties props = new LlmProperties();
        props.setBaseUrl("https://api.deepseek.com");
        assertEquals("https://api.deepseek.com/chat/completions", props.resolveChatCompletionsUrl());

        props.setBaseUrl("https://api.deepseek.com/v1/");
        assertEquals("https://api.deepseek.com/v1/chat/completions", props.resolveChatCompletionsUrl());

        props.setBaseUrl("https://maas.cn-north-4.myhuaweicloud.com/v1/infers/demo/chat/completions");
        assertEquals("https://maas.cn-north-4.myhuaweicloud.com/v1/infers/demo/chat/completions",
                props.resolveChatCompletionsUrl());
    }

    @Test
    void clientExtractsJsonFromThinkBlockAndClampsTargets() throws Exception {
        LlmProperties props = new LlmProperties();
        props.setEnabled(true);
        props.setApiKey("sk-test-only");
        RestTemplate rest = mock(RestTemplate.class);
        String mockApiBody = "{\"choices\":[{\"message\":{\"content\":"
                + "\"<think>分析温度偏差</think>```json\\n"
                + "{\\\"diagnosis\\\":\\\"实验室温度偏高且趋势上升\\\",\\\"risk_level\\\":\\\"high\\\","
                + "\\\"recommended_action\\\":\\\"set\\\",\\\"window_pct\\\":120,\\\"fan_pct\\\":75,"
                + "\\\"light_pct\\\":-5,\\\"reasoning\\\":\\\"建议全开窗户并中高速排风\\\"}\\n```\"}}]}";
        when(rest.postForObject(anyString(), any(), eq(String.class))).thenReturn(mockApiBody);

        DeepSeekLlmClient client = new DeepSeekLlmClient(props, mapper, rest);
        Telemetry t = Telemetry.of(28.5, 50.0, 35.0, 27.0, 0.0, 1_000L);
        Assessment a = new Assessment("温度 28.50°C...", 0.8, 0.55, 0.8, Action.ESCALATE, Collections.emptyList());
        LlmReviewRecord rec = new LlmReviewRecord();

        client.review(t, a, new EnvTargets(), rec);

        assertEquals("实验室温度偏高且趋势上升", rec.getDiagnosis());
        assertEquals("HIGH", rec.getRiskLevel());
        assertEquals("SET", rec.getRecommendedAction());
        assertEquals(100, rec.getWindowPct());
        assertEquals(75, rec.getFanPct());
        assertEquals(0, rec.getLightPct());
    }

    @Test
    void adoptDispatchesCommandAndBlocksWhenEstopActive() throws Exception {
        LlmProperties props = new LlmProperties();
        props.setEnabled(true);
        props.setApiKey("sk-test");
        DeepSeekLlmClient client = mock(DeepSeekLlmClient.class);
        when(client.review(any(), any(), any(), any())).thenAnswer(inv -> {
            LlmReviewRecord r = inv.getArgument(3);
            r.setDiagnosis("温度升高需通风");
            r.setRiskLevel("MEDIUM");
            r.setRecommendedAction("SET");
            r.setWindowPct(80);
            r.setFanPct(60);
            r.setLightPct(20);
            r.setReasoning("开窗排风");
            return r;
        });

        EdgeRuntimeState runtime = new EdgeRuntimeState();
        Telemetry okTel = Telemetry.of(27.5, 45.0, 35.0, 26.0, 0.0, 1_000L);
        okTel.seq = 123L;
        runtime.recordPipelineResult(okTel, null, null);

        CommandService cmdService = mock(CommandService.class);
        CommandRecord sent = new CommandRecord();
        sent.setId("pc-adopted12345");
        sent.setState(CommandState.PUBLISHED);
        when(cmdService.send(any(CommandRequest.class)))
                .thenReturn(new CommandResult(true, "已下发", sent));

        AuditService audit = mock(AuditService.class);
        LlmEscalationService service = new LlmEscalationService(
                props, client, runtime, new EnvAssessor(new AssessmentProperties()),
                new EnvTargets(), cmdService, audit, mapper);

        Assessment esc = new Assessment("state", 0.7, 0.5, 0.7, Action.ESCALATE, Collections.emptyList());
        LlmReviewRecord rec = service.executeReview(okTel, esc, "escalate");
        assertEquals(LlmReviewStatus.PENDING, rec.getStatus());

        // 模式 A：人工采纳下发
        Map<String, Object> adopted = service.adopt(rec.getId());
        LlmReviewRecord afterAdopt = (LlmReviewRecord) adopted.get("review");
        assertEquals(LlmReviewStatus.ADOPTED, afterAdopt.getStatus());
        assertEquals("pc-adopted12345", afterAdopt.getAdoptedCommandId());

        ArgumentCaptor<CommandRequest> reqCap = ArgumentCaptor.forClass(CommandRequest.class);
        verify(cmdService).send(reqCap.capture());
        assertEquals("set", reqCap.getValue().getOp());
        assertEquals(80, reqCap.getValue().getWindowPct());
        assertEquals(60, reqCap.getValue().getFanPct());
        assertEquals(20, reqCap.getValue().getLightPct());

        // 现场急停态下严禁采纳下发 SET
        Telemetry estopTel = Telemetry.of(27.5, 45.0, 35.0, 26.0, 0.0, 2_000L);
        estopTel.safety = "estop";
        runtime.recordPipelineResult(estopTel, null, null);
        LlmReviewRecord rec2 = service.executeReview(estopTel, esc, "escalate");
        assertThrows(IllegalStateException.class, () -> service.adopt(rec2.getId()));

        // 忽略记录正常流转
        LlmReviewRecord dismissed = service.dismiss(rec2.getId());
        assertEquals(LlmReviewStatus.DISMISSED, dismissed.getStatus());
    }

    @Test
    void disabledLlmDoesNotTriggerOnEscalate() {
        LlmProperties props = new LlmProperties();
        props.setEnabled(false);
        LlmEscalationService service = new LlmEscalationService(
                props, mock(DeepSeekLlmClient.class), new EdgeRuntimeState(),
                new EnvAssessor(new AssessmentProperties()), new EnvTargets(),
                mock(CommandService.class), mock(AuditService.class), mapper);

        Assessment esc = new Assessment("state", 0.7, 0.5, 0.7, Action.ESCALATE, Collections.emptyList());
        assertFalse(service.onEscalateAsync(Telemetry.of(28, 50, 35, 27, 0, 1000L), esc));
        assertTrue(service.recentReviews(10).isEmpty());
    }
}
