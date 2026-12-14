package com.labguard.edge.mqtt;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.config.MqttProperties;
import com.labguard.edge.domain.Telemetry;
import com.labguard.edge.store.TelemetryWindowStore;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class MqttTelemetryIngestServiceTest {

    private final TelemetryWindowStore window = mock(TelemetryWindowStore.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final LabGuardTelemetryMapper mapper = new LabGuardTelemetryMapper(new ObjectMapper());

    private MqttTelemetryIngestService service(boolean enabled) {
        MqttProperties properties = new MqttProperties();
        properties.setEnabled(enabled);
        return new MqttTelemetryIngestService(properties, mapper, window, events);
    }

    private static MqttMessage message(String payload) {
        return new MqttMessage(payload.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void startDoesNothingWhenDisabled() {
        MqttTelemetryIngestService svc = service(false);
        svc.start();
        assertFalse(svc.isConnected());
    }

    @Test
    void messageArrivedPushesMappedTelemetry() {
        MqttTelemetryIngestService svc = service(false);
        svc.messageArrived("labguard/stm32/telemetry",
                message("{\"temp_c\":24.2,\"lux\":340}"));
        verify(window).push(any(Telemetry.class));
    }

    @Test
    void messageArrivedIgnoresNonTelemetry() {
        MqttTelemetryIngestService svc = service(false);
        svc.messageArrived("labguard/esp32/status", message("online"));
        verifyNoInteractions(window);
    }
}