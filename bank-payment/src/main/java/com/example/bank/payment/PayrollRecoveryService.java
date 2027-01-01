package com.example.bank.payment;

import com.example.bank.contracts.PayrollBatchEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Scans accepted-but-not-fully-distributed batches after the configured checkback window and republishes
 * normal messages with the original business key. Claiming is durable; a failed send is retried next window.
 */
@Service
public class PayrollRecoveryService {
    private static final Logger log = LoggerFactory.getLogger(PayrollRecoveryService.class);
    private final PayrollRepository repo;
    private final PayrollTransport transport;
    private final PayrollProperties props;
    private final TransactionTemplate tx;

    public PayrollRecoveryService(PayrollRepository repo, PayrollTransport transport, PayrollProperties props,
                                  PlatformTransactionManager transactionManager) {
        this.repo = repo;
        this.transport = transport;
        this.props = props;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public int recoverStaleOnce(Instant now) {
        long seconds = Math.max(0L, props.getRecovery().getStaleSeconds());
        int limit = Math.max(1, Math.min(500, props.getRecovery().getBatchLimit()));
        Instant cutoff = now.minusSeconds(seconds);
        List<PayrollRepository.BatchRecord> claimed = tx.execute(status -> {
            List<Long> ids = repo.lockStaleIds(cutoff, limit);
            List<PayrollRepository.BatchRecord> rows = new ArrayList<>();
            for (Long id : ids) {
                if (repo.claimRedelivery(id, now) == 1) {
                    repo.findById(id).ifPresent(rows::add);
                }
            }
            return rows;
        });
        if (claimed == null || claimed.isEmpty()) return 0;
        int sent = 0;
        for (PayrollRepository.BatchRecord row : claimed) {
            String traceId = "recover-" + UUID.randomUUID();
            PayrollBatchEvent event = PayrollBatchEvent.redelivery(UUID.randomUUID().toString(), row.tenantId(),
                    row.clientBatchNo(), row.batchNo(), row.currency(), row.totalCount(), row.totalFen(),
                    traceId, now.toString());
            try {
                transport.sendRedelivery(event);
                sent++;
                log.info("PAYROLL_REDELIVER batchNo={} businessKey={} attempt={} traceId={}",
                        row.batchNo(), row.businessKey(), row.redeliveryCount(), traceId);
            } catch (RuntimeException e) {
                log.warn("PAYROLL_REDELIVER_FAILED batchNo={} businessKey={} cause={}",
                        row.batchNo(), row.businessKey(), e.getClass().getSimpleName());
            }
        }
        return sent;
    }
}
