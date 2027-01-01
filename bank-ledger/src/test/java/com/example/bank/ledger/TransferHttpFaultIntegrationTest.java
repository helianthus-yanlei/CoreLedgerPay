package com.example.bank.ledger;

import com.example.bank.ledger.repository.AccountMapper;
import com.example.bank.ledger.support.ApiTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

/**
 * A03-R1 P1-02：真实 HTTP 下的中途故障（付款方余额已更新、收款方余额写入前）必须返回统一、安全、可追踪的 5xx 业务错误，
 * 并保留事务回滚与“结果未知时以原业务号查单/重试”语义。故障仅通过测试用 @MockitoSpyBean 注入（经 SqlSessionTemplate
 * 取得真实 Mapper 委托），生产代码不含任何故障开关。既有分录写入故障用例保留在 TransferFaultInjectionTest。
 */
class TransferHttpFaultIntegrationTest extends ApiTestBase {

    @MockitoSpyBean
    private AccountMapper accountMapper;

    @Autowired
    private SqlSessionTemplate sqlSessionTemplate;

    private AccountMapper realAccountMapper;

    @BeforeEach
    void setUpRealMapper() {
        realAccountMapper = sqlSessionTemplate.getMapper(AccountMapper.class);
    }

    @AfterEach
    void resetSpy() {
        Mockito.reset(accountMapper);
    }

