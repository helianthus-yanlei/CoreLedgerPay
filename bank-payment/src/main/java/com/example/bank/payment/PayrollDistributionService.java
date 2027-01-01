package com.example.bank.payment;

import com.example.bank.contracts.PayrollBatchEvent;
import com.example.bank.contracts.PayrollProtocol;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;

/**
 * A06 consumer business effect. Each item transaction persists its unique PENDING_PAYMENT task and progress;
 * redelivery resumes unfinished items. The inbox row is written only after every unique task exists.
 */
@Service
public class PayrollDistributionService {
    private final PayrollRepository repo;
    private final PayrollProperties props;
    private final TransactionTemplate tx;

    public PayrollDistributionService(PayrollRepository repo, PayrollProperties props,
                                      PlatformTransactionManager transactionManager) {
        this.repo = repo;
        this.props = props;
        this.tx = new TransactionTemplate(transactionManager);
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public void handle(PayrollBatchEvent event) {
        validate(event);
        if (repo.inboxExists(PayrollProtocol.CONSUMER_GROUP, event.businessKey())) {
            repo.recordDuplicateInboxAttempt(PayrollProtocol.CONSUMER_GROUP, event.businessKey(), Instant.now());
            return;
        }
        PayrollRepository.BatchRecord batch = repo.findByBusinessKey(event.businessKey())
                .orElseThrow(() -> new IllegalStateException("payroll batch not found for committed event"));
        verifyBatch(event, batch);
        List<Long> itemIds = repo.findItemIds(batch.id());
        int processed = 0;
        for (Long itemId : itemIds) {
            sleepTestDelay();
            tx.executeWithoutResult(status -> {
                PayrollRepository.BatchRecord locked = repo.lockByBusinessKey(event.businessKey())
                        .orElseThrow(() -> new IllegalStateException("payroll batch disappeared"));
                verifyBatch(event, locked);
                PayrollRepository.ItemRecord item = repo.lockItem(itemId)
                        .orElseThrow(() -> new IllegalStateException("payroll item disappeared"));
                if (item.batchId() != locked.id() || !item.tenantId().equals(event.tenantId())) {
                    throw new IllegalStateException("payroll item does not belong to event batch");
                }
                Instant now = Instant.now();
                if ("ACCEPTED".equals(item.status())) {
                    String taskNo = PayrollFingerprint.taskNo(locked.batchNo(), item.clientItemNo());
                    repo.insertTaskIfAbsent(item, taskNo, now);
                    repo.markItemPendingPayment(item.id(), now);
                }
                repo.refreshProgress(locked.id(), now);
            });
            processed++;
            int stop = props.getTest().getStopAfterDistributedItems();
            if (stop > 0 && processed >= stop) {
                throw new SimulatedCrash("simulated interruption after " + processed + " committed item task(s)");
            }
        }
        tx.executeWithoutResult(status -> {
            PayrollRepository.BatchRecord locked = repo.lockByBusinessKey(event.businessKey())
                    .orElseThrow(() -> new IllegalStateException("payroll batch disappeared"));
            verifyBatch(event, locked);
            Instant now = Instant.now();
            repo.refreshProgress(locked.id(), now);
            int items = repo.countItems(locked.id());
            int tasks = repo.countTasks(locked.id());
            if (items == 0 || tasks != items) {
                throw new IllegalStateException("payroll distribution incomplete; broker must redeliver");
            }
            int inserted = repo.insertInboxIfAbsent(PayrollProtocol.CONSUMER_GROUP, event.businessKey(),
                    event.batchNo(), event.eventType(), event.eventId(), now);
            if (inserted == 0) {
                repo.recordDuplicateInboxAttempt(PayrollProtocol.CONSUMER_GROUP, event.businessKey(), now);
            }
        });
    }

    private void sleepTestDelay() {
        int delay = props.getTest().getItemDelayMs();
        if (delay <= 0) return;
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("payroll distribution interrupted");
        }
    }

    private static void validate(PayrollBatchEvent event) {
        if (event == null || !PayrollProtocol.SCHEMA_VERSION.equals(event.schemaVersion())
                || !(PayrollProtocol.EVENT_ACCEPTED.equals(event.eventType())
                || PayrollProtocol.EVENT_REDELIVER.equals(event.eventType()))
                || blank(event.tenantId()) || blank(event.batchNo()) || blank(event.businessKey())
                || blank(event.eventId()) || !"CNY".equals(event.currency()) || event.totalCount() < 1
                || event.totalCount() > UpstreamPayrollAdapter.MAX_ITEMS || event.totalFen() <= 0) {
            throw new IllegalArgumentException("invalid payroll batch event");
        }
    }

    private static void verifyBatch(PayrollBatchEvent event, PayrollRepository.BatchRecord batch) {
        if (!batch.batchNo().equals(event.batchNo()) || !batch.tenantId().equals(event.tenantId())
                || !batch.businessKey().equals(event.businessKey()) || !batch.currency().equals(event.currency())
                || batch.totalCount() != event.totalCount() || batch.totalFen() != event.totalFen()) {
            throw new IllegalStateException("payroll event does not match authoritative batch");
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    /** Only thrown by the explicitly configured test interruption control. */
    public static class SimulatedCrash extends RuntimeException {
        public SimulatedCrash(String message) {
            super(message);
        }
    }
}
