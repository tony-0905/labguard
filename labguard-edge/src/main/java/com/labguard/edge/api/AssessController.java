package com.labguard.edge.api;

import com.labguard.edge.assess.Assessment;
import com.labguard.edge.assess.AssessmentProperties;
import com.labguard.edge.assess.EnvAssessor;
import com.labguard.edge.domain.EnvTargets;
import com.labguard.edge.domain.Telemetry;
import com.labguard.edge.safety.InterlockResult;
import com.labguard.edge.safety.SafetyInterlock;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** 边缘决策进程的最小 HTTP 接口，用于本地联调、演示与后续接 IoTDA / 网关。 */
@RestController
@RequestMapping("/api")
public class AssessController {

    private final EnvAssessor assessor;
    private final SafetyInterlock interlock;
    private final EnvTargets targets;
    private final AssessmentProperties assessmentProperties;

    public AssessController(EnvAssessor assessor, SafetyInterlock interlock,
                            EnvTargets targets, AssessmentProperties assessmentProperties) {
        this.assessor = assessor;
        this.interlock = interlock;
        this.targets = targets;
        this.assessmentProperties = assessmentProperties;
    }

    @PostMapping("/assess")
    public Assessment assess(@RequestBody AssessRequest request) {
        if (request.escalateCost == null && request.costWrongAct == null && request.confidenceThreshold == null) {
            return assessor.assess(request.telemetry, request.previous, targets);
        }
        AssessmentProperties override = new AssessmentProperties();
        override.setEscalateCost(request.escalateCost != null
                ? request.escalateCost : assessmentProperties.getEscalateCost());
        override.setCostWrongAct(request.costWrongAct != null
                ? request.costWrongAct : assessmentProperties.getCostWrongAct());
        override.setConfidenceThreshold(request.confidenceThreshold != null
                ? request.confidenceThreshold : assessmentProperties.getConfidenceThreshold());
        return assessor.assess(request.telemetry, request.previous, targets, override);
    }

    @PostMapping("/interlock")
    public InterlockResult interlock(@RequestBody Telemetry telemetry) {
        return interlock.check(telemetry, targets);
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ok");
        body.put("service", "labguard-edge");
        return body;
    }
}