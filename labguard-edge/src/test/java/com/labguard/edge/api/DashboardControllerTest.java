package com.labguard.edge.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.assess.Action;
import com.labguard.edge.assess.Assessment;
import com.labguard.edge.assess.AssessmentProperties;
import com.labguard.edge.audit.AuditProperties;
import com.labguard.edge.audit.AuditService;
import com.labguard.edge.audit.ObsProperties;
import com.labguard.edge.domain.EnvTargets;
import com.labguard.edge.domain.Telemetry;
import com.labguard.edge.iotda.IotdaProperties;
import com.labguard.edge.laya.LayaDecision;
import com.labguard.edge.laya.LayaProperties;
import com.labguard.edge.mqtt.MqttTelemetryIngestService;
import com.labguard.edge.pipeline.PipelineProperties;
import com.labguard.edge.runtime.EdgeRuntimeState;
import com.labguard.edge.safety.InterlockResult;
import com.labguard.edge.store.TelemetryWindowStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DashboardControllerTest {

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> emptyProvider() {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return provider;
    }

    @Test
    @SuppressWarnings("unchecked")
    void statusAggregatesRuntimeSnapshotAndOperatingPoint() {
        EdgeRuntimeState runtimeState = new EdgeRuntimeState();
        Telemetry telemetry = Telemetry.of(23.1, 37.0, 36.0, 26.0, 0.0, 1_700_000_000_000L);
        telemetry.seq = 1134L;
        telemetry.source = "stm32";
        Assessment assessment = new Assessment("stateText", 0.35, 0.92, 0.4, Action.ACT,
                Collections.singletonList("laya 决策 ACT（置信度 0.92）"));
        InterlockResult interlock = new InterlockResult(false, false, Collections.emptyList());
        runtimeState.recordPipelineResult(telemetry, interlock, assessment);
        runtimeState.updateDeviceStatus("esp32", true);
        runtimeState.updateDeviceStatus("stm32", true);

        MqttTelemetryIngestService mqtt = mock(MqttTelemetryIngestService.class);
        when(mqtt.isConnected()).thenReturn(true);
        TelemetryWindowStore window = mock(TelemetryWindowStore.class);
        AuditService audit = mock(AuditService.class);
        PipelineProperties pipelineProps = new PipelineProperties();

        DashboardController controller = new DashboardController(
                runtimeState, mqtt, window, new EnvTargets(),
                new AssessmentProperties(), pipelineProps, new AuditProperties(),
                new ObsProperties(), new IotdaProperties(), new LayaProperties(),
                audit, emptyProvider(), emptyProvider(), emptyProvider(), emptyProvider());

        Map<String, Object> status = controller.status();
        Map<String, Object> links = (Map<String, Object>) status.get("links");
        assertEquals(true, links.get("mqttConnected"));
        assertEquals(true, links.get("esp32Online"));
        assertEquals(true, links.get("stm32Online"));
        assertEquals(true, links.get("layaActive"));
        assertNotNull(status.get("latestTelemetry"));
        assertNotNull(status.get("latestAssessment"));
        assertNotNull(status.get("gateMetrics"));

        Map<String, Object> toggled = controller.toggleAutoCommand(Collections.singletonMap("enabled", true));
        assertEquals(true, toggled.get("autoCommandEnabled"));
        assertTrue(pipelineProps.isAutoCommandEnabled());
        verify(audit).record(any());
    }

    @Test
    void layaDecisionDeserializesSnakeCaseDegradeRisk() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        LayaDecision decision = mapper.readValue(
                "{\"action\":\"ESCALATE\",\"confidence\":0.48,\"degrade_risk\":0.73}",
                LayaDecision.class);
        assertEquals("ESCALATE", decision.getAction());
        assertEquals(0.48, decision.getConfidence(), 1e-9);
        assertEquals(0.73, decision.getDegradeRisk(), 1e-9);
    }
}
