package com.labguard.edge.feature;

import com.labguard.edge.domain.EnvTargets;
import com.labguard.edge.domain.Telemetry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BuildStateTextTest {

    private final EnvTargets targets = new EnvTargets();

    @Test
    void normalReadingIsWithinRangeWithoutHistory() {
        Telemetry t = Telemetry.of(21.0, 41.0, 35.0, 27.0, 0.0, 1_000L);
        String text = BuildStateText.build(t, null, targets);
        assertTrue(text.contains("温度 21.00°C"), text);
        assertTrue(text.contains("趋势 无历史"), text);
        assertTrue(text.contains("偏差 +0.00"), text);
        assertTrue(text.contains("烟雾 27.00%（阈值 50.00%，正常）"), text);
        assertTrue(text.contains("光照 35.00%"), text);
        assertTrue(text.contains("安全状态 ok"), text);
    }

    @Test
    void outOfRangeGivesSignedDeviation() {
        Telemetry t = Telemetry.of(30.0, 41.0, 35.0, 27.0, 0.0, 1_000L);
        String text = BuildStateText.build(t, null, targets);
        assertTrue(text.contains("偏差 +7.00"), text);
    }

    @Test
    void trendUsesPreviousReading() {
        Telemetry previous = Telemetry.of(20.0, 41.0, 35.0, 27.0, 0.0, 1_000L);
        Telemetry current = Telemetry.of(21.0, 41.0, 35.0, 27.0, 0.0, 2_000L);
        String text = BuildStateText.build(current, previous, targets);
        assertTrue(text.contains("趋势 上升 +1.00"), text);
    }

    @Test
    void missingFieldMarkedMissing() {
        Telemetry t = Telemetry.of(Double.NaN, 41.0, 35.0, 27.0, 0.0, 1_000L);
        String text = BuildStateText.build(t, null, targets);
        assertTrue(text.contains("温度 缺失"), text);
    }

    @Test
    void smokeAboveThresholdMarkedOverLimit() {
        Telemetry t = Telemetry.of(21.0, 41.0, 35.0, 60.0, 0.0, 1_000L);
        String text = BuildStateText.build(t, null, targets);
        assertTrue(text.contains("烟雾 60.00%（阈值 50.00%，超限）"), text);
    }

    @Test
    void buildIsDeterministic() {
        Telemetry t = Telemetry.of(21.0, 41.0, 35.0, 27.0, 0.0, 1_000L);
        assertEquals(BuildStateText.build(t, null, targets), BuildStateText.build(t, null, targets));
    }
}
