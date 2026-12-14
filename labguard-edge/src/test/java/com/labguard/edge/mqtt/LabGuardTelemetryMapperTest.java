package com.labguard.edge.mqtt;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.domain.Telemetry;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LabGuardTelemetryMapperTest {

    private final LabGuardTelemetryMapper mapper = new LabGuardTelemetryMapper(new ObjectMapper());

    private static byte[] bytes(String json) {
        return json.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void mapsStm32TopLevelFields() {
        Telemetry t = mapper.map("labguard/stm32/telemetry",
                bytes("{\"v\":1,\"seq\":2,\"source\":\"simulated\",\"temp_c\":24.2,\"lux\":340,\"fan_rpm\":1200}"));
        assertNotNull(t);
        assertEquals(24.2, t.tempC, 1e-9);
        assertEquals(340.0, t.lux, 1e-9);
        assertTrue(Double.isNaN(t.smokePpm));
    }

    @Test
    void mapsEsp32StateDataObject() {
        Telemetry t = mapper.map("labguard/esp32/state/temp",
                bytes("{\"v\":1,\"module\":\"temp\",\"data\":{\"celsius\":23.5,\"humidity\":52,\"smoke_ppm\":5}}"));
        assertNotNull(t);
        assertEquals(23.5, t.tempC, 1e-9);
        assertEquals(52.0, t.humidityPct, 1e-9);
        assertEquals(5.0, t.smokePpm, 1e-9);
    }

    @Test
    void acceptsNumericStrings() {
        Telemetry t = mapper.map("labguard/stm32/telemetry",
                bytes("{\"temp_c\":\"24.2\",\"gas_ppm\":\"8\"}"));
        assertNotNull(t);
        assertEquals(24.2, t.tempC, 1e-9);
        assertEquals(8.0, t.gasPpm, 1e-9);
    }

    @Test
    void returnsNullForNonJsonStatus() {
        assertNull(mapper.map("labguard/esp32/status", bytes("online")));
    }

    @Test
    void mapsStm32V11Telemetry() {
        Telemetry t = mapper.map("labguard/stm32/telemetry", bytes(
                "{\"v\":1,\"seq\":109,\"sensors\":{\"temp_c\":21.8,\"humidity_pct\":41.2,"
                        + "\"light_lux\":31,\"smoke_pct\":27},"
                        + "\"actuators\":{\"window_pct\":10,\"fan_pct\":20,\"light_pct\":30},"
                        + "\"safety\":\"ok\",\"source\":\"stm32\"}"));
        assertNotNull(t);
        assertEquals(21.8, t.tempC, 1e-9);
        assertEquals(41.2, t.humidityPct, 1e-9);
        assertEquals(31.0, t.lux, 1e-9);
        assertEquals(27.0, t.smokePpm, 1e-9);
        assertEquals(10.0, t.windowPct, 1e-9);
        assertEquals(20.0, t.fanPct, 1e-9);
        assertEquals(30.0, t.lightPct, 1e-9);
        assertEquals("ok", t.safety);
        assertEquals(109L, t.seq);
        assertEquals("stm32", t.source);
    }

    @Test
    void mapsEmergencyStopState() {
        Telemetry t = mapper.map("labguard/stm32/telemetry", bytes(
                "{\"v\":1,\"seq\":1,\"sensors\":{\"temp_c\":21.0,\"smoke_pct\":27},\"safety\":\"estop\"}"));
        assertNotNull(t);
        assertTrue(t.isEmergencyStop());
    }

    @Test
    void returnsNullForDemoLevelOnly() {
        assertNull(mapper.map("labguard/esp32/state/demo",
                bytes("{\"v\":1,\"module\":\"demo\",\"seq\":2,\"data\":{\"level\":42,\"unit\":\"percent\"}}")));
    }

    @Test
    void returnsNullForEmptyPayload() {
        assertNull(mapper.map("labguard/stm32/telemetry", new byte[0]));
    }
}