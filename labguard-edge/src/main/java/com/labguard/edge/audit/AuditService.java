package com.labguard.edge.audit;

/** 审计写入抽象：默认 no-op，配置开启后写 RDS。 */
public interface AuditService {

    void record(AuditEvent event);
}
