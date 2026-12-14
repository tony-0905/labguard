package com.labguard.edge.assess;

/** 决策动作：本地不动作 / 本地动作 / 升级云端（或人工）深度分析。 */
public enum Action {
    NOOP,
    ACT,
    ESCALATE
}