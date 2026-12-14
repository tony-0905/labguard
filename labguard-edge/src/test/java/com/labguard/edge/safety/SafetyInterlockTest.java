package com.labguard.edge.safety;

import com.labguard.edge.domain.EnvTargets;
import com.labguard.edge.domain.Telemetry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SafetyInterlockTest {

    private final SafetyInterlock interlock = new SafetyInterlock();
    private final EnvTargets targets = new EnvTargets();

    @Test
    void smokeOverThresholdTriggersShutdown() {
        Telemetry t = Telemetry.of(24.0, 45.0, 500.0, 250.0, 10.0, 1_000L);
        InterlockResult result = interlock.check(t, targets);
        assertTrue(result.isTriggered());
        assertTrue(result.isEmergencyShutdown());
        assertFalse(result.getReasons().isEmpty());
    }

    @Test
    void gasOverThresholdTriggersShutdown() {
        Telemetry t = Telemetry.of(24.0, 45.0, 500.0, 10.0, 500.0, 1_000L);
        InterlockResult result = interlock.check(t, targets);
        assertTrue(result.isTriggered());
    }

    @Test
    void normalReadingDoesNotTrigger() {
        Telemetry t = Telemetry.of(24.0, 45.0, 500.0, 10.0, 10.0, 1_000L);
        InterlockResult result = interlock.check(t, targets);
        assertFalse(result.isTriggered());
        assertFalse(result.isEmergencyShutdown());
        assertTrue(result.getReasons().isEmpty());
    }

    @Test
    void missingGasReadingDoesNotFalselyTrigger() {
        Telemetry t = Telemetry.of(24.0, 45.0, 500.0, Double.NaN, Double.NaN, 1_000L);
        InterlockResult result = interlock.check(t, targets);
        assertFalse(result.isTriggered());
    }

    @Test
    void emergencyStopStateTriggers() {
        Telemetry t = Telemetry.of(21.0, 41.0, 35.0, 27.0, 0.0, 1_000L);
        t.safety = "estop";
        InterlockResult result = interlock.check(t, targets);
        assertTrue(result.isTriggered());
        assertTrue(result.getReasons().stream().anyMatch(r -> r.contains("急停")));
    }
}