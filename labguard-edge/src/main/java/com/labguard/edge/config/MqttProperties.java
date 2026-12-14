package com.labguard.edge.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * MQTT / IoTDA 接入配置。
 *
 * <p>{@code enabled=false} 时进程不连 broker（本地开发/单元测试默认关闭）。
 * 对接现有实验室 EMQX 时填 {@code tcp://<host>:1883}；对接华为云 IoTDA 时
 * {@code brokerUrl} 用 IoTDA 的接入地址、{@code username}/{@code password} 用设备侧凭据。
 */
@ConfigurationProperties(prefix = "labguard.mqtt")
public class MqttProperties {

    private boolean enabled = false;
    private String brokerUrl = "tcp://10.48.46.110:1883";
    private String clientId = "labguard-edge";
    private String username = "";
    private String password = "";
    private int qos = 1;
    private int keepAliveSeconds = 30;
    private boolean cleanSession = true;
    private List<String> telemetryTopics = new ArrayList<>(Arrays.asList(
            "labguard/stm32/telemetry", "labguard/esp32/state/+"));
    private String commandTopic = "labguard/esp32/command";
    private String ackTopic = "labguard/esp32/ack";
    private String eventTopic = "labguard/stm32/event";

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getBrokerUrl() {
        return brokerUrl;
    }

    public void setBrokerUrl(String brokerUrl) {
        this.brokerUrl = brokerUrl;
    }

    public String getClientId() {
        return clientId;
    }

    public void setClientId(String clientId) {
        this.clientId = clientId;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public int getQos() {
        return qos;
    }

    public void setQos(int qos) {
        this.qos = qos;
    }

    public int getKeepAliveSeconds() {
        return keepAliveSeconds;
    }

    public void setKeepAliveSeconds(int keepAliveSeconds) {
        this.keepAliveSeconds = keepAliveSeconds;
    }

    public boolean isCleanSession() {
        return cleanSession;
    }

    public void setCleanSession(boolean cleanSession) {
        this.cleanSession = cleanSession;
    }

    public List<String> getTelemetryTopics() {
        return telemetryTopics;
    }

    public void setTelemetryTopics(List<String> telemetryTopics) {
        this.telemetryTopics = telemetryTopics;
    }

    public String getCommandTopic() {
        return commandTopic;
    }

    public void setCommandTopic(String commandTopic) {
        this.commandTopic = commandTopic;
    }

    public String getAckTopic() {
        return ackTopic;
    }

    public void setAckTopic(String ackTopic) {
        this.ackTopic = ackTopic;
    }

    public String getEventTopic() {
        return eventTopic;
    }

    public void setEventTopic(String eventTopic) {
        this.eventTopic = eventTopic;
    }
}