package com.labguard.edge.api;

import com.labguard.edge.domain.Telemetry;

/** /api/assess 请求体：当前遥测 + 可选上一条遥测（用于趋势）+ 可选门控演练参数覆盖。 */
public class AssessRequest {

    public Telemetry telemetry;
    public Telemetry previous;
    /** 可选演练覆盖参数，null 时沿用全局配置。 */
    public Double escalateCost;
    public Double costWrongAct;
    public Double confidenceThreshold;
}