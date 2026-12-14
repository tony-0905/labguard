package com.labguard.edge.command;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.audit.AuditService;
import com.labguard.edge.config.MqttProperties;
import com.labguard.edge.event.AckReceivedEvent;
import com.labguard.edge.store.DistributedLock;
import com.labguard.edge.store.TaskStateStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CommandServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, String> tasks = new HashMap<>();
    private final Map<String, String> redisValues = new HashMap<>();
    private final CommandPublisher publisher = mock(CommandPublisher.class);
    private final DistributedLock lock = mock(DistributedLock.class);
    private final AuditService audit = mock(AuditService.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);

    private CommandService service;
    private CommandProperties commandProperties;

    @BeforeEach
    void setUp() {
        tasks.clear();
        redisValues.clear();
        commandProperties = new CommandProperties();
        commandProperties.setAckTimeoutSeconds(1);
        TaskStateStore store = new TaskStateStore() {
            @Override
            public void save(String taskId, String state) {
                tasks.put(taskId, state);
            }

            @Override
            public String load(String taskId) {
                return tasks.get(taskId);
            }
        };
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(anyString())).thenAnswer(inv -> redisValues.get(inv.getArgument(0)));
        doAnswer(inv -> {
            redisValues.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(valueOps).set(anyString(), anyString(), any(Duration.class));
        when(redis.delete(anyString())).thenAnswer(inv -> redisValues.remove(inv.getArgument(0)) != null);
        when(publisher.publish(anyString(), anyString())).thenReturn(true);
        when(lock.tryLock(anyString())).thenReturn("token");
        when(lock.unlock(anyString(), anyString())).thenReturn(true);
        MqttProperties mqtt = new MqttProperties();
        service = new CommandService(publisher, store, lock, redis, mapper, commandProperties, mqtt, audit);
    }

    private CommandRequest setRequest(int window, int fan, int light) {
        CommandRequest request = new CommandRequest();
        request.setOp("set");
        request.setWindowPct(window);
        request.setFanPct(fan);
        request.setLightPct(light);
        return request;
    }

    @Test
    void setPublishesV11Payload() throws Exception {
        CommandResult result = service.send(setRequest(70, 60, 50));

        assertTrue(result.isPublished());
        assertEquals(CommandState.PUBLISHED, result.getCommand().getState());
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(publisher).publish(anyString(), payload.capture());
        JsonNode node = mapper.readTree(payload.getValue());
        assertEquals(1, node.get("v").asInt());
        assertEquals("set", node.get("op").asText());
        assertEquals(70, node.get("window_pct").asInt());
        assertEquals(60, node.get("fan_pct").asInt());
        assertEquals(50, node.get("light_pct").asInt());
        assertFalse(node.has("module"));
        assertFalse(node.has("value"));
    }

    @Test
    void stopPublishesMinimalPayload() throws Exception {
        CommandResult result = service.sendStop("smoke alarm");

        assertTrue(result.isPublished());
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(publisher).publish(anyString(), payload.capture());
        JsonNode node = mapper.readTree(payload.getValue());
        assertEquals("stop", node.get("op").asText());
        assertFalse(node.has("window_pct"));
    }

    @Test
    void getDoesNotTimeOut() throws InterruptedException {
        CommandRequest request = new CommandRequest();
        request.setOp("get");
        CommandResult result = service.send(request);
        Thread.sleep(1200);
        assertEquals(CommandState.PUBLISHED, service.get(result.getCommand().getId()).getState());
    }

    @Test
    void setWithoutTargetsFails() {
        CommandResult result = service.send(requestMissingTargets());
        assertFalse(result.isPublished());
        assertTrue(result.getMessage().contains("window_pct"));
        verify(publisher, never()).publish(anyString(), anyString());
    }

    private CommandRequest requestMissingTargets() {
        CommandRequest request = new CommandRequest();
        request.setOp("set");
        request.setWindowPct(70);
        return request;
    }

    @Test
    void outOfRangeTargetFails() {
        CommandResult result = service.send(setRequest(150, 60, 0));
        assertFalse(result.isPublished());
        assertTrue(result.getMessage().contains("0~100"));
    }

    @Test
    void ackAppliedUpdatesStateAndReleasesInflight() throws Exception {
        CommandResult result = service.send(setRequest(70, 60, 50));
        String id = result.getCommand().getId();
        service.handleAck(new AckReceivedEvent(
                "{\"v\":1,\"id\":\"" + id + "\",\"status\":\"applied\",\"source\":\"stm32\"}"));
        CommandRecord record = service.get(id);
        assertEquals(CommandState.APPLIED, record.getState());
        assertEquals("stm32", record.getAckSource());
        assertFalse(redisValues.containsKey("labguard:command:inflight"));
    }

    @Test
    void ackRejectedKeepsError() {
        CommandResult result = service.send(setRequest(70, 60, 50));
        String id = result.getCommand().getId();
        service.handleAck(new AckReceivedEvent(
                "{\"v\":1,\"id\":\"" + id + "\",\"status\":\"rejected\","
                        + "\"error\":\"safety_stop_active\",\"source\":\"stm32\"}"));
        CommandRecord record = service.get(id);
        assertEquals(CommandState.REJECTED, record.getState());
        assertEquals("safety_stop_active", record.getError());
    }

    @Test
    void unknownAckIsIgnored() {
        service.handleAck(new AckReceivedEvent(
                "{\"v\":1,\"id\":\"pc-not-exist\",\"module\":\"demo\",\"status\":\"applied\"}"));
        assertNull(service.get("pc-not-exist"));
    }

    @Test
    void publishedSetTimesOut() throws InterruptedException {
        CommandResult result = service.send(setRequest(70, 60, 50));
        Thread.sleep(1200);
        assertEquals(CommandState.TIMEOUT, service.get(result.getCommand().getId()).getState());
    }

    @Test
    void secondSetIsBlockedWhileFirstWaitsAck() {
        CommandResult first = service.send(setRequest(70, 60, 50));
        assertTrue(first.isPublished());
        CommandResult second = service.send(setRequest(10, 10, 10));
        assertFalse(second.isPublished());
        assertTrue(second.getMessage().contains("busy"));
    }

    @Test
    void sendActuatorsIfChangedSkipsSameValue() {
        redisValues.put("labguard:command:last:actuators", "70,60,50");
        assertNull(service.sendActuatorsIfChanged(70, 60, 50, "test"));
        verify(publisher, never()).publish(anyString(), anyString());
    }

    @Test
    void sendActuatorsIfChangedPublishesNewValue() {
        CommandResult result = service.sendActuatorsIfChanged(70, 60, 50, "test");
        assertTrue(result.isPublished());
        assertEquals("70,60,50", redisValues.get("labguard:command:last:actuators"));
    }

    @Test
    void recentReturnsNewestFirstAndRefreshesTimeout() throws InterruptedException {
        CommandResult first = service.send(setRequest(40, 20, 10));
        CommandResult second = service.sendStop("manual stop");
        assertEquals(2, service.recent(10).size());
        assertEquals(second.getCommand().getId(), service.recent(10).get(0).getId());
        assertEquals(first.getCommand().getId(), service.recent(10).get(1).getId());

        Thread.sleep(1200);
        assertEquals(CommandState.TIMEOUT, service.recent(10).get(0).getState());
        assertEquals(CommandState.TIMEOUT, service.recent(10).get(1).getState());
    }
}
