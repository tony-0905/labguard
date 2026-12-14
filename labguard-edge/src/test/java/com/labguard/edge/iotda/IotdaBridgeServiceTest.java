package com.labguard.edge.iotda;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.command.CommandRequest;
import com.labguard.edge.command.CommandService;
import com.labguard.edge.domain.Telemetry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

class IotdaBridgeServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private IotdaBridgeService service() {
        IotdaProperties properties = new IotdaProperties();
        properties.setDeviceId("labguard-edge-01");
        properties.setServiceId("env");
        return new IotdaBridgeService(properties, mock(CommandService.class), mapper);
    }

    @Test
    void propertyPayloadUsesIotdaShape() throws Exception {
        String json = service().buildPropertyPayload(
                Telemetry.of(26.5, 55.0, 320.0, 8.0, 3.0, 1_000L));
        JsonNode root = mapper.readTree(json);
        JsonNode service = root.get("services").get(0);
        assertEquals("env", service.get("service_id").asText());
        assertEquals(26.5, service.get("properties").get("tempC").asDouble(), 1e-9);
        assertEquals(8.0, service.get("properties").get("smokePpm").asDouble(), 1e-9);
    }

    @Test
    void missingFieldsAreNotReported() throws Exception {
        String json = service().buildPropertyPayload(
                Telemetry.of(Double.NaN, Double.NaN, 320.0, Double.NaN, Double.NaN, 1_000L));
        JsonNode props = mapper.readTree(json).get("services").get(0).get("properties");
        assertEquals(1, props.size());
        assertEquals(320.0, props.get("lux").asDouble(), 1e-9);
    }

    @Test
    void commandPayloadIsConverted() {
        byte[] payload = ("{\"command_name\":\"set\",\"paras\":"
                + "{\"op\":\"set\",\"window_pct\":70,\"fan_pct\":60,\"light_pct\":50}}").getBytes();
        CommandRequest request = service().parseCommand(payload);
        assertNotNull(request);
        assertEquals("set", request.getOp());
        assertEquals(70, request.getWindowPct());
        assertEquals(60, request.getFanPct());
        assertEquals(50, request.getLightPct());
        assertEquals("iotda:set", request.getReason());
    }

    @Test
    void stopCommandPayloadIsConverted() {
        byte[] payload = ("{\"command_name\":\"stop\",\"paras\":{\"op\":\"stop\"}}").getBytes();
        CommandRequest request = service().parseCommand(payload);
        assertNotNull(request);
        assertEquals("stop", request.getOp());
    }

    @Test
    void nonCommandPayloadIsIgnored() {
        assertNull(service().parseCommand("{\"not\":\"a command\"}".getBytes()));
        assertNull(service().parseCommand("not-json".getBytes()));
    }
}
