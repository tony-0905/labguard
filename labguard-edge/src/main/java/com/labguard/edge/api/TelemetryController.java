package com.labguard.edge.api;

import com.labguard.edge.domain.Telemetry;
import com.labguard.edge.event.TelemetryReceivedEvent;
import com.labguard.edge.store.TelemetryWindowStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 遥测窗口接口：写最新遥测（同时触发评估与异步落库流水线）、读最近窗口。 */
@RestController
@RequestMapping("/api/telemetry")
public class TelemetryController {

    private final TelemetryWindowStore window;
    private final ApplicationEventPublisher eventPublisher;

    public TelemetryController(TelemetryWindowStore window) {
        this(window, (ApplicationEventPublisher) null);
    }

    @Autowired
    public TelemetryController(TelemetryWindowStore window,
                               ObjectProvider<ApplicationEventPublisher> publisherProvider) {
        this(window, publisherProvider.getIfAvailable());
    }

    TelemetryController(TelemetryWindowStore window, ApplicationEventPublisher eventPublisher) {
        this.window = window;
        this.eventPublisher = eventPublisher;
    }

    @PostMapping
    public Map<String, Object> push(@RequestBody Telemetry telemetry) {
        if (telemetry.timestampMillis <= 0) {
            telemetry.timestampMillis = System.currentTimeMillis();
        }
        if (telemetry.source == null || telemetry.source.isEmpty()) {
            telemetry.source = "manual-api";
        }
        Telemetry previous = null;
        try {
            List<Telemetry> recent = window.recent(1);
            if (recent != null && !recent.isEmpty()) {
                previous = recent.get(0);
            }
        } catch (Exception ignored) {
            // Redis 不可用时继续尝试写入或触发流水线
        }
        boolean stored = false;
        try {
            window.push(telemetry);
            stored = true;
        } catch (Exception ignored) {
            // 降级：Redis 异常仍允许后续评估链路执行
        }
        if (eventPublisher != null) {
            eventPublisher.publishEvent(new TelemetryReceivedEvent(telemetry, previous, "api/manual"));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("stored", stored);
        body.put("key", window.key());
        return body;
    }

    @GetMapping("/window")
    public List<Telemetry> window(@RequestParam(defaultValue = "10") int limit) {
        try {
            return window.recent(Math.max(1, Math.min(limit, 180)));
        } catch (Exception e) {
            return java.util.Collections.emptyList();
        }
    }
}
