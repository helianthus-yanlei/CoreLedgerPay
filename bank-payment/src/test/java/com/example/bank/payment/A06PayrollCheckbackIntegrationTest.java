package com.example.bank.payment;

import com.example.bank.contracts.PayrollProtocol;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.apache.rocketmq.common.message.MessageExt;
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
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A06 主库事务决议回查：原事务号+业务键，Commit/Rollback/缺失均按决议返回并留脱敏日志。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "bank.payroll.mq.enabled=false", "bank.payroll.recovery.enabled=false", "bank.auth.enforce=false",
        "spring.datasource.hikari.maximum-pool-size=6"
})
@ActiveProfiles("test")
@ContextConfiguration(classes = {PaymentApplication.class, A06PayrollCheckbackIntegrationTest.FakeConfig.class})
class A06PayrollCheckbackIntegrationTest {
    private static final PayrollIdentity ID = new PayrollIdentity("P-OP", "T-ENT-A", Set.of("ENTERPRISE_OPERATOR"),
            Set.of("ACC-CORP-A"));
    @Autowired PayrollService service;
    @Autowired PayrollAcceptanceTxHandler handler;
    @Autowired A06PayrollAcceptanceIntegrationTest.FakeTransport transport;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        A06TestDb.clean(A06TestDb.cleaner());
        transport.clear();
    }

    @AfterEach
    void reset() {
        transport.clear();
    }

    private static MessageExt checkMessage(String txId, String key) {
        MessageExt m = new MessageExt();
        m.setTransactionId(txId);
        m.setKeys(key);
        m.setTopic(PayrollProtocol.TOPIC);
        return m;
    }

    @Test
    void committedDecisionReturnsCommitOnlyWhenBatchAndFingerprintMatch() {
        String body = "{\"clientBatchNo\":\"CHECK-COMMIT\",\"payerAccountId\":\"ACC-CORP-A\",\"currency\":\"CNY\"," +
                "\"totalCount\":1,\"totalFen\":100,\"items\":[{\"clientItemNo\":\"W-CHECK-1\",\"payeeRef\":\"BEN-CHECK-1\",\"amountFen\":100}]}";
        service.accept(body.getBytes(StandardCharsets.UTF_8), ID, "Bearer synthetic", "trace-check-commit");
        PayrollAcceptanceContext ctx = transport.sent.get(0);
        assertEquals(LocalTransactionState.COMMIT_MESSAGE,
                handler.checkLocalTransaction(checkMessage(ctx.transactionId(), ctx.getBusinessKey())));
        assertEquals("COMMIT", jdbc.queryForObject(
                "SELECT observed_state FROM payroll_tx_check_log WHERE transaction_id=?", String.class, ctx.transactionId()));
        assertEquals(LocalTransactionState.UNKNOW,
                handler.checkLocalTransaction(checkMessage(ctx.transactionId(), "T-WRONG#CHECK-COMMIT")));
        assertEquals(LocalTransactionState.UNKNOW,
                handler.checkLocalTransaction(checkMessage("TX-NOT-FOUND", ctx.getBusinessKey())));
    }

    @Test
    void explicitRollbackDecisionReturnsRollbackAndLeavesNoBatch() {
        String tx = "TX-ROLLBACK-" + UUID.randomUUID();
        String key = "T-ENT-A#ROLLBACK-1";
        jdbc.update("INSERT INTO payroll_tx_decision (transaction_id, producer_group, business_key, state, batch_no, " +
                        "request_fingerprint, created_at, updated_at) VALUES (?,?,?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))",
                tx, PayrollProtocol.PRODUCER_GROUP, key, "ROLLBACK", null, "a".repeat(64));
        assertEquals(LocalTransactionState.ROLLBACK_MESSAGE,
                handler.checkLocalTransaction(checkMessage(tx, key)));
        assertEquals("ROLLBACK", jdbc.queryForObject(
                "SELECT observed_state FROM payroll_tx_check_log WHERE transaction_id=?", String.class, tx));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM payroll_batch WHERE business_key=?", Integer.class, key));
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
        A06PayrollAcceptanceIntegrationTest.FakeTransport fakeTransport(PayrollAcceptanceTxHandler handler,
                                                                         com.fasterxml.jackson.databind.ObjectMapper mapper) {
            return new A06PayrollAcceptanceIntegrationTest.FakeTransport(handler, mapper);
        }
    }
}
