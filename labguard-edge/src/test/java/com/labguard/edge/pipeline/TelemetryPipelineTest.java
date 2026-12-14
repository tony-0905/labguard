package com.labguard.edge.pipeline;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.assess.Action;
import com.labguard.edge.assess.Assessment;
import com.labguard.edge.assess.EnvAssessor;
import com.labguard.edge.audit.AuditService;
import com.labguard.edge.command.CommandService;
import com.labguard.edge.domain.EnvTargets;
import com.labguard.edge.domain.Telemetry;
import com.labguard.edge.event.TelemetryReceivedEvent;
import com.labguard.edge.safety.InterlockResult;
import com.labguard.edge.safety.SafetyInterlock;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TelemetryPipelineTest {

    private final SafetyInterlock interlock = mock(SafetyInterlock.class);
    private final EnvAssessor assessor = mock(EnvAssessor.class);
    private final CommandService commandService = mock(CommandService.class);
    private final AuditService audit = mock(AuditService.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final EnvTargets targets = new EnvTargets();

    private TelemetryPipeline pipeline(boolean autoCommand) {
        PipelineProperties properties = new PipelineProperties();
        properties.setAutoCommandEnabled(autoCommand);
        return new TelemetryPipeline(interlock, assessor, targets, commandService, properties, audit, mapper);
    }

    private static Telemetry telemetry() {
        return Telemetry.of(21.0, 41.0, 35.0, 27.0, 0.0, 1_000L);
    }

    private static Assessment assessment(Action action) {
        return new Assessment("state", 0.5, 0.9, 0.5, action, Collections.emptyList());
    }

    @Test
    void interlockTriggersStopCommand() {
        when(interlock.check(any(), any()))
                .thenReturn(new InterlockResult(true, true, Collections.singletonList("烟雾超限")));
        when(assessor.assess(any(), any(), any())).thenReturn(assessment(Action.NOOP));

        pipeline(true).onTelemetry(new TelemetryReceivedEvent(telemetry(), null, "labguard/stm32/telemetry"));

        verify(commandService).sendStop(anyString());
    }

    @Test
    void actAssessmentPlansActuators() {
        when(interlock.check(any(), any()))
                .thenReturn(new InterlockResult(false, false, Collections.emptyList()));
        when(assessor.assess(any(), any(), any())).thenReturn(assessment(Action.ACT));
        Telemetry hot = Telemetry.of(28.0, 41.0, 35.0, 27.0, 0.0, 1_000L);

        pipeline(true).onTelemetry(new TelemetryReceivedEvent(hot, null, "labguard/stm32/telemetry"));

        verify(commandService).sendActuatorsIfChanged(eq(100), eq(80), eq(0), anyString());
    }

    @Test
    void emergencyStopDoesNotSendCommand() {
        when(interlock.check(any(), any()))
                .thenReturn(new InterlockResult(true, true, Collections.singletonList("急停")));
        when(assessor.assess(any(), any(), any())).thenReturn(assessment(Action.ACT));
        Telemetry estop = telemetry();
        estop.safety = "estop";

        pipeline(true).onTelemetry(new TelemetryReceivedEvent(estop, null, "labguard/stm32/telemetry"));

        verify(commandService, never()).sendStop(anyString());
        verify(commandService, never()).sendActuatorsIfChanged(anyInt(), anyInt(), anyInt(), anyString());
    }

    @Test
    void escalateDoesNotAct() {
        when(interlock.check(any(), any()))
                .thenReturn(new InterlockResult(false, false, Collections.emptyList()));
        when(assessor.assess(any(), any(), any())).thenReturn(assessment(Action.ESCALATE));

        pipeline(true).onTelemetry(new TelemetryReceivedEvent(telemetry(), null, "labguard/stm32/telemetry"));

        verifyNoInteractions(commandService);
    }

    @Test
    void autoCommandDisabledDoesNothing() {
        when(interlock.check(any(), any()))
                .thenReturn(new InterlockResult(true, true, Collections.singletonList("烟雾超限")));
        when(assessor.assess(any(), any(), any())).thenReturn(assessment(Action.ACT));

        pipeline(false).onTelemetry(new TelemetryReceivedEvent(telemetry(), null, "labguard/stm32/telemetry"));

        verifyNoInteractions(commandService);
    }

    @Test
    void assessorFailureIsSwallowed() {
        when(interlock.check(any(), any()))
                .thenReturn(new InterlockResult(false, false, Collections.emptyList()));
        when(assessor.assess(any(), any(), any())).thenThrow(new IllegalStateException("boom"));

        pipeline(true).onTelemetry(new TelemetryReceivedEvent(telemetry(), null, "labguard/stm32/telemetry"));
    }

    @Test
    void asyncAssessDoesNotBlockIncomingThreadWhileInterlockStaysSynchronous() {
        when(interlock.check(any(), any()))
                .thenReturn(new InterlockResult(false, false, Collections.emptyList()));
        when(assessor.assess(any(), any(), any())).thenAnswer(inv -> {
            Thread.sleep(250);
            return assessment(Action.NOOP);
        });
        PipelineProperties props = new PipelineProperties();
        props.setAsyncAssessEnabled(true);
        TelemetryPipeline asyncPipeline = new TelemetryPipeline(
                interlock, assessor, targets, commandService, props, audit, mapper,
                null, null, null, 0L, true);
        asyncPipeline.start();
        try {
            long start = System.currentTimeMillis();
            asyncPipeline.onTelemetry(new TelemetryReceivedEvent(telemetry(), null, "labguard/stm32/telemetry"));
            long elapsed = System.currentTimeMillis() - start;
            org.junit.jupiter.api.Assertions.assertTrue(elapsed < 150L, "MQTT 回调被阻塞了 " + elapsed + "ms");
            verify(interlock).check(any(), any());
        } finally {
            asyncPipeline.stop();
        }
    }
}
