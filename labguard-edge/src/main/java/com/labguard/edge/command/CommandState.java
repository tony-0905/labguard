package com.labguard.edge.command;

/** 命令生命周期状态：从下发到 ACK 回执，超时由查询时判定。 */
public enum CommandState {
    PENDING,
    PUBLISHED,
    APPLIED,
    ACCEPTED,
    REJECTED,
    TIMEOUT,
    FAILED
}