    @Test
    void httpFailureAfterPayerBalanceUpdatedReturnsSafe5xxAndOriginalNumberRetryOrQuerySucceeds() {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        // 固定锁序按 account_id 升序更新：确保付款方排序在前，使“付款方余额已更新、收款方余额写入前”故障真实发生
        String payer;
        String payee;
        do {
            payer = newCustomerAccount("PERSONAL");
            payee = newCustomerAccount("CORPORATE");
        } while (payer.compareTo(payee) >= 0);
        assertThat(payer.compareTo(payee)).isLessThan(0);
        assertThat(deposit("SLIP-HTTP-FAULT-FUND-" + uid(), payer, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        long payerVersion = version(payer);
        long payeeVersion = version(payee);

        String transferNo = "RV-HTTP-FAULT-" + uid();
        String traceId = "trace-http-fault-" + uid();
        Map<String, Object> body = body("transferNo", transferNo, "payerAccountId", payer, "payeeRef", payee, "amountFen", 30000L, "currency", "CNY");

        AtomicInteger updateCalls = new AtomicInteger();
        doAnswer(invocation -> {
            int call = updateCalls.incrementAndGet();
            if (call == 2) {
                // 第 1 次 updateBalance = 付款方（扣方）已真实更新并写入旧余额；第 2 次（收款方）写入前注入故障
                throw new RuntimeException("injected failure after payer balance updated before payee balance written");
            }
            return realAccountMapper.updateBalance((String) invocation.getArgument(0),
                    ((Number) invocation.getArgument(1)).longValue(), ((Number) invocation.getArgument(2)).longValue(),
                    (LocalDateTime) invocation.getArgument(3));
        }).when(accountMapper).updateBalance(anyString(), anyLong(), anyLong(), any());

        ResponseEntity<JsonNode> failed = post("/v1/transfers", body, traceId);
        assertThat(updateCalls.get()).isEqualTo(2);
        assertThat(failed.getStatusCode().value()).isEqualTo(500);
        JsonNode error = failed.getBody();
        assertThat(error).isNotNull();
        assertThat(error.get("code").asText()).isEqualTo("TRANSFER_OUTCOME_UNKNOWN");
        assertThat(error.get("bizNo").asText()).isEqualTo(transferNo);
        assertThat(error.get("traceId").asText()).isEqualTo(traceId);
        assertThat(error.get("retryable").asBoolean()).isTrue();
        assertThat(error.get("message").asText()).isNotBlank().contains("原业务号");
        String raw = error.toString().toLowerCase();
        assertThat(raw).doesNotContain("injected").doesNotContain("sql").doesNotContain("exception").doesNotContain("stack");

        // 完整回滚：双方余额/版本、凭证、分录、幂等指令、业务占位、审计均无变化
        assertThat(book(payer)).isEqualTo(100000L);
        assertThat(book(payee)).isZero();
        assertThat(version(payer)).isEqualTo(payerVersion);
        assertThat(version(payee)).isEqualTo(payeeVersion);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", transferNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TRANSFER' AND biz_no = ?", transferNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'INTERNAL_POST' AND biz_no = ?", transferNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM transfer_order WHERE payer_account_id = ? AND transfer_no = ?", payer, transferNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE biz_no = ?", transferNo)).isZero();

        // 故障解除后：以原业务号同参重试成功一次（第一次事务已完整回滚，不占用业务号）
        Mockito.reset(accountMapper);
        delegateUpdateBalance();
        ResponseEntity<JsonNode> retried = post("/v1/transfers", body, "trace-" + uid());
        assertThat(retried.getStatusCode().value()).isEqualTo(200);
        assertThat(retried.getBody().get("replayed").asBoolean()).isFalse();
        String journalNo = retried.getBody().get("journalNo").asText();
        assertThat(journalNo).startsWith("JRN-");
        assertThat(book(payer)).isEqualTo(70000L);
        assertThat(book(payee)).isEqualTo(30000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE journal_type = 'TRANSFER' AND biz_no = ?", transferNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ?", journalNo)).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM transfer_order WHERE payer_account_id = ? AND transfer_no = ? AND journal_no = ? AND client_id = ?", payer, transferNo, journalNo, CLIENT)).isEqualTo(1);

        // 结果明确后：同参重放返回原凭证；原调用方查单 200；其他调用方查单 404、重发 409 且不泄露凭证
        ResponseEntity<JsonNode> replay = post("/v1/transfers", body, "trace-" + uid());
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(replay.getBody().get("journalNo").asText()).isEqualTo(journalNo);
        ResponseEntity<JsonNode> ownQuery = getAs("/v1/transactions/" + transferNo + "?type=TRANSFER", CLIENT);
        assertThat(ownQuery.getStatusCode().value()).isEqualTo(200);
        assertThat(ownQuery.getBody().get("journalNo").asText()).isEqualTo(journalNo);
        ResponseEntity<JsonNode> foreignQuery = getAs("/v1/transactions/" + transferNo + "?type=TRANSFER", "OTHER-HTTP-FAULT");
        assertThat(foreignQuery.getStatusCode().value()).isEqualTo(404);
        ResponseEntity<JsonNode> foreignRetry = post("/v1/transfers", body, "OTHER-HTTP-FAULT", "trace-" + uid());
        assertThat(foreignRetry.getStatusCode().value()).isEqualTo(409);
        assertThat(foreignRetry.getBody().get("code").asText()).isEqualTo("TRANSFER_NUMBER_CONFLICT");
        assertThat(foreignRetry.getBody().get("journalNo")).isNull();
        assertThat(book(payer)).isEqualTo(70000L);
        assertThat(book(payee)).isEqualTo(30000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", transferNo)).isEqualTo(1);
    }

    private void delegateUpdateBalance() {
        doAnswer(invocation -> realAccountMapper.updateBalance((String) invocation.getArgument(0),
                ((Number) invocation.getArgument(1)).longValue(), ((Number) invocation.getArgument(2)).longValue(),
                (LocalDateTime) invocation.getArgument(3)))
                .when(accountMapper).updateBalance(anyString(), anyLong(), anyLong(), any());
    }

    private long book(String accountId) {
        return get("/v1/accounts/" + accountId + "/balance").getBody().get("bookFen").asLong();
    }

    private long version(String accountId) {
        Long value = jdbcTemplate.queryForObject("SELECT version FROM account WHERE account_id = ?", Long.class, accountId);
        return value == null ? 0L : value;
    }
}
