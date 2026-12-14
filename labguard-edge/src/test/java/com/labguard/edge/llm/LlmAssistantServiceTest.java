package com.labguard.edge.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.assess.Action;
import com.labguard.edge.assess.Assessment;
import com.labguard.edge.audit.AuditService;
import com.labguard.edge.command.CommandRecord;
import com.labguard.edge.command.CommandRequest;
import com.labguard.edge.command.CommandResult;
import com.labguard.edge.command.CommandService;
import com.labguard.edge.command.CommandState;
import com.labguard.edge.domain.EnvTargets;
import com.labguard.edge.domain.Telemetry;
import com.labguard.edge.feature.BuildStateText;
import com.labguard.edge.runtime.EdgeRuntimeState;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.client.RestTemplate;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LlmAssistantServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void loadsSystemPromptAndInjectsBuildStateTextAndExtraPrompt() {
        LlmProperties props = new LlmProperties();
        props.setEnabled(true);
        props.setApiKey("sk-test");
        EdgeRuntimeState runtime = new EdgeRuntimeState();
        EnvTargets targets = new EnvTargets();
        Telemetry t = Telemetry.of(23.2, 41.0, 38.0, 26.0, Double.NaN, 1_000L);
        t.windowPct = 40;
        t.fanPct = 20;
        t.lightPct = 0;
        t.seq = 99L;
        String stateText = BuildStateText.build(t, null, targets);
        Assessment a = new Assessment(stateText, 0.12, 0.85, 0.2, Action.NOOP,
                Collections.singletonList("稳态正常"));
        runtime.recordPipelineResult(t, null, a);

        LlmAssistantService service = new LlmAssistantService(
                props, mock(DeepSeekLlmClient.class), runtime, targets,
                mock(CommandService.class), mock(AuditService.class), mapper);

        service.updateExtraSystemPrompt("实验期间优先节能，温度不超 24 度不要开风扇");
        Map<String, Object> info = service.getSystemPromptInfo();
        String full = String.valueOf(info.get("fullPromptPreview"));

        assertTrue(full.contains("LabGuard 实验室环境云边协同 AI 助手"));
        assertTrue(full.contains("安全联锁"));
        assertTrue(full.contains(stateText));
        assertTrue(full.contains("window_pct=40%"));
        assertTrue(full.contains("实验期间优先节能"));
    }

    @Test
    void clientParsesWatchRulesAliasesAndClampsSuggestedAction() throws Exception {
        LlmProperties props = new LlmProperties();
        props.setEnabled(true);
        props.setApiKey("sk-test");
        RestTemplate rest = mock(RestTemplate.class);
        String body = "{\"choices\":[{\"message\":{\"content\":"
                + "\"<think>用户要求设置温度与烟雾盯盘</think>```json\\n"
                + "{\\\"reply\\\":\\\"已为你开启温度与烟雾盯盘\\\",\\\"risk_level\\\":\\\"medium\\\","
                + "\\\"watch_rules_to_add\\\":["
                + "{\\\"name\\\":\\\"高温盯盘\\\",\\\"metric\\\":\\\"temp\\\",\\\"operator\\\":\\\">\\\",\\\"threshold\\\":24.5,\\\"severity\\\":\\\"warn\\\",\\\"cooldown_sec\\\":30,\\\"advice\\\":\\\"建议开窗通风\\\"},"
                + "{\\\"name\\\":\\\"烟雾早警\\\",\\\"metric\\\":\\\"smoke\\\",\\\"operator\\\":\\\">=\\\",\\\"threshold\\\":35,\\\"severity\\\":\\\"high\\\",\\\"cooldown_sec\\\":5}"
                + "],\\\"watch_rule_ids_to_remove\\\":[],\\\"clear_all_watch_rules\\\":false,"
                + "\\\"suggested_action\\\":{\\\"action\\\":\\\"set\\\",\\\"window_pct\\\":120,\\\"fan_pct\\\":60,\\\"light_pct\\\":-3,\\\"reason\\\":\\\"预通风\\\"}}"
                + "\\n```\"}}]}";
        when(rest.postForObject(anyString(), any(), eq(String.class))).thenReturn(body);

        DeepSeekLlmClient client = new DeepSeekLlmClient(props, mapper, rest);
        LlmChatResult res = client.chat("sys", Collections.emptyList(), "温度超 24.5 或烟雾超 35 提醒我");

        assertEquals("已为你开启温度与烟雾盯盘", res.getReply());
        assertEquals("MEDIUM", res.getRiskLevel());
        assertEquals(2, res.getRulesToAdd().size());
        assertEquals("temp_c", res.getRulesToAdd().get(0).getMetric());
        assertEquals("GT", res.getRulesToAdd().get(0).getOperator());
        assertEquals(24.5, res.getRulesToAdd().get(0).getThreshold(), 1e-6);
        assertEquals("smoke_pct", res.getRulesToAdd().get(1).getMetric());
        assertEquals("GTE", res.getRulesToAdd().get(1).getOperator());
        assertEquals("CRITICAL", res.getRulesToAdd().get(1).getSeverity());
        // cooldown 被钳位到最小 10s
        assertEquals(10, res.getRulesToAdd().get(1).getCooldownSec());

        assertNotNull(res.getSuggestedAction());
        assertEquals("SET", res.getSuggestedAction().getAction());
        assertEquals(100, res.getSuggestedAction().getWindowPct());
        assertEquals(60, res.getSuggestedAction().getFanPct());
        assertEquals(0, res.getSuggestedAction().getLightPct());
    }

    @Test
    void chatRegistersWatchRulesEvaluatesTelemetryAndRespectsCooldownAndEstop() throws Exception {
        LlmProperties props = new LlmProperties();
        props.setEnabled(true);
        props.setApiKey("sk-test");
        props.setWatchAlertLlmCooldownSeconds(3600);

        DeepSeekLlmClient client = mock(DeepSeekLlmClient.class);
        LlmChatResult mockResult = new LlmChatResult();
        mockResult.setReply("好的，我会盯着温度超过 24.5°C 立刻提醒你，同时建议先开窗排风。");
        mockResult.setRiskLevel("LOW");
        WatchRule rule = new WatchRule();
        rule.setName("高温盯盘");
        rule.setMetric("temp_c");
        rule.setOperator("GT");
        rule.setThreshold(24.5);
        rule.setSeverity("WARN");
        rule.setCooldownSec(60);
        rule.setAdvice("建议开窗 80% 排风 60%");
        mockResult.setRulesToAdd(Collections.singletonList(rule));

        LlmSuggestedAction sug = new LlmSuggestedAction();
        sug.setAction("SET");
        sug.setWindowPct(80);
        sug.setFanPct(60);
        sug.setLightPct(0);
        sug.setReason("提前通风降温");
        mockResult.setSuggestedAction(sug);

        when(client.chat(anyString(), anyList(), anyString())).thenReturn(mockResult);

        EdgeRuntimeState runtime = new EdgeRuntimeState();
        EnvTargets targets = new EnvTargets();
        Telemetry normal = Telemetry.of(22.8, 40.0, 38.0, 26.0, Double.NaN, 1_000L);
        normal.seq = 10L;
        runtime.recordPipelineResult(normal, null, null);

        CommandService cmdService = mock(CommandService.class);
        CommandRecord sent = new CommandRecord();
        sent.setId("pc-chatadopt1");
        sent.setState(CommandState.PUBLISHED);
        when(cmdService.send(any(CommandRequest.class)))
                .thenReturn(new CommandResult(true, "已下发", sent));

        AuditService audit = mock(AuditService.class);
        LlmAssistantService service = new LlmAssistantService(
                props, client, runtime, targets, cmdService, audit, mapper);

        // 1. 用户通过自然语言设置盯盘规则
        Map<String, Object> chatResp = service.chat("温度超过 24.5 度通知我");
        LlmChatMessage assistantMsg = (LlmChatMessage) chatResp.get("assistantMessage");
        assertEquals(1, assistantMsg.getAddedRules().size());
        assertEquals(1, service.listRules().size());

        // 2. 正常遥测不触发预警
        assertTrue(service.evaluateTelemetry(normal, null).isEmpty());

        // 3. 越界遥测立即触发边缘预警，且短时间内受冷却保护不重复刷屏
        Telemetry hot = Telemetry.of(25.1, 42.0, 38.0, 26.0, Double.NaN, 2_000L);
        hot.seq = 11L;
        List<WatchAlert> fired = service.evaluateTelemetry(hot, null);
        assertEquals(1, fired.size());
        assertEquals("高温盯盘", fired.get(0).getRuleName());
        assertEquals(25.1, fired.get(0).getObservedValue(), 1e-6);
        assertEquals(1, service.getDashboardSummary().get("unreadAlertCount"));

        // 冷却期内再次来高温帧不重复刷屏
        assertTrue(service.evaluateTelemetry(hot, null).isEmpty());

        // 已阅清零未读计数
        assertEquals(1, service.acknowledgeAlerts(fired.get(0).getId()));
        assertEquals(0, service.getDashboardSummary().get("unreadAlertCount"));

        // 4. 人工一键采纳对话中的控制建议
        Map<String, Object> adopted = service.adoptChatAction(assistantMsg.getId());
        assertNotNull(adopted.get("commandResult"));
        ArgumentCaptor<CommandRequest> reqCap = ArgumentCaptor.forClass(CommandRequest.class);
        verify(cmdService).send(reqCap.capture());
        assertEquals(80, reqCap.getValue().getWindowPct());
        assertEquals(60, reqCap.getValue().getFanPct());
        assertEquals(0, reqCap.getValue().getLightPct());

        // 5. 现场急停态下严禁采纳下发 SET
        Telemetry estop = Telemetry.of(25.1, 42.0, 38.0, 26.0, Double.NaN, 3_000L);
        estop.safety = "estop";
        runtime.recordPipelineResult(estop, null, null);
        LlmChatResult secondRes = new LlmChatResult();
        secondRes.setReply("急停测试");
        LlmSuggestedAction sug2 = new LlmSuggestedAction();
        sug2.setAction("SET");
        sug2.setWindowPct(50);
        sug2.setFanPct(50);
        sug2.setLightPct(0);
        secondRes.setSuggestedAction(sug2);
        when(client.chat(anyString(), anyList(), anyString())).thenReturn(secondRes);
        LlmChatMessage msg2 = (LlmChatMessage) service.chat("开窗 50%").get("assistantMessage");
        assertThrows(IllegalStateException.class, () -> service.adoptChatAction(msg2.getId()));

        // 6. 暂停/删除规则正常生效
        String ruleId = service.listRules().get(0).getId();
        WatchRule paused = service.toggleRule(ruleId, false);
        assertFalse(paused.isEnabled());
        assertTrue(service.deleteRule(ruleId));
        assertTrue(service.listRules().isEmpty());
        service.stop();
    }
}
