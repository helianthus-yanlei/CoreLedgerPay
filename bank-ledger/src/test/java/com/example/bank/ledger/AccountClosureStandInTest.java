package com.example.bank.ledger;

import com.example.bank.ledger.closure.ClosureDependencyResult;
import com.example.bank.ledger.support.ApiTestBase;
import com.example.bank.ledger.support.ClosureStandInConfig;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A02 销户 + 隔离替身依赖检查（payment-in-flight / clearing-exceptions）真实 HTTP 集成测试：
 * 演示查证未决（PENDING）、不可用（UNAVAILABLE）、查证成功（CLEAR）三种结果，以及并发销户只完成一次。
 */
@Import(ClosureStandInConfig.class)
class AccountClosureStandInTest extends ApiTestBase {

    @BeforeEach
    void resetStandIns() {
        ClosureStandInConfig.clear();
        ClosureStandInConfig.set(ClosureStandInConfig.PAYMENT, ClosureDependencyResult.State.CLEAR, "no payment instruction in flight");
        ClosureStandInConfig.set(ClosureStandInConfig.CLEARING, ClosureDependencyResult.State.CLEAR, "no open exception case");
    }

    private String zeroedAccountWithOpenSession(JsonNode[] sessionOut) {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        sessionOut[0] = till;
        String accountId = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-FUND-" + uid(), accountId, 50000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        String withdrawalSlip = "SLIP-EMPTY-" + uid();
        assertThat(withdraw(withdrawalSlip, accountId, 50000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        // A02-R1：销户要求本地取款已完成交付（DELIVERED）；先完成交付再验证销户依赖检查
        ResponseEntity<JsonNode> delivered = post("/v1/cash-withdrawals/" + withdrawalSlip + "/delivery",
                body("requestNo", "REQ-DLV-EMPTY-" + uid(), "outcome", "DELIVERED", "confirmationRef", "CONF-" + uid()), "trace-" + uid());
        assertThat(delivered.getStatusCode().value()).isEqualTo(200);
        assertThat(delivered.getBody().get("deliveryState").asText()).isEqualTo("DELIVERED");
        assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("bookFen").asLong()).isZero();
        return accountId;
    }

    @Test
    void closureCompletesOnlyAfterAllDependenciesAreClearAndClosedAccountRejectsBusiness() {
        JsonNode[] tillHolder = new JsonNode[1];
        String accountId = zeroedAccountWithOpenSession(tillHolder);
        String req = "REQ-CLOSE-" + uid();
        String approval = "APR-" + uid();
        Map<String, Object> closureBody = body("requestNo", req, "approvalNo", approval);

        // 1) 支付在途未决 -> 202 CLOSING / PENDING_DEPENDENCIES，不得销户
        ClosureStandInConfig.set(ClosureStandInConfig.PAYMENT, ClosureDependencyResult.State.PENDING, "1 payment instruction in flight");
        ResponseEntity<JsonNode> pending = post("/v1/accounts/" + accountId + "/closures", closureBody, "trace-" + uid());
        assertThat(pending.getStatusCode().value()).isEqualTo(202);
        assertThat(pending.getBody().get("status").asText()).isEqualTo("CLOSING");
        assertThat(pending.getBody().get("closureStatus").asText()).isEqualTo("PENDING_DEPENDENCIES");
        assertThat(pending.getBody().get("replayed").asBoolean()).isFalse();
        assertThat(dependencyState(pending.getBody(), ClosureStandInConfig.PAYMENT)).isEqualTo("PENDING");
        assertThat(dependencyState(pending.getBody(), ClosureStandInConfig.CLEARING)).isEqualTo("CLEAR");
        assertThat(pending.getBody().get("explanation").asText()).isNotBlank();
        assertThat(get("/v1/accounts/" + accountId).getBody().get("status").asText()).isEqualTo("CLOSING");

        // 2) 同申请号重试仍为 CLOSING（replayed=true）
        ResponseEntity<JsonNode> retryPending = post("/v1/accounts/" + accountId + "/closures", closureBody, "trace-" + uid());
        assertThat(retryPending.getStatusCode().value()).isEqualTo(202);
        assertThat(retryPending.getBody().get("status").asText()).isEqualTo("CLOSING");
        assertThat(retryPending.getBody().get("replayed").asBoolean()).isTrue();

        // 3) 差错检查不可用 -> 202 CLOSING / PENDING_VERIFICATION（待核实，禁止默认放行）
        ClosureStandInConfig.set(ClosureStandInConfig.PAYMENT, ClosureDependencyResult.State.CLEAR, "no payment instruction in flight");
        ClosureStandInConfig.set(ClosureStandInConfig.CLEARING, ClosureDependencyResult.State.UNAVAILABLE, "clearing service unreachable");
        ResponseEntity<JsonNode> unavailable = post("/v1/accounts/" + accountId + "/closures", closureBody, "trace-" + uid());
        assertThat(unavailable.getStatusCode().value()).isEqualTo(202);
        assertThat(unavailable.getBody().get("status").asText()).isEqualTo("CLOSING");
        assertThat(unavailable.getBody().get("closureStatus").asText()).isEqualTo("PENDING_VERIFICATION");
        assertThat(dependencyState(unavailable.getBody(), ClosureStandInConfig.CLEARING)).isEqualTo("UNAVAILABLE");
        assertThat(get("/v1/accounts/" + accountId).getBody().get("status").asText()).isEqualTo("CLOSING");

        // 4) 全部查证成功 -> 200 CLOSED / COMPLETED（同申请号重试完成）
        ClosureStandInConfig.set(ClosureStandInConfig.CLEARING, ClosureDependencyResult.State.CLEAR, "no open exception case");
        ResponseEntity<JsonNode> completed = post("/v1/accounts/" + accountId + "/closures", closureBody, "trace-" + uid());
        assertThat(completed.getStatusCode().value()).isEqualTo(200);
        assertThat(completed.getBody().get("status").asText()).isEqualTo("CLOSED");
        assertThat(completed.getBody().get("closureStatus").asText()).isEqualTo("COMPLETED");
        assertThat(completed.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(dependencyState(completed.getBody(), ClosureStandInConfig.PAYMENT)).isEqualTo("CLEAR");
        assertThat(dependencyState(completed.getBody(), ClosureStandInConfig.CLEARING)).isEqualTo("CLEAR");
        assertThat(get("/v1/accounts/" + accountId).getBody().get("status").asText()).isEqualTo("CLOSED");
        assertThat(count("SELECT COUNT(*) FROM account_event WHERE account_id = ? AND event_type = 'CLOSING_REQUESTED' AND after_status = 'CLOSING'", accountId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM account_event WHERE account_id = ? AND event_type = 'CLOSED' AND before_status = 'CLOSING' AND after_status = 'CLOSED'", accountId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'CLOSURE_COMPLETED' AND entity_id = ?", accountId)).isEqualTo(1);

        // 5) 已销户后用新申请号再次销户 -> 409；销户后动账全部拒绝
        ResponseEntity<JsonNode> again = post("/v1/accounts/" + accountId + "/closures",
                body("requestNo", "REQ-CLOSE-AGAIN-" + uid(), "approvalNo", "APR-" + uid()), "trace-" + uid());
        assertThat(again.getStatusCode().value()).isEqualTo(409);
        assertThat(again.getBody().get("code").asText()).isEqualTo("ACCOUNT_ALREADY_CLOSED");
        String sessionId = null;
        // 需要活动班次做动账尝试：零余额账户所用的班次仍在 tillHolder 中
        JsonNode till = tillHolder[0];
        sessionId = get("/v1/tills/" + till.get("tillId").asText()).getBody().get("activeSessionId").asText();
        assertThat(sessionId).isNotBlank();

        ResponseEntity<JsonNode> depositClosed = deposit("SLIP-CLOSED-DP-" + uid(), accountId, 100L, sessionId, "trace-" + uid());
        assertThat(depositClosed.getStatusCode().value()).isEqualTo(422);
        assertThat(depositClosed.getBody().get("code").asText()).isEqualTo("ACCOUNT_CLOSED");
        ResponseEntity<JsonNode> withdrawClosed = withdraw("SLIP-CLOSED-WD-" + uid(), accountId, 100L, sessionId, "trace-" + uid());
        assertThat(withdrawClosed.getStatusCode().value()).isEqualTo(422);
        assertThat(withdrawClosed.getBody().get("code").asText()).isEqualTo("ACCOUNT_CLOSED");
        ResponseEntity<JsonNode> holdClosed = hold("HLD-CLOSED-" + uid(), accountId, 100L, "trace-" + uid());
        assertThat(holdClosed.getStatusCode().value()).isEqualTo(422);
        assertThat(holdClosed.getBody().get("code").asText()).isEqualTo("HOLD_NOT_ALLOWED");
        ResponseEntity<JsonNode> restrictClosed = restrict(accountId, "DEBIT_BLOCK", "REQ-REST-CLOSED-" + uid(), "trace-" + uid());
        assertThat(restrictClosed.getStatusCode().value()).isEqualTo(409);
        assertThat(restrictClosed.getBody().get("code").asText()).isEqualTo("ACCOUNT_STATE_CONFLICT");
        // 已销户仍可查询历史
        assertThat(get("/v1/accounts/" + accountId).getStatusCode().value()).isEqualTo(200);
        assertThat(get("/v1/accounts/" + accountId).getBody().get("status").asText()).isEqualTo("CLOSED");
        ResponseEntity<JsonNode> entries = get("/v1/accounts/" + accountId + "/entries");
        assertThat(entries.getStatusCode().value()).isEqualTo(200);
        assertThat(entries.getBody().get("entries")).hasSize(2);
        assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("bookFen").asLong()).isZero();
    }

    @Test
    void concurrentSameClosureRequestClosesExactlyOnce() throws Exception {
        JsonNode[] tillHolder = new JsonNode[1];
        String accountId = zeroedAccountWithOpenSession(tillHolder);
        String req = "REQ-CLOSE-CONC-" + uid();
        Map<String, Object> closureBody = body("requestNo", req, "approvalNo", "APR-" + uid());
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    return post("/v1/accounts/" + accountId + "/closures", new HashMap<>(closureBody), "trace-" + uid());
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            int created = 0;
            int replayed = 0;
            for (Future<ResponseEntity<JsonNode>> future : futures) {
                ResponseEntity<JsonNode> response = future.get(30, TimeUnit.SECONDS);
                assertThat(response.getStatusCode().value()).isEqualTo(200);
                assertThat(response.getBody().get("status").asText()).isEqualTo("CLOSED");
                assertThat(response.getBody().get("closureStatus").asText()).isEqualTo("COMPLETED");
                if (response.getBody().get("replayed").asBoolean()) {
                    replayed++;
                } else {
                    created++;
                }
            }
            assertThat(created).isEqualTo(1);
            assertThat(replayed).isEqualTo(threads - 1);
            assertThat(get("/v1/accounts/" + accountId).getBody().get("status").asText()).isEqualTo("CLOSED");
            assertThat(count("SELECT COUNT(*) FROM account_event WHERE account_id = ? AND event_type = 'CLOSED'", accountId)).isEqualTo(1);
            assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'CLOSURE_COMPLETED' AND entity_id = ?", accountId)).isEqualTo(1);
            assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'ACCOUNT_CLOSE' AND biz_no = ?", req)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private String dependencyState(JsonNode body, String name) {
        for (JsonNode dep : body.get("dependencies")) {
            if (name.equals(dep.get("name").asText())) {
                return dep.get("state").asText();
            }
        }
        throw new AssertionError("dependency not found in response: " + name);
    }
}
