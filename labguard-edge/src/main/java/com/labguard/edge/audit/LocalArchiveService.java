package com.labguard.edge.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;

/**
 * 无 OBS 时的本地归档：按天追加 JSONL，路径默认 {@code data/archive}。
 *
 * <p>与 OBS 归档互斥：{@code labguard.obs.enabled=true} 时由 {@link ObsArchiveService} 接管。
 */
@Component
@ConditionalOnProperty(prefix = "labguard.obs", name = "enabled", havingValue = "false", matchIfMissing = true)
public class LocalArchiveService implements ArchiveService {

    private static final Logger log = LoggerFactory.getLogger(LocalArchiveService.class);

    private final ObjectMapper mapper;
    private final Path directory;

    public LocalArchiveService(ObjectMapper mapper,
                               @Value("${labguard.obs.local-dir:data/archive}") String localDir) {
        this.mapper = mapper;
        this.directory = Paths.get(localDir);
    }

    @Override
    public void archive(AuditEvent event) {
        try {
            Files.createDirectories(directory);
            Path file = directory.resolve(LocalDate.now() + ".jsonl");
            String line = mapper.writeValueAsString(event) + System.lineSeparator();
            Files.write(file, line.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            log.warn("本地归档失败：{}", e.getMessage());
        }
    }
}
