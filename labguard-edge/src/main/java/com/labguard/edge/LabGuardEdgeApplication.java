package com.labguard.edge;

import com.labguard.edge.assess.AssessmentProperties;
import com.labguard.edge.audit.AuditProperties;
import com.labguard.edge.audit.ObsProperties;
import com.labguard.edge.command.CommandProperties;
import com.labguard.edge.config.LabGuardRedisProperties;
import com.labguard.edge.config.MqttProperties;
import com.labguard.edge.domain.EnvTargets;
import com.labguard.edge.iotda.IotdaProperties;
import com.labguard.edge.laya.LayaProperties;
import com.labguard.edge.llm.LlmProperties;
import com.labguard.edge.pipeline.PipelineProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

/** LabGuard 边缘决策进程入口。 */
@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties({AssessmentProperties.class, LabGuardRedisProperties.class,
        MqttProperties.class, CommandProperties.class, PipelineProperties.class,
        AuditProperties.class, ObsProperties.class, IotdaProperties.class,
        LayaProperties.class, LlmProperties.class, EnvTargets.class})
public class LabGuardEdgeApplication {

    public static void main(String[] args) {
        SpringApplication.run(LabGuardEdgeApplication.class, args);
    }
}