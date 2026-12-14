package com.labguard.edge.audit;

/** 日志归档抽象：RDS 开启时把同一条审计事件同步归档到 OBS 或本地文件。 */
public interface ArchiveService {

    void archive(AuditEvent event);
}
