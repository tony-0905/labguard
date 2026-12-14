package com.labguard.edge.api;

import com.labguard.edge.persistence.HistoryQueryService;
import com.labguard.edge.persistence.RdsUnavailableException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** 持久化历史查询接口：遥测历史、审计与设备事件历史、命令历史。 */
@RestController
@RequestMapping("/api/history")
public class HistoryController {

    private final HistoryQueryService historyQueryService;

    public HistoryController(HistoryQueryService historyQueryService) {
        this.historyQueryService = historyQueryService;
    }

    @GetMapping("/telemetry")
    public Map<String, Object> telemetry(
            @RequestParam(required = false) Long from,
            @RequestParam(required = false) Long to,
            @RequestParam(defaultValue = "600") int limit) {
        return historyQueryService.queryTelemetry(from, to, limit);
    }

    @GetMapping("/events")
    public Map<String, Object> events(
            @RequestParam(required = false) Long from,
            @RequestParam(required = false) Long to,
            @RequestParam(required = false) String type,
            @RequestParam(defaultValue = "true") boolean excludeNoop,
            @RequestParam(defaultValue = "50") int limit) {
        return historyQueryService.queryEvents(from, to, type, excludeNoop, limit);
    }

    @GetMapping("/commands")
    public Map<String, Object> commands(
            @RequestParam(required = false) Long from,
            @RequestParam(required = false) Long to,
            @RequestParam(defaultValue = "50") int limit) {
        return historyQueryService.queryCommands(from, to, limit);
    }

    @ExceptionHandler(RdsUnavailableException.class)
    public ResponseEntity<Map<String, Object>> handleRdsUnavailable(RdsUnavailableException ex) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", ex.getCode());
        body.put("message", ex.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }
}
