package com.labguard.edge.api;

import com.labguard.edge.command.CommandRecord;
import com.labguard.edge.command.CommandRequest;
import com.labguard.edge.command.CommandResult;
import com.labguard.edge.command.CommandService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 硬件控制接口：下发命令、查询单条 ACK 状态及最近命令列表。 */
@RestController
@RequestMapping("/api/command")
public class CommandController {

    private final CommandService commandService;

    public CommandController(CommandService commandService) {
        this.commandService = commandService;
    }

    @PostMapping
    public CommandResult send(@RequestBody CommandRequest request) {
        return commandService.send(request);
    }

    @GetMapping("/recent")
    public List<CommandRecord> recent(@RequestParam(defaultValue = "20") int limit) {
        return commandService.recent(limit);
    }

    @GetMapping("/{id}")
    public ResponseEntity<CommandRecord> get(@PathVariable String id) {
        CommandRecord record = commandService.get(id);
        return record == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(record);
    }
}
