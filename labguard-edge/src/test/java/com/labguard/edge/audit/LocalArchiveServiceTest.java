package com.labguard.edge.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalArchiveServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void archiveWritesJsonLinePerEvent() throws Exception {
        LocalArchiveService service = new LocalArchiveService(new ObjectMapper(), tempDir.toString());
        service.archive(new AuditEvent("assessment", "esp32", "env", "{\"tempC\":26.5}", 1_000L));
        service.archive(new AuditEvent("command", null, "demo", "{\"id\":\"pc-1\"}", 2_000L));

        Path file = tempDir.resolve(LocalDate.now() + ".jsonl");
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        assertTrue(lines.size() >= 2);
        assertTrue(lines.get(lines.size() - 2).contains("\"assessment\""));
        assertTrue(lines.get(lines.size() - 1).contains("\"command\""));
    }
}
