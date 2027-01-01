package com.example.bank.ledger;

import com.example.bank.ledger.closure.ClosureDependencyResult;
import com.example.bank.ledger.support.ApiTestBase;
import com.example.bank.ledger.support.ClosureStandInConfig;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A02-R1 P0-02 回归：即使外部依赖替身全部 CLEAR，销户申请与完成事务都必须锁定并核对本地证据：
 * 未完成交付的取款（PENDING）、交付不明（UNKNOWN）及其关联待处理差错、以及账户受限状态（须先解除限制）。
 * 仅当全部取款已 DELIVERED、无待处理差错、账户为 ACTIVE 且其他条件满足时才允许 CLOSED。
 */
@Import(ClosureStandInConfig.class)
class ClosureLocalEvidenceStandInTest extends ApiTestBase {

    @BeforeEach
    void externalCheckersClear() {
        ClosureStandInConfig.clear();
        ClosureStandInConfig.set(ClosureStandInConfig.PAYMENT, ClosureDependencyResult.State.CLEAR, "no payment instruction in flight");
        ClosureStandInConfig.set(ClosureStandInConfig.CLEARING, ClosureDependencyResult.State.CLEAR, "no open exception case");
    }

    @Test
    void closureRejectsPendingUnknownAndPendingDiscrepancyEvenWhenExternalCheckersAreClear() {
        JsonNode till = newTill();
        String tillId = till.get("tillId").asText();
        String sessionId = newSession(tillId).get("sessionId").asText();

        // 1) 支取已记账、交付仍 PENDING：即使外部两项 CLEAR 也必须拒绝销户
        String account1 = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-D1-" + uid(), account1, 100L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        String withdrawal1 = "SLIP-W1-" + uid();
        assertThat(withdraw(withdrawal1, account1, 100L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        assertThat(get("/v1/accounts/" + account1 + "/balance").getBody().get("bookFen").asLong()).isZero();

        String reqPending = "REQ-CL-PENDING-" + uid();
        ResponseEntity<JsonNode> pendingRejected = post("/v1/accounts/" + account1 + "/closures",
                body("requestNo", reqPending, "approvalNo", "APR-" + uid()), "trace-" + uid());
        assertThat(pendingRejected.getStatusCode().value()).isEqualTo(422);
        assertThat(pendingRejected.getBody().get("code").asText()).isEqualTo("ACCOUNT_HAS_PENDING_WITHDRAWAL");
        assertThat(get("/v1/accounts/" + account1).getBody().get("status").asText()).isEqualTo("ACTIVE");
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'ACCOUNT_CLOSE' AND biz_no = ?", reqPending)).isZero();
        assertThat(count("SELECT COUNT(*) FROM account_event WHERE account_id = ? AND event_type = 'CLOSING_REQUESTED'", account1)).isZero();
        assertThat(count("SELECT COUNT(*) FROM account_event WHERE account_id = ? AND event_type = 'CLOSED'", account1)).isZero();

        // 2) 交付不明（UNKNOWN + 待处理差错 PENDING）：即使外部两项 CLEAR 也必须拒绝销户
        ResponseEntity<JsonNode> unknown = post("/v1/cash-withdrawals/" + withdrawal1 + "/delivery",
                body("requestNo", "REQ-DLVU-" + uid(), "outcome", "UNKNOWN", "confirmationRef", "CONF-" + uid()), "trace-" + uid());
        assertThat(unknown.getStatusCode().value()).isEqualTo(200);
        assertThat(unknown.getBody().get("deliveryState").asText()).isEqualTo("UNKNOWN");
        assertThat(count("SELECT COUNT(*) FROM till_discrepancy WHERE slip_no = ? AND kind = 'DELIVERY_UNKNOWN' AND status = 'PENDING'", withdrawal1)).isEqualTo(1);

        String reqUnknown = "REQ-CL-UNKNOWN-" + uid();
        ResponseEntity<JsonNode> unknownRejected = post("/v1/accounts/" + account1 + "/closures",
                body("requestNo", reqUnknown, "approvalNo", "APR-" + uid()), "trace-" + uid());
        assertThat(unknownRejected.getStatusCode().value()).isEqualTo(422);
        assertThat(unknownRejected.getBody().get("code").asText()).isEqualTo("ACCOUNT_HAS_UNKNOWN_DELIVERY");
        assertThat(get("/v1/accounts/" + account1).getBody().get("status").asText()).isEqualTo("ACTIVE");
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'ACCOUNT_CLOSE' AND biz_no = ?", reqUnknown)).isZero();
        assertThat(count("SELECT COUNT(*) FROM account_event WHERE account_id = ? AND event_type = 'CLOSED'", account1)).isZero();

        // 3) 对照：取款已 DELIVERED、无待处理差错且其他条件满足 -> 允许完成销户
        String account2 = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-D2-" + uid(), account2, 100L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        String withdrawal2 = "SLIP-W2-" + uid();
        assertThat(withdraw(withdrawal2, account2, 100L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        assertThat(post("/v1/cash-withdrawals/" + withdrawal2 + "/delivery",
                body("requestNo", "REQ-DL2-" + uid(), "outcome", "DELIVERED", "confirmationRef", "CONF-" + uid()), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        ResponseEntity<JsonNode> completed = post("/v1/accounts/" + account2 + "/closures",
                body("requestNo", "REQ-CL-OK-" + uid(), "approvalNo", "APR-" + uid()), "trace-" + uid());
        assertThat(completed.getStatusCode().value()).isEqualTo(200);
        assertThat(completed.getBody().get("status").asText()).isEqualTo("CLOSED");
        assertThat(completed.getBody().get("closureStatus").asText()).isEqualTo("COMPLETED");
        assertThat(get("/v1/accounts/" + account2).getBody().get("status").asText()).isEqualTo("CLOSED");
        assertThat(count("SELECT COUNT(*) FROM account_event WHERE account_id = ? AND event_type = 'CLOSED'", account2)).isEqualTo(1);

        // 4) 取款已 DELIVERED 但存在关联的待处理差错（异常遗留状态）：同样必须阻断销户
        String account3 = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-D3-" + uid(), account3, 100L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        String withdrawal3 = "SLIP-W3-" + uid();
        assertThat(withdraw(withdrawal3, account3, 100L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        assertThat(post("/v1/cash-withdrawals/" + withdrawal3 + "/delivery",
                body("requestNo", "REQ-DL3-" + uid(), "outcome", "DELIVERED", "confirmationRef", "CONF-" + uid()), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        jdbcTemplate.update("INSERT INTO till_discrepancy (discrepancy_id, kind, status, till_id, session_id, slip_no, count_id, amount_fen, detail, created_at) "
                        + "VALUES (?, 'DELIVERY_UNKNOWN', 'PENDING', ?, ?, ?, NULL, ?, 'test-injected legacy pending discrepancy', UTC_TIMESTAMP(3))",
                "DSP-LEGACY-" + uid(), tillId, sessionId, withdrawal3, 100L);
        String reqDiscrepancy = "REQ-CL-DSP-" + uid();
        ResponseEntity<JsonNode> discrepancyRejected = post("/v1/accounts/" + account3 + "/closures",
                body("requestNo", reqDiscrepancy, "approvalNo", "APR-" + uid()), "trace-" + uid());
        assertThat(discrepancyRejected.getStatusCode().value()).isEqualTo(422);
        assertThat(discrepancyRejected.getBody().get("code").asText()).isEqualTo("ACCOUNT_HAS_PENDING_DISCREPANCY");
        assertThat(get("/v1/accounts/" + account3).getBody().get("status").asText()).isEqualTo("ACTIVE");
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'ACCOUNT_CLOSE' AND biz_no = ?", reqDiscrepancy)).isZero();
        assertThat(count("SELECT COUNT(*) FROM account_event WHERE account_id = ? AND event_type = 'CLOSED'", account3)).isZero();
    }

    @Test
    void restrictedAccountsCannotBypassReleaseToClose() {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        for (String action : new String[]{"DEBIT_BLOCK", "BLOCK_ALL"}) {
            String accountId = newCustomerAccount("PERSONAL");
            assertThat(deposit("SLIP-D-" + uid(), accountId, 100L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
            String withdrawal = "SLIP-W-" + uid();
            assertThat(withdraw(withdrawal, accountId, 100L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
            assertThat(post("/v1/cash-withdrawals/" + withdrawal + "/delivery",
                    body("requestNo", "REQ-DL-" + uid(), "outcome", "DELIVERED", "confirmationRef", "CONF-" + uid()), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
            assertThat(restrict(accountId, action, "REQ-REST-" + uid(), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
            String restrictedStatus = get("/v1/accounts/" + accountId).getBody().get("status").asText();
            assertThat(restrictedStatus).isIn("DEBIT_BLOCKED", "BLOCKED");

            String req = "REQ-CL-RESTRICTED-" + uid();
            ResponseEntity<JsonNode> rejected = post("/v1/accounts/" + accountId + "/closures",
                    body("requestNo", req, "approvalNo", "APR-" + uid()), "trace-" + uid());
            assertThat(rejected.getStatusCode().value()).isEqualTo(409);
            assertThat(rejected.getBody().get("code").asText()).isEqualTo("ACCOUNT_STATE_CONFLICT");
            assertThat(get("/v1/accounts/" + accountId).getBody().get("status").asText()).isEqualTo(restrictedStatus);
            assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'ACCOUNT_CLOSE' AND biz_no = ?", req)).isZero();
            assertThat(count("SELECT COUNT(*) FROM account_event WHERE account_id = ? AND event_type IN ('CLOSING_REQUESTED','CLOSED')", accountId)).isZero();

            // 必须先解除限制回到 ACTIVE，之后才可销户
            assertThat(restrict(accountId, "RELEASE", "REQ-REL-" + uid(), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
            ResponseEntity<JsonNode> closed = post("/v1/accounts/" + accountId + "/closures",
                    body("requestNo", "REQ-CL-AFTER-RELEASE-" + uid(), "approvalNo", "APR-" + uid()), "trace-" + uid());
            assertThat(closed.getStatusCode().value()).isEqualTo(200);
            assertThat(closed.getBody().get("status").asText()).isEqualTo("CLOSED");
        }
    }

    @Test
    void concurrentConfirmAndClosureNeverLeaveClosedAccountWithUndeliveredSlip() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 4; i++) {
                JsonNode till = newTill();
                String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
                String accountId = newCustomerAccount("PERSONAL");
                assertThat(deposit("SLIP-CF-D-" + uid(), accountId, 100L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
                String slipNo = "SLIP-CF-W-" + uid();
                assertThat(withdraw(slipNo, accountId, 100L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

                Map<String, Object> deliveryBody = body("requestNo", "REQ-CF-DLV-" + uid(), "outcome", "DELIVERED",
                        "confirmationRef", "CONF-" + uid());
                Map<String, Object> closureBody = body("requestNo", "REQ-CF-CL-" + uid(), "approvalNo", "APR-" + uid());
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch go = new CountDownLatch(1);
                Future<ResponseEntity<JsonNode>> confirmFuture = pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    return post("/v1/cash-withdrawals/" + slipNo + "/delivery", new HashMap<>(deliveryBody), "trace-" + uid());
                });
                Future<ResponseEntity<JsonNode>> closeFuture = pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    return post("/v1/accounts/" + accountId + "/closures", new HashMap<>(closureBody), "trace-" + uid());
                });
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                go.countDown();
                ResponseEntity<JsonNode> confirmResp = confirmFuture.get(30, TimeUnit.SECONDS);
                ResponseEntity<JsonNode> closeResp = closeFuture.get(30, TimeUnit.SECONDS);

                assertThat(confirmResp.getStatusCode().value()).isEqualTo(200);
                assertThat(confirmResp.getBody().get("deliveryState").asText()).isEqualTo("DELIVERED");
                int closeStatus = closeResp.getStatusCode().value();
                assertThat(closeStatus).isIn(200, 422);
                String deliveryState = get("/v1/cash-withdrawals/" + slipNo).getBody().get("deliveryState").asText();
                String accountStatus = get("/v1/accounts/" + accountId).getBody().get("status").asText();
                assertThat(deliveryState).isEqualTo("DELIVERED");
                if (closeStatus == 200) {
                    assertThat(closeResp.getBody().get("status").asText()).isEqualTo("CLOSED");
                    assertThat(accountStatus).isEqualTo("CLOSED");
                } else {
                    assertThat(closeResp.getBody().get("code").asText()).isEqualTo("ACCOUNT_HAS_PENDING_WITHDRAWAL");
                    assertThat(accountStatus).isEqualTo("ACTIVE");
                    ResponseEntity<JsonNode> retry = post("/v1/accounts/" + accountId + "/closures",
                            body("requestNo", "REQ-CF-RETRY-" + uid(), "approvalNo", "APR-" + uid()), "trace-" + uid());
                    assertThat(retry.getStatusCode().value()).isEqualTo(200);
                    assertThat(retry.getBody().get("status").asText()).isEqualTo("CLOSED");
                }
                // 任何情况下：账户 CLOSED 时该账户不存在未送达的在途取款；CLOSED 事件与交付事件各仅一次
                assertThat(count("SELECT COUNT(*) FROM cash_slip s JOIN account a ON a.customer_id = s.account_id "
                        + "WHERE s.account_id = ? AND a.status = 'CLOSED' AND s.slip_type = 'WITHDRAWAL' AND s.delivery_state <> 'DELIVERED'", accountId)).isZero();
                assertThat(count("SELECT COUNT(*) FROM account_event WHERE account_id = ? AND event_type = 'CLOSED'", accountId)).isEqualTo(1);
                assertThat(count("SELECT COUNT(*) FROM cash_delivery_event WHERE slip_no = ?", slipNo)).isEqualTo(1);
                // 同一账户所有取款单据最终均为 DELIVERED
                assertThat(count("SELECT COUNT(*) FROM cash_slip WHERE account_id = ? AND slip_type = 'WITHDRAWAL' AND delivery_state <> 'DELIVERED'", accountId)).isZero();
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
