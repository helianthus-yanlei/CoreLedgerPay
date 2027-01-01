package com.example.bank.ledger.service;

import com.example.bank.ledger.repository.AuditLogMapper;
import com.example.bank.ledger.repository.entity.AuditLogEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * 基础审计写入（只追加）。detail 只写业务摘要，不写证件引用等敏感字段。
 */
@Service
public class AuditService {

    private final AuditLogMapper auditLogMapper;
    private final TransactionTemplate requiresNewTx;
    private final Clock clock;

    public AuditService(AuditLogMapper auditLogMapper, PlatformTransactionManager transactionManager, Clock clock) {
        this.auditLogMapper = auditLogMapper;
        this.clock = clock;
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** 加入调用方当前事务（无事务时自动提交）。 */
    public void record(String entityType, String entityId, String action, String actor, String traceId,
                       String bizNo, String detail) {
        auditLogMapper.insert(newAudit(entityType, entityId, action, actor, traceId, bizNo, detail, nowUtc()));
    }

    /** 在独立新事务中写入（用于原事务已回滚后的幂等冲突留痕，以及幂等重放记录）。 */
    public void recordInNewTransaction(String entityType, String entityId, String action, String actor,
                                       String traceId, String bizNo, String detail) {
        requiresNewTx.executeWithoutResult(status ->
                auditLogMapper.insert(newAudit(entityType, entityId, action, actor, traceId, bizNo, detail, nowUtc())));
    }

    private AuditLogEntity newAudit(String entityType, String entityId, String action, String actor,
                                    String traceId, String bizNo, String detail, LocalDateTime now) {
        AuditLogEntity entity = new AuditLogEntity();
        entity.setEntityType(entityType);
        entity.setEntityId(entityId);
        entity.setAction(action);
        entity.setActor(actor);
        entity.setTraceId(traceId);
        entity.setBizNo(bizNo);
        entity.setDetail(detail);
        entity.setCreatedAt(now);
        return entity;
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
    }
}
