package com.labguard.edge.store;

import com.labguard.edge.domain.Telemetry;

import java.util.List;

/** 最新遥测滑动窗口：Redis List，左侧最新，按容量裁剪并带 TTL。 */
public interface TelemetryWindowStore {

    /** 写入一条遥测到窗口头部。 */
    void push(Telemetry telemetry);

    /** 读取最近 limit 条（最新在前）。 */
    List<Telemetry> recent(int limit);

    /** 窗口在 Redis 中的键名。 */
    String key();
}