package com.labguard.edge.mqtt;

import com.labguard.edge.command.CommandPublisher;
import com.labguard.edge.config.MqttProperties;
import com.labguard.edge.domain.Telemetry;
import com.labguard.edge.event.AckReceivedEvent;
import com.labguard.edge.event.DeviceEventReceivedEvent;
import com.labguard.edge.event.DeviceStatusEvent;
import com.labguard.edge.event.TelemetryReceivedEvent;
import com.labguard.edge.store.TelemetryWindowStore;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * MQTT 遥测接入：订阅 labguard 遥测主题，经 {@link TelemetryMapper} 归一后写入 Redis 窗口。
 *
 * <p>同时提供命令发布通道（{@link #publish}），供后续闭环下发。{@code enabled=false} 时不连 broker；
 * 连接失败只记日志、不阻断进程启动，便于在无 broker 的开发/测试环境正常起服务。
 */
@Component
public class MqttTelemetryIngestService implements MqttCallbackExtended, CommandPublisher {

    private static final Logger log = LoggerFactory.getLogger(MqttTelemetryIngestService.class);

    private final MqttProperties properties;
    private final TelemetryMapper mapper;
    private final TelemetryWindowStore window;
    private final ApplicationEventPublisher eventPublisher;

    private MqttClient client;

    public MqttTelemetryIngestService(MqttProperties properties, TelemetryMapper mapper,
                                      TelemetryWindowStore window,
                                      ApplicationEventPublisher eventPublisher) {
        this.properties = properties;
        this.mapper = mapper;
        this.window = window;
        this.eventPublisher = eventPublisher;
    }

    @PostConstruct
    public void start() {
        if (!properties.isEnabled()) {
            log.info("MQTT 接入未启用（labguard.mqtt.enabled=false），跳过连接");
            return;
        }
        try {
            client = new MqttClient(properties.getBrokerUrl(), properties.getClientId(),
                    new MemoryPersistence());
            MqttConnectOptions options = new MqttConnectOptions();
            options.setCleanSession(properties.isCleanSession());
            options.setAutomaticReconnect(true);
            options.setKeepAliveInterval(properties.getKeepAliveSeconds());
            // broker 不可达时不要卡住启动，5 秒内失败并继续启动
            options.setConnectionTimeout(5);
            if (properties.getUsername() != null && !properties.getUsername().isEmpty()) {
                options.setUserName(properties.getUsername());
            }
            if (properties.getPassword() != null && !properties.getPassword().isEmpty()) {
                options.setPassword(properties.getPassword().toCharArray());
            }
            client.setCallback(this);
            client.connect(options);

            subscribe();
            log.info("MQTT 已连接 {}，订阅 {}", properties.getBrokerUrl(), properties.getTelemetryTopics());
        } catch (Exception e) {
            log.error("MQTT 连接失败：{}", e.getMessage());
        }
    }

    /** 订阅遥测主题与 ACK 主题；首次连接和 automaticReconnect 重连后都要调用。 */
    private void subscribe() {
        try {
            List<String> topics = new ArrayList<>(properties.getTelemetryTopics());
            String ackTopic = properties.getAckTopic();
            if (ackTopic != null && !ackTopic.isEmpty() && !topics.contains(ackTopic)) {
                topics.add(ackTopic);
            }
            String[] array = topics.toArray(new String[0]);
            int[] qos = new int[array.length];
            Arrays.fill(qos, properties.getQos());
            client.subscribe(array, qos);
            log.info("MQTT 已订阅 {}", topics);
        } catch (MqttException e) {
            log.error("MQTT 订阅失败：{}", e.getMessage());
        }
    }

    /**
     * Paho 的 automaticReconnect 只负责重连，不会恢复订阅。
     * 这里在每次连接完成后重新订阅，避免断线重连后静默收不到遥测。
     */
    @Override
    public void connectComplete(boolean reconnect, String serverURI) {
        log.info("MQTT 连接完成（{}）：{}", reconnect ? "重连" : "首次", serverURI);
        if (client != null && client.isConnected()) {
            subscribe();
            log.info("MQTT 已订阅 {}", properties.getTelemetryTopics());
        }
    }

    @Override
    public void connectionLost(Throwable cause) {
        log.warn("MQTT 连接断开：{}", cause == null ? "unknown" : cause.getMessage());
    }

    /** 从 {@code labguard/esp32/status} 这类主题里取设备名。 */
    private static String deviceOf(String topic) {
        String[] parts = topic.split("/");
        return parts.length >= 2 ? parts[parts.length - 2] : topic;
    }

    @Override
    public void messageArrived(String topic, MqttMessage message) {
        try {
            String payload = new String(message.getPayload(), StandardCharsets.UTF_8);
            if (payload.isEmpty()) {
                return;
            }
            if (properties.getAckTopic().equals(topic)) {
                log.info("收到 ACK 原始消息：{}", payload);
                eventPublisher.publishEvent(new AckReceivedEvent(payload));
                return;
            }
            if (topic.endsWith("/status")) {
                eventPublisher.publishEvent(new DeviceStatusEvent(topic, deviceOf(topic),
                        "online".equalsIgnoreCase(payload.trim()), payload));
                return;
            }
            if (properties.getEventTopic().equals(topic) || topic.endsWith("/event")) {
                eventPublisher.publishEvent(new DeviceEventReceivedEvent(topic, payload));
                return;
            }
            Telemetry telemetry = mapper.map(topic, message.getPayload());
            if (telemetry == null) {
                return;
            }
            Telemetry previous = null;
            List<Telemetry> recent = window.recent(1);
            if (recent != null && !recent.isEmpty()) {
                previous = recent.get(0);
            }
            window.push(telemetry);
            eventPublisher.publishEvent(new TelemetryReceivedEvent(telemetry, previous, topic));
        } catch (Exception e) {
            // 回调线程异常会导致 MQTT 连接被断开，这里必须吞掉并记录
            log.error("MQTT 消息处理失败：topic={} {}", topic, e.getMessage());
        }
    }

    @Override
    public void deliveryComplete(IMqttDeliveryToken token) {
        // 遥测为单向写入，无需处理投递确认
    }

    /** 向指定主题发布一条消息；未连接时返回 false。 */
    public boolean publish(String topic, String payload) {
        if (client == null || !client.isConnected()) {
            return false;
        }
        try {
            MqttMessage message = new MqttMessage(payload.getBytes(StandardCharsets.UTF_8));
            message.setQos(properties.getQos());
            client.publish(topic, message);
            return true;
        } catch (MqttException e) {
            log.error("MQTT 发布失败：{}", e.getMessage());
            return false;
        }
    }

    public boolean isConnected() {
        return client != null && client.isConnected();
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
            log.warn("关闭 MQTT 客户端异常：{}", e.getMessage());
        }
    }
}