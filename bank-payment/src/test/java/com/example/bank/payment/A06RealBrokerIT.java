package com.example.bank.payment;

import com.example.bank.contracts.PayrollProtocol;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Real RocketMQ 5.3.2 + isolated MySQL IT. Name ends with IT so it is not part of default surefire;
 * run explicitly after starting the broker and loading the isolated DB env.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "bank.payroll.mq.enabled=true",
        "bank.payroll.mq.namesrv-addr=${BANK_ROCKETMQ_NAMESRV:127.0.0.1:19876}",
        "bank.payroll.mq.topic=BANK_PAYROLL_BATCH_IT_${random.value}",
        "bank.payroll.mq.producer-group=bank-payment-it-tx-${random.value}",
        "bank.payroll.mq.consumer-group=bank-payment-it-consume-${random.value}",
        "bank.payroll.mq.consume-min-threads=1", "bank.payroll.mq.consume-max-threads=1",
        "bank.payroll.recovery.enabled=false", "bank.auth.enforce=false"
})
@ActiveProfiles("test")
@ContextConfiguration(classes = {PaymentApplication.class, A06RealBrokerIT.FakeConfig.class})
class A06RealBrokerIT {
    private static final PayrollIdentity ID = new PayrollIdentity("P-IT", "T-ENT-A", Set.of("ENTERPRISE_OPERATOR"),
            Set.of("ACC-CORP-A"));
    @Autowired PayrollService service;
    @Autowired PayrollProperties properties;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        A06TestDb.clean(A06TestDb.cleaner());
        properties.getTest().setUnknownAfterCommitPrefix("");
        properties.getTest().setDelayBeforeSendMs(0);
        properties.getTest().setStopAfterDistributedItems(0);
    }

    private static String body(String clientBatchNo, String... items) {
        long total = 0;
        StringBuilder detail = new StringBuilder();
        for (int i = 0; i < items.length; i++) {
            String[] p = items[i].split(":");
            long amount = Long.parseLong(p[1]);
            total += amount;
            if (i > 0) detail.append(',');
            detail.append("{\"clientItemNo\":\"").append(p[0]).append("\",\"payeeRef\":\"BEN-").append(200 + i)
                    .append("\",\"amountFen\":").append(amount).append(",\"paymentStatus\":\"UNPAID\"}");
        }
        return "{\"clientBatchNo\":\"" + clientBatchNo + "\",\"payerAccountId\":\"ACC-CORP-A\",\"currency\":\"CNY\"," +
                "\"totalCount\":" + items.length + ",\"totalFen\":" + total + ",\"approvalStatus\":\"APPROVED\"," +
                "\"items\":[" + detail + "]}";
    }

    private PayrollDtos.PayrollBatchResponse accept(String json) {
        return service.accept(json.getBytes(StandardCharsets.UTF_8), ID, "Bearer synthetic-it",
                "it-trace-" + UUID.randomUUID());
    }

    private int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private static void await(BooleanSupplier condition, long timeoutMs, String description) throws Exception {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < end) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(200);
        }
        fail("timeout waiting for " + description);
    }

    @Test
    void realBrokerCheckbackCommitsOnceAndRetryReplaysOriginalBatchAfterLostResponse() throws Exception {
        properties.getTest().setUnknownAfterCommitPrefix("TXCHECK-");
        String client = "TXCHECK-" + UUID.randomUUID();
        String json = body(client, "IT-CHECK-1:12345");
        PaymentException unknown = assertThrows(PaymentException.class, () -> accept(json));
        assertEquals(503, unknown.getStatus());
        assertEquals("ACCEPTANCE_RESULT_UNKNOWN", unknown.getCode());
        await(() -> count("SELECT COUNT(*) FROM payroll_inbox") == 1,
                35000, "real broker transaction checkback -> consumer inbox");
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_batch"));
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_payment_task"));
        assertTrue(count("SELECT COUNT(*) FROM payroll_tx_check_log WHERE observed_state='COMMIT' " +
                "AND reason='COMMITTED_BATCH_VERIFIED'") >= 1);
        assertEquals("PENDING_PAYMENT", jdbc.queryForObject(
                "SELECT status FROM payroll_batch WHERE client_batch_no=?", String.class, client));
        assertEquals(0, count("SELECT COUNT(*) FROM payroll_payment_task WHERE status='PAID'"));

        properties.getTest().setUnknownAfterCommitPrefix("");
        var replay = accept(json);
        assertTrue(replay.replayed());
        assertEquals(PayrollProtocol.batchNo("T-ENT-A", client), replay.batchNo());
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_batch"));
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_payment_task"));
    }

    @Test
    void realHalfMessageForConcurrentDifferentContentRollsBackWithoutTasks() throws Exception {
        properties.getTest().setDelayBeforeSendMs(400);
        String client = "IT-RACE-" + UUID.randomUUID();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Object>> futures = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            final int n = i;
            futures.add(pool.submit(() -> {
                start.await();
                try {
                    return accept(body(client, "IT-RACE-COMMON:100", "IT-RACE-V" + n + ":10"));
                } catch (PaymentException e) {
                    return e;
                }
            }));
        }
        start.countDown();
        int ok = 0, conflict = 0;
        for (Future<Object> f : futures) {
            Object o = f.get(30, TimeUnit.SECONDS);
            if (o instanceof PayrollDtos.PayrollBatchResponse) ok++;
            else if (o instanceof PaymentException e && e.getStatus() == 409) conflict++;
        }
        pool.shutdownNow();
        assertEquals(1, ok);
        assertEquals(2, conflict);
        await(() -> count("SELECT COUNT(*) FROM payroll_inbox") == 1, 30000, "winner message distribution");
        assertTrue(count("SELECT COUNT(*) FROM payroll_tx_decision WHERE state='ROLLBACK'") >= 1,
                "real broker must have at least one explicit rollback decision");
        assertEquals(1, count("SELECT COUNT(*) FROM payroll_batch"));
        assertEquals(2, count("SELECT COUNT(*) FROM payroll_item"));
        assertEquals(2, count("SELECT COUNT(*) FROM payroll_payment_task"));
        assertEquals(2, count("SELECT COUNT(*) FROM payroll_payment_task WHERE status='PENDING_PAYMENT'"));
    }

    @TestConfiguration
    static class FakeConfig {
        @Bean
        @Primary
        LedgerAccountClient fakeLedger() {
            return (bearer, accountId) -> new LedgerAccountClient.AccountSnapshot(accountId, "CNY", "ACTIVE");
        }
    }
}
