package com.labguard.edge.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 华为云控制台静态资源与新增 REST API 端到端冒烟测试（真实内嵌 Tomcat 随机端口）。
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "labguard.mqtt.enabled=false",
                "labguard.rds.enabled=false",
                "labguard.obs.archive-when-rds-disabled=false",
                "labguard.pipeline.async-assess-enabled=false"
        }
)
class WebConsoleSmokeTest {

    @Autowired
    private TestRestTemplate rest;

    @Test
    void servesHuaweiConsoleStaticAssetsOffline() {
        ResponseEntity<String> index = rest.getForEntity("/", String.class);
        assertEquals(HttpStatus.OK, index.getStatusCode());
        assertNotNull(index.getBody());
        assertTrue(index.getBody().contains("HUAWEI CLOUD"));
        assertTrue(index.getBody().contains("vendor/vue.global.prod.js"));
        assertTrue(index.getBody().contains("vendor/echarts.min.js"));

        assertEquals(HttpStatus.OK, rest.getForEntity("/css/huawei-console.css", String.class).getStatusCode());
        assertEquals(HttpStatus.OK, rest.getForEntity("/js/app.js", String.class).getStatusCode());
        assertEquals(HttpStatus.OK, rest.getForEntity("/vendor/vue.global.prod.js", String.class).getStatusCode());
        assertEquals(HttpStatus.OK, rest.getForEntity("/vendor/echarts.min.js", String.class).getStatusCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void endToEndTelemetryDashboardParetoAndHistoryFallback() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        // 1. 灌入一条遥测，验证流水线更新 /api/dashboard/status 聚合快照
        String telemetryJson = "{\"temp_c\":28.5,\"humidity_pct\":52,\"light_lux\":38,"
                + "\"smoke_pct\":27,\"window_pct\":10,\"fan_pct\":20,\"light_pct\":30,"
                + "\"safety\":\"ok\",\"seq\":9001,\"source\":\"smoke\"}";
        ResponseEntity<Map> pushResp = rest.postForEntity("/api/telemetry",
                new HttpEntity<>(telemetryJson, headers), Map.class);
        assertEquals(HttpStatus.OK, pushResp.getStatusCode());

        ResponseEntity<Map> dashResp = rest.getForEntity("/api/dashboard/status", Map.class);
        assertEquals(HttpStatus.OK, dashResp.getStatusCode());
        Map<String, Object> dash = dashResp.getBody();
        assertNotNull(dash);
        Map<String, Object> latestTelemetry = (Map<String, Object>) dash.get("latestTelemetry");
        Map<String, Object> latestAssessment = (Map<String, Object>) dash.get("latestAssessment");
        Map<String, Object> gateMetrics = (Map<String, Object>) dash.get("gateMetrics");
        assertNotNull(latestTelemetry);
        assertEquals(9001, ((Number) latestTelemetry.get("seq")).intValue());
        assertNotNull(latestAssessment);
        assertTrue(String.valueOf(latestAssessment.get("stateText")).contains("温度 28.50°C"));
        assertNotNull(gateMetrics);

        // 2. 验证帕累托门控沙盒可动态覆盖 escalateCost 在 ESCALATE 与 ACT 间切换
        String escReq = "{\"telemetry\":{\"tempC\":28.5,\"humidityPct\":52,\"lux\":38,\"smokePpm\":27,\"gasPpm\":0},"
                + "\"escalateCost\":1.0,\"costWrongAct\":5.0}";
        ResponseEntity<Map> escResp = rest.postForEntity("/api/assess",
                new HttpEntity<>(escReq, headers), Map.class);
        assertEquals(HttpStatus.OK, escResp.getStatusCode());
        assertEquals("ESCALATE", escResp.getBody().get("action"));

        String actReq = "{\"telemetry\":{\"tempC\":28.5,\"humidityPct\":52,\"lux\":38,\"smokePpm\":27,\"gasPpm\":0},"
                + "\"escalateCost\":8.0,\"costWrongAct\":5.0}";
        ResponseEntity<Map> actResp = rest.postForEntity("/api/assess",
                new HttpEntity<>(actReq, headers), Map.class);
        assertEquals(HttpStatus.OK, actResp.getStatusCode());
        assertEquals("ACT", actResp.getBody().get("action"));

        // 3. 无 RDS 时最近命令列表正常返回 200，历史查询优雅返回 503 RDS_DISABLED
        ResponseEntity<List> recentResp = rest.getForEntity("/api/command/recent?limit=10", List.class);
        assertEquals(HttpStatus.OK, recentResp.getStatusCode());

        ResponseEntity<Map> histResp = rest.getForEntity("/api/history/telemetry", Map.class);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, histResp.getStatusCode());
        assertEquals("RDS_DISABLED", histResp.getBody().get("error"));

        // 4. DeepSeek 云端复核默认关闭但状态与列表接口正常返回
        ResponseEntity<Map> llmStatus = rest.getForEntity("/api/llm/status", Map.class);
        assertEquals(HttpStatus.OK, llmStatus.getStatusCode());
        assertEquals(false, llmStatus.getBody().get("enabled"));
        assertEquals("deepseek", llmStatus.getBody().get("provider"));
        assertEquals(HttpStatus.OK, rest.getForEntity("/api/llm/reviews?limit=5", List.class).getStatusCode());
    }
}
