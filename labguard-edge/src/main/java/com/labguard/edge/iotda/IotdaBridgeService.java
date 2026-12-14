package com.labguard.edge.iotda;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.command.CommandRequest;
import com.labguard.edge.command.CommandService;
import com.labguard.edge.domain.Telemetry;
import com.labguard.edge.event.TelemetryReceivedEvent;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 华为云 IoTDA 桥接：把本地遥测按物模型上报，并把平台命令转成本地命令。
 *
 * <p>只在 {@code labguard.iotda.enabled=true} 时加载。连接失败只记日志，不影响边缘进程；
 * 上行 payload 与下行解析都保持纯函数，便于单测。
 */
@Component
@ConditionalOnProperty(prefix = "labguard.iotda", name = "enabled", havingValue = "true")
public class IotdaBridgeService implements MqttCallbackExtended {

    private static final Logger log = LoggerFactory.getLogger(IotdaBridgeService.class);

    private final IotdaProperties properties;
    private final CommandService commandService;
    private final ObjectMapper mapper;
    private MqttClient client;

    public IotdaBridgeService(IotdaProperties properties, CommandService commandService, ObjectMapper mapper) {
        this.properties = properties;
        this.commandService = commandService;
        this.mapper = mapper;
    }

    @PostConstruct
    public void start() {
        if (properties.getServerUri().isEmpty() || properties.getDeviceId().isEmpty()) {
            log.warn("IoTDA 已启用但 server-uri / device-id 为空，跳过连接");
            return;
        }
        try {
            client = new MqttClient(properties.getServerUri(), properties.getDeviceId(),
                    new MemoryPersistence());
            MqttConnectOptions options = new MqttConnectOptions();
            options.setUserName(properties.getDeviceId());
            options.setPassword(properties.getSecret().toCharArray());
            options.setCleanSession(true);
            options.setAutomaticReconnect(true);
            options.setKeepAliveInterval(30);
            client.setCallback(this);
            client.connect(options);
            client.subscribe(commandTopic(), properties.getQos());
            log.info("IoTDA 已连接 {}，设备 {}", properties.getServerUri(), properties.getDeviceId());
        } catch (Exception e) {
            log.error("IoTDA 连接失败：{}", e.getMessage());
        }
    }

    /** 遥测事件上行到 IoTDA 物模型属性。 */
    @EventListener
    public void onTelemetry(TelemetryReceivedEvent event) {
        if (client == null || !client.isConnected() || event.getTelemetry() == null) {
            return;
        }
        try {
            String payload = buildPropertyPayload(event.getTelemetry());
            MqttMessage message = new MqttMessage(payload.getBytes(StandardCharsets.UTF_8));
            message.setQos(properties.getQos());
            client.publish(propertyTopic(), message);
        } catch (Exception e) {
            log.warn("IoTDA 属性上报失败：{}", e.getMessage());
        }
    }

    /** 把 IoTDA 命令转成本地 CommandRequest；返回 null 表示该 payload 不是命令。 */
    CommandRequest parseCommand(byte[] payload) {
        try {
            JsonNode root = mapper.readTree(payload);
            JsonNode paras = root.get("paras");
            if (paras == null || !paras.isObject()) {
                return null;
            }
            CommandRequest request = new CommandRequest();
            String op = text(paras, "op");
            request.setOp(op == null ? "set" : op);
            request.setReason("iotda:" + text(root, "command_name"));
            if ("set".equalsIgnoreCase(request.getOp())) {
                request.setWindowPct(intValue(paras, "window_pct"));
                request.setFanPct(intValue(paras, "fan_pct"));
                request.setLightPct(intValue(paras, "light_pct"));
            }
            return request;
        } catch (Exception e) {
            log.warn("IoTDA 命令解析失败：{}", e.getMessage());
            return null;
        }
    }

    private static Integer intValue(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asInt();
    }

    String buildPropertyPayload(Telemetry telemetry) throws Exception {
        Map<String, Object> props = new LinkedHashMap<>();
        putIfPresent(props, "tempC", telemetry.tempC);
        putIfPresent(props, "humidityPct", telemetry.humidityPct);
        putIfPresent(props, "lux", telemetry.lux);
        putIfPresent(props, "smokePpm", telemetry.smokePpm);
        putIfPresent(props, "gasPpm", telemetry.gasPpm);
        Map<String, Object> service = new LinkedHashMap<>();
        service.put("service_id", properties.getServiceId());
        service.put("properties", props);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("services", new Object[]{service});
        return mapper.writeValueAsString(body);
    }

    private static void putIfPresent(Map<String, Object> props, String name, double value) {
        if (!Telemetry.missing(value)) {
            props.put(name, value);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    String propertyTopic() {
        return "$oc/devices/" + properties.getDeviceId() + "/sys/properties/report";
    }

    String commandTopic() {
        return "$oc/devices/" + properties.getDeviceId() + "/sys/commands/#";
    }

    @Override
    public void connectComplete(boolean reconnect, String serverURI) {
        if (client != null && client.isConnected()) {
            try {
                client.subscribe(commandTopic(), properties.getQos());
            } catch (Exception e) {
                log.warn("IoTDA 重新订阅失败：{}", e.getMessage());
            }
        }
    }

    @Override
    public void connectionLost(Throwable cause) {
        log.warn("IoTDA 连接断开：{}", cause == null ? "unknown" : cause.getMessage());
    }

    @Override
    public void messageArrived(String topic, MqttMessage message) {
        CommandRequest request = parseCommand(message.getPayload());
        if (request != null) {
            commandService.send(request);
        }
    }

    @Override
    public void deliveryComplete(IMqttDeliveryToken token) {
        // 上行属性不需要逐条确认
    }

    @PreDestroy
    public void stop() {
        try {
            if (client != null) {
                if (client.isConnected()) {
                    client.disconnect();
                }
                client.close();
            }
        } catch (Exception e) {
            log.warn("关闭 IoTDA 客户端异常：{}", e.getMessage());
        }
    }
}
