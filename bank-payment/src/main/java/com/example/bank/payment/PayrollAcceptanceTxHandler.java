package com.example.bank.payment;

import com.example.bank.contracts.PayrollProtocol;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageConst;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Optional;
import java.util.Set;

/**
 * A06 local transaction + primary-DB checkback.
 * Commit path atomically writes batch/items/decision. Explicit conflicts write a ROLLBACK decision in a
 * separate committed transaction. Any DB outage or unresolved state returns UNKNOW so RocketMQ checks back.
 */
@Component
public class PayrollAcceptanceTxHandler {
    private static final Logger log = LoggerFactory.getLogger(PayrollAcceptanceTxHandler.class);
    private final PayrollRepository repo;
    private final PayrollProperties props;
    private final TransactionTemplate tx;
    private final TransactionTemplate rollbackTx;

    public PayrollAcceptanceTxHandler(PayrollRepository repo, PayrollProperties props,
                                      PlatformTransactionManager transactionManager) {
        this.repo = repo;
        this.props = props;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.rollbackTx = new TransactionTemplate(transactionManager);
        this.rollbackTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.rollbackTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public LocalTransactionState executeLocalTransaction(Message message, Object arg) {
        if (!(arg instanceof PayrollAcceptanceContext ctx)) {
            log.warn("payroll local transaction missing context");
            return LocalTransactionState.UNKNOW;
        }
        String txId = transactionId(message);
        ctx.setTransactionId(txId);
        if (txId == null || txId.isBlank() || !ctx.getBusinessKey().equals(message.getKeys())) {
            log.warn("payroll local transaction identity mismatch");
            return LocalTransactionState.UNKNOW;
        }
        Instant now = Instant.now();
        try {
            tx.executeWithoutResult(status -> commitOrReplay(ctx, txId, now));
            return LocalTransactionState.COMMIT_MESSAGE;
        } catch (RollbackSignal signal) {
            try {
                rollbackTx.executeWithoutResult(status -> repo.insertDecision(txId, group(), ctx.getBusinessKey(),
                        "ROLLBACK", null, ctx.getFingerprint(), now));
                ctx.outcome(PayrollTxOutcome.REJECTED);
                ctx.reject(signal.code, signal.getMessage());
                return LocalTransactionState.ROLLBACK_MESSAGE;
            } catch (DataAccessException e) {
                ctx.outcome(PayrollTxOutcome.UNKNOWN);
                log.warn("payroll rollback decision persistence unavailable txId={} cause={}", txId, e.getClass().getSimpleName());
                return LocalTransactionState.UNKNOW;
            }
        } catch (DataAccessException e) {
            return resolveDatabaseConflictOrUnknown(ctx, txId, now, e);
        } catch (RuntimeException e) {
            ctx.outcome(PayrollTxOutcome.UNKNOWN);
            log.warn("payroll local transaction unresolved txId={} cause={}", txId, e.getClass().getSimpleName());
            return LocalTransactionState.UNKNOW;
        }
    }

    private void commitOrReplay(PayrollAcceptanceContext ctx, String txId, Instant now) {
        Optional<PayrollRepository.BatchRecord> existing = repo.lockByClient(ctx.getTenantId(),
                ctx.getBatch().clientBatchNo());
        if (existing.isPresent()) {
            PayrollRepository.BatchRecord old = existing.get();
            if (!old.fingerprint().equals(ctx.getFingerprint()) || !old.batchNo().equals(ctx.getBatchNo())) {
                throw new RollbackSignal("IDEMPOTENCY_CONFLICT", "同一 clientBatchNo 的并发请求内容不一致");
            }
            repo.insertDecision(txId, group(), ctx.getBusinessKey(), "COMMIT", old.batchNo(), ctx.getFingerprint(), now);
            ctx.outcome(PayrollTxOutcome.REPLAYED);
            return;
        }
        Set<String> used = repo.findExistingItemNos(ctx.getTenantId(),
                ctx.getBatch().items().stream().map(UpstreamPayrollAdapter.Item::clientItemNo).toList());
        if (!used.isEmpty()) {
            throw new RollbackSignal("ITEM_ALREADY_USED", "明细号在该企业范围内已使用；并发换批次请求被拒绝");
        }
        long batchId = repo.insertBatch(ctx, now);
        repo.insertItems(batchId, ctx.getTenantId(), ctx.getBatch(), now);
        repo.insertDecision(txId, group(), ctx.getBusinessKey(), "COMMIT", ctx.getBatchNo(), ctx.getFingerprint(), now);
        ctx.outcome(PayrollTxOutcome.ACCEPTED);
    }

    /**
     * A concurrent unique-index race rolls back the first transaction. A fresh transaction then observes the
     * committed winner and records the current message's own COMMIT(replay) or ROLLBACK decision.
     */
    private LocalTransactionState resolveDatabaseConflictOrUnknown(PayrollAcceptanceContext ctx, String txId,
                                                                   Instant now, DataAccessException original) {
        try {
            tx.executeWithoutResult(status -> {
                Optional<PayrollRepository.BatchRecord> existing = repo.findByClient(ctx.getTenantId(),
                        ctx.getBatch().clientBatchNo());
                if (existing.isPresent()) {
                    PayrollRepository.BatchRecord old = existing.get();
                    if (old.fingerprint().equals(ctx.getFingerprint()) && old.batchNo().equals(ctx.getBatchNo())) {
                        repo.insertDecision(txId, group(), ctx.getBusinessKey(), "COMMIT", old.batchNo(),
                                ctx.getFingerprint(), now);
                        ctx.outcome(PayrollTxOutcome.REPLAYED);
                    } else {
                        repo.insertDecision(txId, group(), ctx.getBusinessKey(), "ROLLBACK", null,
                                ctx.getFingerprint(), now);
                        ctx.outcome(PayrollTxOutcome.REJECTED);
                        ctx.reject("IDEMPOTENCY_CONFLICT", "同一 clientBatchNo 的并发请求内容不一致");
                    }
                    return;
                }
                Set<String> used = repo.findExistingItemNos(ctx.getTenantId(),
                        ctx.getBatch().items().stream().map(UpstreamPayrollAdapter.Item::clientItemNo).toList());
                if (!used.isEmpty()) {
                    repo.insertDecision(txId, group(), ctx.getBusinessKey(), "ROLLBACK", null,
                            ctx.getFingerprint(), now);
                    ctx.outcome(PayrollTxOutcome.REJECTED);
                    ctx.reject("ITEM_ALREADY_USED", "明细号在该企业范围内已使用；并发换批次请求被拒绝");
                    return;
                }
                throw new IllegalStateException("unresolved payroll database conflict");
            });
        } catch (RuntimeException e) {
            ctx.outcome(PayrollTxOutcome.UNKNOWN);
            log.warn("payroll conflict resolution unavailable txId={} cause={}", txId,
                    e.getClass().getSimpleName());
            return LocalTransactionState.UNKNOW;
        }
        return ctx.outcome() == PayrollTxOutcome.REPLAYED
                ? LocalTransactionState.COMMIT_MESSAGE
                : ctx.outcome() == PayrollTxOutcome.REJECTED
                ? LocalTransactionState.ROLLBACK_MESSAGE : LocalTransactionState.UNKNOW;
    }

    /**
     * Broker checkback uses the original transaction id + business key and reads only the primary payment DB.
     * The check log records only ids and decisions, never payloads or payee references.
     */
    public LocalTransactionState checkLocalTransaction(MessageExt message) {
        String txId = transactionId(message);
        String businessKey = message.getKeys();
        if (txId == null || txId.isBlank() || businessKey == null || businessKey.isBlank()) {
            log.warn("PAYROLL_CHECKBACK transactionId={} businessKey={} decision=UNKNOWN reason=MISSING_IDENTITY",
                    txId, businessKey);
            return LocalTransactionState.UNKNOW;
        }
        Instant now = Instant.now();
        try {
            Optional<PayrollRepository.DecisionRecord> found = repo.findDecision(txId, group());
            if (found.isEmpty()) {
                return logAndReturn(txId, businessKey, "UNKNOWN", "UNKNOWN", "NO_DECISION", now);
            }
            PayrollRepository.DecisionRecord d = found.get();
            if (!d.businessKey().equals(businessKey)) {
                return logAndReturn(txId, businessKey, "UNKNOWN", "UNKNOWN", "KEY_MISMATCH", now);
            }
            if ("ROLLBACK".equals(d.state())) {
                if (repo.existsBatchByBusinessKey(businessKey)) {
                    return logAndReturn(txId, businessKey, "UNKNOWN", "UNKNOWN", "ROLLBACK_BUT_BATCH_EXISTS", now);
                }
                return logAndReturn(txId, businessKey, "ROLLBACK", "ROLLBACK", "EXPLICIT_ROLLBACK", now);
            }
            if ("COMMIT".equals(d.state())) {
                Optional<PayrollRepository.BatchRecord> b = repo.findByBusinessKey(businessKey);
                if (b.isEmpty() || !b.get().batchNo().equals(d.batchNo())
                        || !b.get().fingerprint().equals(d.fingerprint())) {
                    return logAndReturn(txId, businessKey, "UNKNOWN", "UNKNOWN", "COMMIT_BATCH_MISMATCH", now);
                }
                return logAndReturn(txId, businessKey, "COMMIT", "COMMIT", "COMMITTED_BATCH_VERIFIED", now);
            }
            return logAndReturn(txId, businessKey, "UNKNOWN", "UNKNOWN", "DECISION_STATE_INVALID", now);
        } catch (DataAccessException e) {
            log.warn("PAYROLL_CHECKBACK transactionId={} businessKey={} decision=UNKNOWN reason=DB_UNAVAILABLE cause={}",
                    txId, businessKey, e.getClass().getSimpleName());
            return LocalTransactionState.UNKNOW;
        } catch (RuntimeException e) {
            log.warn("PAYROLL_CHECKBACK transactionId={} businessKey={} decision=UNKNOWN reason=CHECK_ERROR cause={}",
                    txId, businessKey, e.getClass().getSimpleName());
            return LocalTransactionState.UNKNOW;
        }
    }

    private LocalTransactionState logAndReturn(String txId, String businessKey, String observed, String result,
                                               String reason, Instant now) {
        repo.insertCheckLog(txId, group(), businessKey, observed, result, reason, now);
        log.info("PAYROLL_CHECKBACK transactionId={} businessKey={} decision={} reason={}",
                txId, businessKey, result, reason);
        return "COMMIT".equals(result) ? LocalTransactionState.COMMIT_MESSAGE
                : "ROLLBACK".equals(result) ? LocalTransactionState.ROLLBACK_MESSAGE
                : LocalTransactionState.UNKNOW;
    }

    private String group() {
        return props.getMq().getProducerGroup();
    }

    private static String transactionId(Message message) {
        String id = message.getTransactionId();
        if (id == null || id.isBlank()) id = message.getProperty(MessageConst.PROPERTY_TRANSACTION_ID);
        if (id == null || id.isBlank()) id = message.getProperty(MessageConst.PROPERTY_UNIQ_CLIENT_MESSAGE_ID_KEYIDX);
        return id;
    }

    private static final class RollbackSignal extends RuntimeException {
        private final String code;
        RollbackSignal(String code, String message) {
            super(message);
            this.code = code;
        }
    }
}
