package com.example.bank.payment;

import com.example.bank.contracts.PayrollBatchEvent;
import com.example.bank.contracts.PayrollProtocol;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.common.message.Message;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A06 真实 MySQL 回归（不替代真实 Broker 联调）：受理唯一约束、重放/冲突、跨批明细防重、
 * 并发提交、持久化任务与消费去重、中断续跑、分页脱敏与恢复扫描。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "bank.payroll.mq.enabled=false", "bank.payroll.recovery.enabled=false", "bank.auth.enforce=false",
        "spring.datasource.hikari.maximum-pool-size=12"
})
@ActiveProfiles("test")
@ContextConfiguration(classes = {PaymentApplication.class, A06PayrollAcceptanceIntegrationTest.FakeConfig.class})
class A06PayrollAcceptanceIntegrationTest {

    private static final String TENANT = "T-ENT-A";
    private static final PayrollIdentity ID = new PayrollIdentity("P-ENT-A-OP", TENANT, Set.of("ENTERPRISE_OPERATOR"),
            Set.of("ACC-CORP-A"));
    private static final ObjectMapper M = new ObjectMapper();

    @Autowired PayrollService service;
    @Autowired PayrollDistributionService distributor;
    @Autowired PayrollRecoveryService recovery;
    @Autowired PayrollAcceptanceTxHandler txHandler;
    @Autowired PayrollProperties properties;
    @Autowired FakeTransport transport;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        A06TestDb.clean(A06TestDb.cleaner());
        transport.clear();
        properties.getTest().setStopAfterDistributedItems(0);
        properties.getTest().setDelayBeforeSendMs(0);
        properties.getRecovery().setStaleSeconds(1);
    }

    @AfterEach
    void noHangingTasks() {
        properties.getTest().setStopAfterDistributedItems(0);
        properties.getTest().setDelayBeforeSendMs(0);
    }

    private static String body(String clientBatchNo, String... items) {
        if (items.length == 0) items = new String[]{"WAGE-001:10000", "WAGE-002:20000"};
        long total = 0;
        StringBuilder detail = new StringBuilder();
        for (int i = 0; i < items.length; i++) {
            String[] p = items[i].split(":");
            long amount = Long.parseLong(p[1]);
            String paymentStatus = p.length > 2 ? p[2] : "UNPAID";
            total += amount;
            if (i > 0) detail.append(',');
            detail.append("{\"clientItemNo\":\"").append(p[0]).append("\",\"payeeRef\":\"BEN-")
                    .append(100 + i).append("\",\"amountFen\":").append(amount);
            if (!"OMIT".equals(paymentStatus)) {
                detail.append(",\"paymentStatus\":\"").append(paymentStatus).append('"');
            }
            detail.append('}');
        }
        return "{\"clientBatchNo\":\"" + clientBatchNo + "\",\"payerAccountId\":\"ACC-CORP-A\",\"currency\":\"CNY\"," +
                "\"totalCount\":" + items.length + ",\"totalFen\":" + total + ",\"approvalStatus\":\"APPROVED\"," +
                "\"nonce\":\"n-1\",\"timestamp\":\"2027-01-01T00:00:00Z\",\"items\":[" + detail + "]}";
    }

    private static String bodyWithTopStatus(String clientBatchNo, String topPaymentStatus, String... items) {
        String json = body(clientBatchNo, items);
        if (topPaymentStatus == null) return json;
        return json.replace("\"approvalStatus\":\"APPROVED\",",
                "\"approvalStatus\":\"APPROVED\",\"paymentStatus\":\"" + topPaymentStatus + "\",");
    }

    private PayrollDtos.PayrollBatchResponse accept(String json) {
        return service.accept(json.getBytes(StandardCharsets.UTF_8), ID, "Bearer synthetic-ledger-token", "trace-" + UUID.randomUUID());
    }

    @Test
    void acceptsOncePersistsCommitDecisionAndReplaysOriginalAfterResponseLoss() {
        var first = accept(body("PAYROLL-202612-01"));
        assertEquals("ACCEPTED", first.status());
        assertEquals(2, first.acceptedCount());
        assertEquals(0, first.pendingPaymentCount());
        assertEquals(2, first.pendingDistributionCount());
        assertEquals(0, first.paidCount());
        assertEquals(PayrollProtocol.batchNo(TENANT, "PAYROLL-202612-01"), first.batchNo());
        assertEquals(1, transport.sent.size());
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_batch"));
        assertEquals(2, count("SELECT COUNT(*) FROM payroll_item"));
        assertEquals(0, count("SELECT COUNT(*) FROM payroll_payment_task"));
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_tx_decision WHERE state='COMMIT'"));
        assertNotNull(transport.sent.get(0).transactionId());

        String sameWithNewMetadata = body("PAYROLL-202612-01").replace("n-1", "n-2")
                .replace("2027-01-01T00:00:00Z", "2027-01-01T00:00:09Z");
        var replay = accept(sameWithNewMetadata);
        assertEquals(first.batchNo(), replay.batchNo());
        assertTrue(replay.replayed());
        assertEquals("ACCEPTED", replay.status());
        assertEquals(1, transport.sent.size(), "原样重试不应再发半消息");
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_batch"));
        assertEquals(2, count("SELECT COUNT(*) FROM payroll_item"));
    }

    @Test
    void sameBatchNumberDifferentEconomicsConflictsWithoutASecondBatch() {
        accept(body("PAYROLL-CONFLICT"));
        PaymentException ex = assertThrows(PaymentException.class,
                () -> accept(body("PAYROLL-CONFLICT", "WAGE-001:10000", "WAGE-002:20001")));
        assertEquals(409, ex.getStatus());
        assertEquals("IDEMPOTENCY_CONFLICT", ex.getCode());
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_batch"));
        assertEquals(2, count("SELECT COUNT(*) FROM payroll_item"));
        assertEquals(1, transport.sent.size());
    }

    @Test
    void sameItemInAnotherBatchIsRejectedAndDatabaseUniqueConstraintHolds() {
        accept(body("PAYROLL-A", "WAGE-CROSS:100"));
        PaymentException ex = assertThrows(PaymentException.class,
                () -> accept(body("PAYROLL-B", "WAGE-CROSS:100")));
        assertEquals(409, ex.getStatus());
        assertEquals("ITEM_ALREADY_USED", ex.getCode());
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_batch"));
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_item"));
        org.springframework.dao.DuplicateKeyException direct = assertThrows(
                org.springframework.dao.DuplicateKeyException.class,
                () -> jdbc.update("INSERT INTO payroll_item (batch_id, tenant_id, client_item_no, payee_ref, payee_ref_mask, " +
                        "amount_fen, currency, status, created_at, updated_at) SELECT batch_id, tenant_id, client_item_no, " +
                        "'BEN-999', '****', 1, 'CNY', 'ACCEPTED', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3) FROM payroll_item LIMIT 1"));
        assertTrue(direct.getMessage().contains("uk_payroll_item_tenant_client_no")
                || direct.getMessage().contains("Duplicate entry"));
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_item"));
    }

    @Test
    void concurrentSameSubmissionProducesOneBatchAndOneSetOfItems() throws Exception {
        String json = body("PAYROLL-CONCURRENT", "WAGE-C1:100", "WAGE-C2:200", "WAGE-C3:300");
        int n = 8;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<PayrollDtos.PayrollBatchResponse>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                return accept(json);
            }));
        }
        start.countDown();
        String batchNo = null;
        for (Future<PayrollDtos.PayrollBatchResponse> f : futures) {
            PayrollDtos.PayrollBatchResponse r = f.get(20, TimeUnit.SECONDS);
            if (batchNo == null) batchNo = r.batchNo();
            assertEquals(batchNo, r.batchNo());
        }
        pool.shutdownNow();
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_batch"));
        assertEquals(3, count("SELECT COUNT(*) FROM payroll_item"));
        assertEquals(0, count("SELECT COUNT(*) FROM payroll_payment_task"));
    }

    @Test
    void concurrentDifferentContentRollsBackLosersAndLeavesNoTasksForThem() throws Exception {
        properties.getTest().setDelayBeforeSendMs(350);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Object>> futures = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            final int n = i;
            Callable<Object> c = () -> {
                start.await();
                try {
                    return accept(body("PAYROLL-RACE", "WAGE-RACE:100", "WAGE-OTHER-" + n + ":10"));
                } catch (PaymentException e) {
                    return e;
                }
            };
            futures.add(pool.submit(c));
        }
        start.countDown();
        int ok = 0, conflict = 0;
        for (Future<Object> f : futures) {
            Object o = f.get(20, TimeUnit.SECONDS);
            if (o instanceof PayrollDtos.PayrollBatchResponse) ok++;
            else if (o instanceof PaymentException e && e.getStatus() == 409) conflict++;
        }
        pool.shutdownNow();
        assertEquals(1, ok);
        assertEquals(2, conflict);
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_batch"));
        assertEquals(2, count("SELECT COUNT(*) FROM payroll_item"));
        assertEquals(2, count("SELECT COUNT(*) FROM payroll_tx_decision WHERE state='ROLLBACK'"));
        assertEquals(0, count("SELECT COUNT(*) FROM payroll_payment_task"));
    }

    @Test
    void distributionIsIdempotentPaginatedAndNeverClaimsPaid() {
        var accepted = accept(body("PAYROLL-DIST", "WAGE-D1:10000", "WAGE-D2:20000", "WAGE-D3:30000"));
        PayrollBatchEvent event = transport.sent.get(0).event();
        distributor.handle(event);
        assertEquals(3, count("SELECT COUNT(*) FROM payroll_payment_task WHERE status='PENDING_PAYMENT'"));
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_inbox"));
        var after = service.getBatch(TENANT, accepted.batchNo());
        assertEquals("PENDING_PAYMENT", after.status());
        assertEquals("DISTRIBUTED", after.distributionStatus());
        assertEquals(3, after.distributedCount());
        assertEquals(3, after.pendingPaymentCount());
        assertEquals(0, after.pendingDistributionCount());
        assertEquals(0, after.paidCount());
        assertEquals(0, after.failedCount());
        assertEquals(0, after.unknownCount());
        admin("UPDATE payroll_batch SET status='PENDING_PAYMENT' WHERE batch_no=?", accepted.batchNo());

        distributor.handle(event);
        distributor.handle(event);
        assertEquals(3, count("SELECT COUNT(*) FROM payroll_payment_task"));
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_inbox"));

        var page1 = service.getItems(TENANT, accepted.batchNo(), null, 2, null);
        assertEquals(2, page1.items().size());
        assertNotNull(page1.nextCursor());
        assertTrue(page1.items().get(0).payeeRefMask().contains("*"));
        var page2 = service.getItems(TENANT, accepted.batchNo(), page1.nextCursor(), 2, null);
        assertEquals(1, page2.items().size());
        assertNull(page2.nextCursor());
        assertEquals(3, page1.items().size() + page2.items().size());
        assertTrue(page1.items().stream().noneMatch(i -> i.toString().contains("BEN-")));

        PaymentException cross = assertThrows(PaymentException.class,
                () -> service.getBatch("T-ENT-B", accepted.batchNo()));
        assertEquals(404, cross.getStatus());
        PaymentException itemCross = assertThrows(PaymentException.class,
                () -> service.getItems("T-ENT-B", accepted.batchNo(), null, 50, null));
        assertEquals(404, itemCross.getStatus());
    }

    @Test
    void interruptedDistributionResumesFromUniqueTasksWithoutLossOrDuplication() {
        var accepted = accept(body("PAYROLL-CRASH", "WAGE-X1:100", "WAGE-X2:200", "WAGE-X3:300"));
        PayrollBatchEvent event = transport.sent.get(0).event();
        properties.getTest().setStopAfterDistributedItems(1);
        assertThrows(PayrollDistributionService.SimulatedCrash.class, () -> distributor.handle(event));
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_payment_task"));
        assertEquals(0, count("SELECT COUNT(*) FROM payroll_inbox"), "inbox 只在整批完成后入账");
        assertEquals("DISTRIBUTING", jdbc.queryForObject(
                "SELECT distribution_status FROM payroll_batch WHERE batch_no=?", String.class, accepted.batchNo()));
        properties.getTest().setStopAfterDistributedItems(0);
        distributor.handle(event);
        assertEquals(3, count("SELECT COUNT(*) FROM payroll_payment_task"));
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_inbox"));
        assertEquals("DISTRIBUTED", jdbc.queryForObject(
                "SELECT distribution_status FROM payroll_batch WHERE batch_no=?", String.class, accepted.batchNo()));
    }

    @Test
    void staleAcceptedBatchIsReplayedWithOriginalBusinessKeyAndDuplicateRedeliveryIsSafe() {
        var accepted = accept(body("PAYROLL-STALE", "WAGE-S1:100", "WAGE-S2:200"));
        jdbc.update("UPDATE payroll_batch SET created_at=DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 5 SECOND), " +
                "updated_at=DATE_SUB(UTC_TIMESTAMP(3), INTERVAL 5 SECOND) WHERE batch_no=?", accepted.batchNo());
        int recovered = recovery.recoverStaleOnce(Instant.now().plusSeconds(2));
        assertEquals(1, recovered);
        assertEquals(1, transport.redeliveries.size());
        PayrollBatchEvent again = transport.redeliveries.get(0);
        assertEquals(transport.sent.get(0).businessKey(), again.businessKey());
        assertTrue(again.eventId().compareTo(transport.sent.get(0).eventId()) != 0);
        assertEquals(PayrollProtocol.EVENT_REDELIVER, again.eventType());
        distributor.handle(again);
        distributor.handle(again);
        assertEquals(2, count("SELECT COUNT(*) FROM payroll_payment_task"));
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_inbox"));
        assertEquals(0, recovery.recoverStaleOnce(Instant.now().plusSeconds(20)),
                "已分发批次不再补投");
    }

    @Test
    void upstreamPaidAndUnapprovedRecordsDoNotReachTransportOrDatabase() {
        String paid = body("PAYROLL-PAID").replace("UNPAID", "PAID");
        PaymentException ex = assertThrows(PaymentException.class, () -> accept(paid));
        assertEquals(409, ex.getStatus());
        assertEquals("UPSTREAM_ALREADY_PAID", ex.getCode());
        String pending = body("PAYROLL-PENDING").replace("\"APPROVED\"", "\"PENDING\"");
        PaymentException ex2 = assertThrows(PaymentException.class, () -> accept(pending));
        assertEquals(422, ex2.getStatus());
        assertEquals("UPSTREAM_NOT_APPROVED", ex2.getCode());
        assertEquals(0, count("SELECT COUNT(*) FROM payroll_batch"));
        assertEquals(0, count("SELECT COUNT(*) FROM payroll_payment_task"));
        assertTrue(transport.sent.isEmpty());
    }

    private void assertRejectedBeforeSideEffects(String clientBatchNo, String expectedCode, String json) {
        PaymentException ex = assertThrows(PaymentException.class, () -> accept(json));
        assertEquals(409, ex.getStatus());
        assertEquals(expectedCode, ex.getCode());
        assertTrue(transport.sent.isEmpty(), "classification rejection must happen before transport.sendInTransaction");
        String key = TENANT + "#" + clientBatchNo;
        assertEquals(0, count("SELECT COUNT(*) FROM payroll_batch WHERE business_key=?", key));
        assertEquals(0, count("SELECT COUNT(*) FROM payroll_item i JOIN payroll_batch b ON b.id=i.batch_id " +
                "WHERE b.business_key=?", key));
        assertEquals(0, count("SELECT COUNT(*) FROM payroll_tx_decision WHERE business_key=?", key));
        assertEquals(0, count("SELECT COUNT(*) FROM payroll_payment_task t JOIN payroll_batch b ON b.id=t.batch_id " +
                "WHERE b.business_key=?", key));
        assertEquals(0, count("SELECT COUNT(*) FROM payroll_inbox WHERE business_key=?", key));
        assertEquals(0, count("SELECT COUNT(*) FROM payroll_tx_check_log WHERE business_key=?", key));
    }

    @Test
    void topLevelPaidOrUnknownAndExplicitItemConflictsRejectBeforeHalfMessageOrDatabaseWrite() {
        assertRejectedBeforeSideEffects("R1-TOP-PAID", "UPSTREAM_ALREADY_PAID",
                bodyWithTopStatus("R1-TOP-PAID", "PAID", "R1-ROW-PAID:133:UNPAID"));
        assertRejectedBeforeSideEffects("R1-TOP-UNKNOWN", "UPSTREAM_PAYMENT_STATUS_UNCONFIRMED",
                bodyWithTopStatus("R1-TOP-UNKNOWN", "UNKNOWN", "R1-ROW-UNKNOWN:133:UNPAID"));
        assertRejectedBeforeSideEffects("R1-ITEM-PAID", "UPSTREAM_ALREADY_PAID",
                bodyWithTopStatus("R1-ITEM-PAID", "UNPAID", "R1-ROW-ITEM-PAID:133:PAID"));
        assertRejectedBeforeSideEffects("R1-ITEM-UNKNOWN", "UPSTREAM_PAYMENT_STATUS_UNCONFIRMED",
                bodyWithTopStatus("R1-ITEM-UNKNOWN", "UNPAID", "R1-ROW-ITEM-UNKNOWN:133:UNKNOWN"));
    }

    @Test
    void mixedStatusesAndOmittedItemInheritanceRejectTheWholeBatch() {
        assertRejectedBeforeSideEffects("R1-MIX-PAID", "UPSTREAM_ALREADY_PAID",
                body("R1-MIX-PAID", "R1-MIX-ROW-1:133:UNPAID", "R1-MIX-ROW-2:133:PAID"));
        assertRejectedBeforeSideEffects("R1-MIX-PRIORITY", "UPSTREAM_ALREADY_PAID",
                bodyWithTopStatus("R1-MIX-PRIORITY", "UNPAID", "R1-MIX-ROW-3:133:UNKNOWN", "R1-MIX-ROW-4:133:PAID"));
        assertRejectedBeforeSideEffects("R1-TOP-PAID-AND-ITEM-UNKNOWN", "UPSTREAM_ALREADY_PAID",
                bodyWithTopStatus("R1-TOP-PAID-AND-ITEM-UNKNOWN", "PAID", "R1-MIX-ROW-5:133:UNKNOWN"));
        assertRejectedBeforeSideEffects("R1-TOP-UNKNOWN-AND-ITEM-PAID", "UPSTREAM_ALREADY_PAID",
                bodyWithTopStatus("R1-TOP-UNKNOWN-AND-ITEM-PAID", "UNKNOWN", "R1-MIX-ROW-6:133:PAID"));
        assertRejectedBeforeSideEffects("R1-INHERIT-PAID", "UPSTREAM_ALREADY_PAID",
                bodyWithTopStatus("R1-INHERIT-PAID", "PAID", "R1-INHERIT-ROW-PAID:133:OMIT"));
        assertRejectedBeforeSideEffects("R1-INHERIT-UNKNOWN", "UPSTREAM_PAYMENT_STATUS_UNCONFIRMED",
                bodyWithTopStatus("R1-INHERIT-UNKNOWN", "UNKNOWN", "R1-INHERIT-ROW-UNKNOWN:133:OMIT"));
        assertRejectedBeforeSideEffects("R1-MIX-UNKNOWN", "UPSTREAM_PAYMENT_STATUS_UNCONFIRMED",
                bodyWithTopStatus("R1-MIX-UNKNOWN", "UNPAID", "R1-MIX-ROW-7:133:UNKNOWN", "R1-MIX-ROW-8:133:UNPAID"));
    }

    @Test
    void correctedPaidRequestCanBeReacceptedByOriginalBusinessNumbersAndConsumesOnce() {
        String client = "R1-CORRECT-PAID";
        String item = "R1-CORRECT-ROW-PAID";
        assertRejectedBeforeSideEffects(client, "UPSTREAM_ALREADY_PAID",
                bodyWithTopStatus(client, "PAID", item + ":133:UNPAID"));

        String corrected = bodyWithTopStatus(client, "UNPAID", item + ":133:UNPAID");
        var accepted = accept(corrected);
        assertEquals("ACCEPTED", accepted.status());
        assertEquals(1, transport.sent.size());
        var replay = accept(corrected);
        assertTrue(replay.replayed());
        assertEquals(accepted.batchNo(), replay.batchNo());
        assertEquals(1, transport.sent.size());

        PayrollBatchEvent event = transport.sent.get(0).event();
        distributor.handle(event);
        distributor.handle(event);
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_batch WHERE client_batch_no=?", client));
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_item i JOIN payroll_batch b ON b.id=i.batch_id " +
                "WHERE b.client_batch_no=?", client));
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_payment_task t JOIN payroll_batch b ON b.id=t.batch_id " +
                "WHERE b.client_batch_no=?", client));
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_inbox WHERE business_key=?", TENANT + "#" + client));
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_tx_decision WHERE business_key=? AND state='COMMIT'",
                TENANT + "#" + client));
        assertEquals(0, count("SELECT COUNT(*) FROM payroll_tx_decision WHERE business_key=? AND state='ROLLBACK'",
                TENANT + "#" + client));
    }

    @Test
    void correctedUnknownRequestCanBeReacceptedUsingDocumentedOmittedStatusDefaults() {
        String client = "R1-CORRECT-UNKNOWN";
        String item = "R1-CORRECT-ROW-UNKNOWN";
        assertRejectedBeforeSideEffects(client, "UPSTREAM_PAYMENT_STATUS_UNCONFIRMED",
                bodyWithTopStatus(client, "UNKNOWN", item + ":133:UNPAID"));

        String correctedDocumentedDefault = body(client, item + ":133:OMIT");
        var accepted = accept(correctedDocumentedDefault);
        assertEquals("ACCEPTED", accepted.status());
        assertEquals(1, transport.sent.size());
        assertTrue(accept(correctedDocumentedDefault).replayed());
        distributor.handle(transport.sent.get(0).event());
        distributor.handle(transport.sent.get(0).event());
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_batch WHERE client_batch_no=?", client));
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_payment_task t JOIN payroll_batch b ON b.id=t.batch_id " +
                "WHERE b.client_batch_no=?", client));
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_inbox WHERE business_key=?", TENANT + "#" + client));
    }

    @Test
    void allUnpaidInheritedAndDocumentedDefaultLegalControlsKeepSingleTaskSet() {
        String explicitUnpaid = bodyWithTopStatus("R1-LEGAL-EXPLICIT", "UNPAID",
                "R1-LEGAL-ROW-1:133:UNPAID");
        String inheritedUnpaid = bodyWithTopStatus("R1-LEGAL-INHERIT", "UNPAID",
                "R1-LEGAL-ROW-2:133:OMIT");
        String documentedDefault = body("R1-LEGAL-DEFAULT", "R1-LEGAL-ROW-3:133:OMIT");

        for (String json : new String[]{explicitUnpaid, inheritedUnpaid, documentedDefault}) {
            assertEquals("ACCEPTED", accept(json).status());
        }
        assertEquals(3, transport.sent.size());
        for (PayrollAcceptanceContext sent : transport.sent) {
            distributor.handle(sent.event());
            distributor.handle(sent.event());
        }
        assertTrue(accept(explicitUnpaid).replayed());
        assertTrue(accept(inheritedUnpaid).replayed());
        assertTrue(accept(documentedDefault).replayed());
        assertEquals(3, transport.sent.size(), "legal retries must not send more half messages");
        assertEquals(3, count("SELECT COUNT(*) FROM payroll_batch"));
        assertEquals(3, count("SELECT COUNT(*) FROM payroll_item"));
        assertEquals(3, count("SELECT COUNT(*) FROM payroll_payment_task"));
        assertEquals(3, count("SELECT COUNT(*) FROM payroll_inbox"));
        assertEquals(3, count("SELECT COUNT(*) FROM payroll_tx_decision WHERE state='COMMIT'"));
        assertEquals(0, count("SELECT COUNT(*) FROM payroll_tx_decision WHERE state='ROLLBACK'"));
    }

    private int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private void admin(String sql, Object arg) {
        jdbc.update(sql, arg);
    }

    @TestConfiguration
    static class FakeConfig {
        @Bean
        @Primary
        LedgerAccountClient fakeLedger() {
            return (bearer, accountId) -> new LedgerAccountClient.AccountSnapshot(accountId, "CNY", "ACTIVE");
        }

        @Bean
        @Primary
        FakeTransport fakeTransport(PayrollAcceptanceTxHandler handler, ObjectMapper mapper) {
            return new FakeTransport(handler, mapper);
        }
    }

    static class FakeTransport implements PayrollTransport {
        private final PayrollAcceptanceTxHandler handler;
        private final ObjectMapper mapper;
        final List<PayrollAcceptanceContext> sent = new ArrayList<>();
        final List<PayrollBatchEvent> redeliveries = new ArrayList<>();

        FakeTransport(PayrollAcceptanceTxHandler handler, ObjectMapper mapper) {
            this.handler = handler;
            this.mapper = mapper;
        }

        void clear() {
            sent.clear();
            redeliveries.clear();
        }

        @Override
        public PayrollTxOutcome sendInTransaction(PayrollAcceptanceContext context) {
            try {
                Message message = new Message(PayrollProtocol.TOPIC, PayrollProtocol.TAG,
                        context.getBusinessKey(), mapper.writeValueAsBytes(context.event()));
                message.setKeys(context.getBusinessKey());
                message.setTransactionId("TX-" + UUID.randomUUID());
                var state = handler.executeLocalTransaction(message, context);
                sent.add(context);
                if (state == org.apache.rocketmq.client.producer.LocalTransactionState.COMMIT_MESSAGE) {
                    return context.outcome();
                }
                if (state == org.apache.rocketmq.client.producer.LocalTransactionState.ROLLBACK_MESSAGE) {
                    return PayrollTxOutcome.REJECTED;
                }
                return PayrollTxOutcome.UNKNOWN;
            } catch (Exception e) {
                throw new PaymentException(503, "MQ_UNAVAILABLE", "模拟事务消息发送失败", true);
            }
        }

        @Override
        public void sendRedelivery(PayrollBatchEvent event) {
            redeliveries.add(event);
        }
    }
}
