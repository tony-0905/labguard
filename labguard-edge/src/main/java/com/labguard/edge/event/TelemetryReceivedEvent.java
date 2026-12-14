package com.labguard.edge.event;

import com.labguard.edge.domain.Telemetry;

/** 一条遥测已经完成归一与窗口写入后发布，供决策流水线消费。 */
public class TelemetryReceivedEvent {

    private final Telemetry telemetry;
    private final Telemetry previous;
    private final String topic;

    public TelemetryReceivedEvent(Telemetry telemetry, Telemetry previous, String topic) {
        this.telemetry = telemetry;
        this.previous = previous;
        this.topic = topic;
    }

    public Telemetry getTelemetry() {
        return telemetry;
    }

    public Telemetry getPrevious() {
        return previous;
    }

    public String getTopic() {
        return topic;
    }
}
