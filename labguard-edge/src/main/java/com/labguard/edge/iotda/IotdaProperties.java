package com.labguard.edge.iotda;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 华为云 IoTDA 设备侧接入配置。
 *
 * <p>设备鉴权使用设备 ID + 密钥，topic 由 IoTDA 物模型固定；未开通时保持 enabled=false，
 * 不影响本地 MQTT 链路。
 */
@ConfigurationProperties(prefix = "labguard.iotda")
public class IotdaProperties {

    private boolean enabled = false;
    private String serverUri = "";
    private String deviceId = "";
    private String secret = "";
    private String serviceId = "env";
    private int qos = 1;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getServerUri() {
        return serverUri;
    }

    public void setServerUri(String serverUri) {
        this.serverUri = serverUri;
    }

    public String getDeviceId() {
        return deviceId;
    }

    public void setDeviceId(String deviceId) {
        this.deviceId = deviceId;
    }

    public String getSecret() {
        return secret;
    }

    public void setSecret(String secret) {
        this.secret = secret;
    }

    public String getServiceId() {
        return serviceId;
    }

    public void setServiceId(String serviceId) {
        this.serviceId = serviceId;
    }

    public int getQos() {
        return qos;
    }

    public void setQos(int qos) {
        this.qos = qos;
    }
}
