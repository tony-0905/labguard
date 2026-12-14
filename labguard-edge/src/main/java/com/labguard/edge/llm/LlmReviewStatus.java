package com.labguard.edge.llm;

/** 云端大模型复核记录生命周期状态（模式 A：人工审核采纳或忽略）。 */
public enum LlmReviewStatus {
    PENDING,
    ADOPTED,
    DISMISSED,
    FAILED
}
