package com.labguard.edge.persistence;

import com.labguard.edge.assess.Assessment;
import com.labguard.edge.domain.Telemetry;

/** 一条待异步落库或查询返回的遥测记录（携带当帧决策摘要）。 */
public class TelemetryRecord {

    private Long id;
    private Long seq;
    private Double tempC;
    private Double humidityPct;
    private Integer lightLux;
    private Integer smokePct;
    private Integer windowPct;
    private Integer fanPct;
    private Integer lightPct;
    private String safety;
    private String source;
    private String decisionAction;
    private Double decisionConfidence;
    private Double degradeRisk;
    private long receivedAt;

    public TelemetryRecord() {
    }

    /** 把归一化遥测与当帧评估转为落库记录；NaN / 无穷大统一清洗为 null，避免 JDBC 批量写入异常。 */
    public static TelemetryRecord from(Telemetry telemetry, Assessment assessment, long receivedAt) {
        TelemetryRecord record = new TelemetryRecord();
        record.seq = telemetry.seq;
        record.tempC = cleanDouble(telemetry.tempC, 2);
        record.humidityPct = cleanDouble(telemetry.humidityPct, 2);
        record.lightLux = cleanInt(telemetry.lux);
        record.smokePct = cleanInt(telemetry.smokePpm);
        record.windowPct = cleanInt(telemetry.windowPct);
        record.fanPct = cleanInt(telemetry.fanPct);
        record.lightPct = cleanInt(telemetry.lightPct);
        record.safety = truncate(telemetry.safety, 16);
        record.source = truncate(telemetry.source, 16);
        if (assessment != null) {
            record.decisionAction = assessment.getAction() == null ? null : assessment.getAction().name();
            record.decisionConfidence = cleanDouble(assessment.getConfidence(), 3);
            record.degradeRisk = cleanDouble(assessment.getDegradeRisk(), 3);
        }
        record.receivedAt = receivedAt > 0 ? receivedAt : System.currentTimeMillis();
        return record;
    }

    static Double cleanDouble(double value, int scale) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return null;
        }
        double factor = Math.pow(10, scale);
        return Math.round(value * factor) / factor;
    }

    static Integer cleanInt(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return null;
        }
        return (int) Math.round(value);
    }

    private static String truncate(String text, int maxLen) {
        if (text == null) {
            return null;
        }
        return text.length() <= maxLen ? text : text.substring(0, maxLen);
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getSeq() {
        return seq;
    }

    public void setSeq(Long seq) {
        this.seq = seq;
    }

    public Double getTempC() {
        return tempC;
    }

    public void setTempC(Double tempC) {
        this.tempC = tempC;
    }

    public Double getHumidityPct() {
        return humidityPct;
    }

    public void setHumidityPct(Double humidityPct) {
        this.humidityPct = humidityPct;
    }

    public Integer getLightLux() {
        return lightLux;
    }

    public void setLightLux(Integer lightLux) {
        this.lightLux = lightLux;
    }

    public Integer getSmokePct() {
        return smokePct;
    }

    public void setSmokePct(Integer smokePct) {
        this.smokePct = smokePct;
    }

    public Integer getWindowPct() {
        return windowPct;
    }

    public void setWindowPct(Integer windowPct) {
        this.windowPct = windowPct;
    }

    public Integer getFanPct() {
        return fanPct;
    }

    public void setFanPct(Integer fanPct) {
        this.fanPct = fanPct;
    }

    public Integer getLightPct() {
        return lightPct;
    }

    public void setLightPct(Integer lightPct) {
        this.lightPct = lightPct;
    }

    public String getSafety() {
        return safety;
    }

    public void setSafety(String safety) {
        this.safety = safety;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public String getDecisionAction() {
        return decisionAction;
    }

    public void setDecisionAction(String decisionAction) {
        this.decisionAction = decisionAction;
    }

    public Double getDecisionConfidence() {
        return decisionConfidence;
    }

    public void setDecisionConfidence(Double decisionConfidence) {
        this.decisionConfidence = decisionConfidence;
    }

    public Double getDegradeRisk() {
        return degradeRisk;
    }

    public void setDegradeRisk(Double degradeRisk) {
        this.degradeRisk = degradeRisk;
    }

    public long getReceivedAt() {
        return receivedAt;
    }

    public void setReceivedAt(long receivedAt) {
        this.receivedAt = receivedAt;
    }
}
