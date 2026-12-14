package com.labguard.edge.assess;

import com.labguard.edge.domain.EnvTargets;
import com.labguard.edge.domain.Telemetry;
import com.labguard.edge.laya.LayaClient;
import com.labguard.edge.laya.LayaDecision;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EnvAssessorTest {

    private final EnvTargets targets = new EnvTargets();

    private static EnvAssessor assessorWith(double escalateCost, double costWrongAct) {
        AssessmentProperties properties = new AssessmentProperties();
        properties.setEscalateCost(escalateCost);
        properties.setCostWrongAct(costWrongAct);
        return new EnvAssessor(properties);
    }

    @Test
    void normalReadingsMeanNoop() {
        Assessment result = assessorWith(1.0, 5.0)
                .assess(Telemetry.of(21.0, 41.0, 35.0, 27.0, 0.0, 1_000L), null, targets);
        assertEquals(Action.NOOP, result.getAction());
        assertTrue(result.getDegradeRisk() < 0.2, String.valueOf(result.getDegradeRisk()));
    }

    @Test
    void gasBreachActsLocallyEvenWithHighEscalateCost() {
        Assessment result = assessorWith(100.0, 5.0)
                .assess(Telemetry.of(21.0, 41.0, 35.0, 250.0, 0.0, 1_000L), null, targets);
        assertEquals(Action.ACT, result.getAction());
        assertEquals(1.0, result.getUrgency(), 1e-9);
    }

    @Test
    void highEscalateCostShiftsTowardLocalAct() {
        Assessment result = assessorWith(10.0, 5.0)
                .assess(Telemetry.of(28.0, 41.0, 35.0, 27.0, 0.0, 1_000L), null, targets);
        assertEquals(Action.ACT, result.getAction());
    }

    @Test
    void lowEscalateCostShiftsTowardEscalate() {
        Assessment result = assessorWith(1.0, 5.0)
                .assess(Telemetry.of(28.0, 41.0, 35.0, 27.0, 0.0, 1_000L), null, targets);
        assertEquals(Action.ESCALATE, result.getAction());
    }

    @Test
    void lowConfidenceEscalates() {
        Telemetry partial = new Telemetry();
        partial.humidityPct = 90.0;
        partial.timestampMillis = 1_000L;
        Assessment result = assessorWith(1.0, 5.0).assess(partial, null, targets);
        assertEquals(Action.ESCALATE, result.getAction());
    }

    @Test
    void assessmentCarriesStateTextFromBuildStateText() {
        Assessment result = assessorWith(1.0, 5.0)
                .assess(Telemetry.of(24.0, 45.0, 500.0, 10.0, 10.0, 1_000L), null, targets);
        assertTrue(result.getStateText().contains("温度 24.00°C"), result.getStateText());
    }

    @Test
    void layaEscalateOverridesLocalAct() {
        AssessmentProperties properties = new AssessmentProperties();
        properties.setEscalateCost(10.0);
        properties.setCostWrongAct(5.0);
        LayaClient laya = mock(LayaClient.class);
        LayaDecision decision = new LayaDecision();
        decision.setAction("ESCALATE");
        decision.setConfidence(0.9);
        when(laya.predict(anyString())).thenReturn(decision);

        Assessment result = new EnvAssessor(properties, laya)
                .assess(Telemetry.of(28.0, 45.0, 500.0, 10.0, 10.0, 1_000L), null, targets);

        assertEquals(Action.ESCALATE, result.getAction());
        assertTrue(result.getReasons().stream().anyMatch(r -> r.contains("laya")),
                result.getReasons().toString());
    }

    @Test
    void layaUnavailableFallsBackToRules() {
        AssessmentProperties properties = new AssessmentProperties();
        properties.setEscalateCost(10.0);
        properties.setCostWrongAct(5.0);
        LayaClient laya = mock(LayaClient.class);
        when(laya.predict(anyString())).thenReturn(null);

        Assessment result = new EnvAssessor(properties, laya)
                .assess(Telemetry.of(28.0, 45.0, 500.0, 10.0, 10.0, 1_000L), null, targets);

        assertEquals(Action.ACT, result.getAction());
    }

    @Test
    void layaEscalateOnMissingSensorIsNotSwallowedIntoNoop() {
        AssessmentProperties properties = new AssessmentProperties();
        LayaClient laya = mock(LayaClient.class);
        LayaDecision decision = new LayaDecision();
        decision.setAction("ESCALATE");
        decision.setConfidence(0.81);
        decision.setDegradeRisk(0.65);
        when(laya.predict(anyString())).thenReturn(decision);

        Telemetry missingTemp = Telemetry.of(Double.NaN, 41.0, 35.0, 27.0, Double.NaN, 1_000L);
        Assessment result = new EnvAssessor(properties, laya).assess(missingTemp, null, targets);

        assertEquals(Action.ESCALATE, result.getAction());
        assertTrue(result.getDegradeRisk() >= 0.65, String.valueOf(result.getDegradeRisk()));
        assertTrue(result.getConfidence() < properties.getConfidenceThreshold(),
                String.valueOf(result.getConfidence()));
    }
}