package com.labguard.edge.store;

/** 任务状态存储：按 taskId 保存最新状态字符串，带 TTL，用于闭环任务跟踪。 */
public interface TaskStateStore {

    void save(String taskId, String state);

    String load(String taskId);
}