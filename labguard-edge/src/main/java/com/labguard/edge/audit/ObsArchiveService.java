package com.labguard.edge.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.obs.services.ObsClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import javax.annotation.PreDestroy;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * 华为云 OBS 归档：每条审计事件写一个对象，按日期分层。
 *
 * <p>只在 {@code labguard.obs.enabled=true} 时加载；上传失败只记日志，不回压审计主链路。
 */
@Component
@ConditionalOnProperty(prefix = "labguard.obs", name = "enabled", havingValue = "true")
public class ObsArchiveService implements ArchiveService {

    private static final Logger log = LoggerFactory.getLogger(ObsArchiveService.class);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy/MM/dd/HHmmssSSS");

    private final ObsProperties properties;
    private final ObjectMapper mapper;
    private final ObsClient client;

    public ObsArchiveService(ObsProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        this.client = new ObsClient(properties.getAk(), properties.getSk(), properties.getEndpoint());
    }

    @Override
    public void archive(AuditEvent event) {
        try {
            String key = properties.getPrefix() + LocalDateTime.now().format(DATE)
                    + "-" + UUID.randomUUID().toString().substring(0, 8) + ".json";
            byte[] body = mapper.writeValueAsString(event).getBytes(StandardCharsets.UTF_8);
            client.putObject(properties.getBucket(), key, new ByteArrayInputStream(body));
        } catch (Exception e) {
            log.warn("OBS 归档失败：{}", e.getMessage());
        }
    }

    @PreDestroy
    public void stop() {
        try {
            client.close();
        } catch (Exception e) {
            log.warn("关闭 OBS 客户端异常：{}", e.getMessage());
        }
    }
}
