package com.labguard.edge.laya;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * laya 推理服务客户端：把状态文本发给本地 Python 服务，拿回 typed decision。
 *
 * <p>推理服务是可选依赖，超时或异常时返回 null，由评估器回退到规则打分。
 */
@Component
@ConditionalOnProperty(prefix = "labguard.laya", name = "enabled", havingValue = "true")
public class LayaClient {

    private static final Logger log = LoggerFactory.getLogger(LayaClient.class);

    private final LayaProperties properties;
    private final RestTemplate restTemplate;

    @Autowired
    public LayaClient(LayaProperties properties) {
        this(properties, defaultRestTemplate(properties.getTimeoutMillis()));
    }

    LayaClient(LayaProperties properties, RestTemplate restTemplate) {
        this.properties = properties;
        this.restTemplate = restTemplate;
    }

    private static RestTemplate defaultRestTemplate(int timeoutMillis) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(timeoutMillis);
        factory.setReadTimeout(timeoutMillis);
        return new RestTemplate(factory);
    }

    public LayaDecision predict(String stateText) {
        if (stateText == null || stateText.isEmpty()) {
            return null;
        }
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("state_text", stateText);
            body.put("model", properties.getModel());
            LayaDecision decision = restTemplate.postForObject(properties.getUrl(), body, LayaDecision.class);
            if (decision == null || decision.getAction() == null) {
                return null;
            }
            return decision;
        } catch (Exception e) {
            log.warn("laya 推理不可用，回退规则打分：{}", e.getMessage());
            return null;
        }
    }
}
