package com.example.bank.ledger;

import com.example.bank.ledger.support.ApiTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A02 账户生命周期真实 HTTP 集成测试：人工冻结/解冻、账户限制、销户守卫（无检查器默认不放行）、账务查询。
 */
class AccountLifecycleIntegrationTest extends ApiTestBase {

    @Test
    void manualHoldLifecycleRejectsOverFreezeAndDuplicateRelease() {
        JsonNode till = newTill();
        String cashAccountId = till.get("cashAccountId").asText();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountId = newCustomerAccount("CORPORATE");
        assertThat(deposit("SLIP-FUND-" + uid(), accountId, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        String holdNo = "HLD-" + uid();
        Map<String, Object> holdBody = body("holdNo", holdNo, "accountId", accountId, "amountFen", 60000L, "currency", "CNY",
                "reason", "manual hold replay test", "approvalRef", "APR-" + uid());
        ResponseEntity<JsonNode> created = post("/v1/holds", holdBody, "trace-" + uid());
        assertThat(created.getStatusCode().value()).isEqualTo(200);
        assertThat(created.getBody().get("holdNo").asText()).isEqualTo(holdNo);
        assertThat(created.getBody().get("state").asText()).isEqualTo("ACTIVE");
        assertThat(created.getBody().get("holdType").asText()).isEqualTo("MANUAL");
        assertThat(created.getBody().get("amountFen").asLong()).isEqualTo(60000L);
        assertThat(created.getBody().get("replayed").asBoolean()).isFalse();

        ResponseEntity<JsonNode> replay = post("/v1/holds", holdBody, "trace-" + uid());
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().get("state").asText()).isEqualTo("ACTIVE");
        assertThat(replay.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("frozenFen").asLong()).isEqualTo(60000L);
        assertThat(count("SELECT COUNT(*) FROM fund_hold WHERE hold_no = ?", holdNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM hold_event WHERE hold_no = ? AND event_type = 'CREATED'", holdNo)).isEqualTo(1);

        Map<String, Object> changed = new HashMap<>(holdBody);
        changed.put("amountFen", 40000L);
        ResponseEntity<JsonNode> conflict = post("/v1/holds", changed, "trace-" + uid());
        assertThat(conflict.getStatusCode().value()).isEqualTo(409);
        assertThat(conflict.getBody().get("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'IDEMPOTENCY_CONFLICT' AND biz_no = ?", holdNo)).isEqualTo(1);

        // 冻结超额：账面 100000、已冻结 60000、可用 40000；再冻结 40001 被拒
        String overHold = "HLD-OVER-" + uid();
        ResponseEntity<JsonNode> over = hold(overHold, accountId, 40001L, "trace-" + uid());
        assertThat(over.getStatusCode().value()).isEqualTo(422);
        assertThat(over.getBody().get("code").asText()).isEqualTo("HOLD_EXCEEDS_BOOK");
        assertThat(count("SELECT COUNT(*) FROM fund_hold WHERE hold_no = ?", overHold)).isZero();
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE biz_no = ?", overHold)).isZero();
        assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("frozenFen").asLong()).isEqualTo(60000L);

        // 恰好可用 40000 可以冻结成功
        String secondHold = "HLD-2-" + uid();
        assertThat(hold(secondHold, accountId, 40000L, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        ResponseEntity<JsonNode> fullyFrozen = get("/v1/accounts/" + accountId + "/balance");
        assertThat(fullyFrozen.getBody().get("bookFen").asLong()).isEqualTo(100000L);
        assertThat(fullyFrozen.getBody().get("frozenFen").asLong()).isEqualTo(100000L);
        assertThat(fullyFrozen.getBody().get("availableFen").asLong()).isZero();

        // 非法输入
        ResponseEntity<JsonNode> zeroAmount = post("/v1/holds",
                body("holdNo", "HLD-ZERO-" + uid(), "accountId", accountId, "amountFen", 0L, "currency", "CNY",
                        "reason", "zero", "approvalRef", "APR-" + uid()), "trace-" + uid());
        assertThat(zeroAmount.getStatusCode().value()).isEqualTo(400);
        assertThat(zeroAmount.getBody().get("code").asText()).isEqualTo("AMOUNT_OUT_OF_RANGE");
        ResponseEntity<JsonNode> badApproval = post("/v1/holds",
                body("holdNo", "HLD-APR-" + uid(), "accountId", accountId, "amountFen", 100L, "currency", "CNY",
                        "reason", "bad approval", "approvalRef", "APR-X"), "trace-" + uid());
        assertThat(badApproval.getStatusCode().value()).isEqualTo(400);
        assertThat(badApproval.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");
        ResponseEntity<JsonNode> badCurrency = post("/v1/holds",
                body("holdNo", "HLD-USD-" + uid(), "accountId", accountId, "amountFen", 100L, "currency", "USD",
                        "reason", "bad currency", "approvalRef", "APR-" + uid()), "trace-" + uid());
        assertThat(badCurrency.getStatusCode().value()).isEqualTo(400);
        ResponseEntity<JsonNode> unknownAccount = hold("HLD-UNKNOWN-" + uid(), "ACC-missing-" + uid(), 100L, "trace-" + uid());
        assertThat(unknownAccount.getStatusCode().value()).isEqualTo(404);
        assertThat(unknownAccount.getBody().get("code").asText()).isEqualTo("ACCOUNT_NOT_FOUND");
        // 银行内部钱箱现金账户不能做人工冻结
        ResponseEntity<JsonNode> internalHold = hold("HLD-INTERNAL-" + uid(), cashAccountId, 100L, "trace-" + uid());
        assertThat(internalHold.getStatusCode().value()).isEqualTo(422);
        assertThat(internalHold.getBody().get("code").asText()).isEqualTo("HOLD_NOT_ALLOWED");

        // 解冻 H1；重放；重复解冻（新申请号）被拒
        String releaseReq = "REQ-REL-" + uid();
        Map<String, Object> releaseBody = body("requestNo", releaseReq, "reason", "release manual hold", "approvalRef", "APR-" + uid());
        ResponseEntity<JsonNode> released = post("/v1/holds/" + holdNo + "/releases", releaseBody, "trace-" + uid());
        assertThat(released.getStatusCode().value()).isEqualTo(200);
        assertThat(released.getBody().get("state").asText()).isEqualTo("RELEASED");
        assertThat(released.getBody().get("replayed").asBoolean()).isFalse();
        ResponseEntity<JsonNode> afterRelease = get("/v1/accounts/" + accountId + "/balance");
        assertThat(afterRelease.getBody().get("frozenFen").asLong()).isEqualTo(40000L);
        assertThat(afterRelease.getBody().get("availableFen").asLong()).isEqualTo(60000L);
        assertThat(count("SELECT COUNT(*) FROM hold_event WHERE hold_no = ?", holdNo)).isEqualTo(2);

        ResponseEntity<JsonNode> releaseReplay = post("/v1/holds/" + holdNo + "/releases", releaseBody, "trace-" + uid());
        assertThat(releaseReplay.getStatusCode().value()).isEqualTo(200);
        assertThat(releaseReplay.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(releaseReplay.getBody().get("state").asText()).isEqualTo("RELEASED");
        assertThat(count("SELECT COUNT(*) FROM hold_event WHERE hold_no = ?", holdNo)).isEqualTo(2);

        ResponseEntity<JsonNode> doubleRelease = post("/v1/holds/" + holdNo + "/releases",
                body("requestNo", "REQ-REL-AGAIN-" + uid(), "reason", "double release", "approvalRef", "APR-" + uid()), "trace-" + uid());
        assertThat(doubleRelease.getStatusCode().value()).isEqualTo(409);
        assertThat(doubleRelease.getBody().get("code").asText()).isEqualTo("HOLD_ALREADY_RELEASED");
        assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("frozenFen").asLong()).isEqualTo(40000L);
        assertThat(count("SELECT COUNT(*) FROM hold_event WHERE hold_no = ?", holdNo)).isEqualTo(2);

        ResponseEntity<JsonNode> releaseMissing = post("/v1/holds/HLD-NOPE-" + uid() + "/releases",
                body("requestNo", "REQ-REL-MISSING-" + uid(), "reason", "missing", "approvalRef", "APR-" + uid()), "trace-" + uid());
        assertThat(releaseMissing.getStatusCode().value()).isEqualTo(404);
        assertThat(releaseMissing.getBody().get("code").asText()).isEqualTo("HOLD_NOT_FOUND");

        assertThat(get("/v1/holds/" + holdNo).getBody().get("state").asText()).isEqualTo("RELEASED");
        assertThat(get("/v1/holds/" + secondHold).getBody().get("state").asText()).isEqualTo("ACTIVE");
        // 冻结当前态与有效冻结明细一致
        assertThat(count("SELECT COUNT(*) FROM account WHERE account_id = ? AND frozen_fen = (SELECT COALESCE(SUM(amount_fen), 0) FROM fund_hold WHERE account_id = ? AND state = 'ACTIVE')", accountId, accountId)).isEqualTo(1);

        // 止付状态下不允许新冻结
        assertThat(restrict(accountId, "DEBIT_BLOCK", "REQ-REST-" + uid(), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        ResponseEntity<JsonNode> holdOnBlocked = hold("HLD-BLOCKED-" + uid(), accountId, 100L, "trace-" + uid());
        assertThat(holdOnBlocked.getStatusCode().value()).isEqualTo(422);
        assertThat(holdOnBlocked.getBody().get("code").asText()).isEqualTo("HOLD_NOT_ALLOWED");
    }

    @Test
    void concurrentHoldsCannotOverFreezeAndSameHoldNoCreatesOneHold() throws Exception {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountId = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-FUND-" + uid(), accountId, 50000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            // 两个不同冻结号各 30000 并发：只有一个成功，另一个因超冻结被拒
            String holdA = "HLD-CONC-A-" + uid();
            String holdB = "HLD-CONC-B-" + uid();
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
            for (String h : new String[]{holdA, holdB}) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    return hold(h, accountId, 30000L, "trace-" + uid());
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            int ok = 0;
            int rejected = 0;
            for (Future<ResponseEntity<JsonNode>> future : futures) {
                ResponseEntity<JsonNode> response = future.get(30, TimeUnit.SECONDS);
                if (response.getStatusCode().value() == 200) {
                    ok++;
                } else {
                    assertThat(response.getStatusCode().value()).isEqualTo(422);
                    assertThat(response.getBody().get("code").asText()).isEqualTo("HOLD_EXCEEDS_BOOK");
                    rejected++;
                }
            }
            assertThat(ok).isEqualTo(1);
            assertThat(rejected).isEqualTo(1);
            assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("frozenFen").asLong()).isEqualTo(30000L);
            assertThat(count("SELECT COUNT(*) FROM fund_hold WHERE account_id = ? AND state = 'ACTIVE'", accountId)).isEqualTo(1);
            assertThat(count("SELECT COALESCE(SUM(amount_fen), 0) FROM fund_hold WHERE account_id = ? AND state = 'ACTIVE'", accountId)).isEqualTo(30000);

            // 同一冻结号 8 线程并发：只有一个冻结事件与一条冻结记录
            String sameHold = "HLD-CONC-SAME-" + uid();
            Map<String, Object> sameBody = body("holdNo", sameHold, "accountId", accountId, "amountFen", 20000L, "currency", "CNY",
                    "reason", "concurrent same hold", "approvalRef", "APR-" + uid());
            CountDownLatch ready2 = new CountDownLatch(threads);
            CountDownLatch go2 = new CountDownLatch(1);
            List<Future<ResponseEntity<JsonNode>>> sameFutures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                sameFutures.add(pool.submit(() -> {
                    ready2.countDown();
                    go2.await(10, TimeUnit.SECONDS);
                    return post("/v1/holds", new HashMap<>(sameBody), "trace-" + uid());
                }));
            }
            assertThat(ready2.await(10, TimeUnit.SECONDS)).isTrue();
            go2.countDown();
            int created = 0;
            int replayed = 0;
            for (Future<ResponseEntity<JsonNode>> future : sameFutures) {
                ResponseEntity<JsonNode> response = future.get(30, TimeUnit.SECONDS);
                assertThat(response.getStatusCode().value()).isEqualTo(200);
                assertThat(response.getBody().get("state").asText()).isEqualTo("ACTIVE");
                if (response.getBody().get("replayed").asBoolean()) {
                    replayed++;
                } else {
                    created++;
                }
            }
            assertThat(created).isEqualTo(1);
            assertThat(replayed).isEqualTo(threads - 1);
            assertThat(count("SELECT COUNT(*) FROM fund_hold WHERE hold_no = ?", sameHold)).isEqualTo(1);
            assertThat(count("SELECT COUNT(*) FROM hold_event WHERE hold_no = ?", sameHold)).isEqualTo(1);
            assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("frozenFen").asLong()).isEqualTo(50000L);
            assertThat(count("SELECT COUNT(*) FROM account WHERE account_id = ? AND frozen_fen = (SELECT COALESCE(SUM(amount_fen), 0) FROM fund_hold WHERE account_id = ? AND state = 'ACTIVE')", accountId, accountId)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void closureGuardsRejectNonZeroBalanceAndFrozenAmounts() {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountId = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-FUND-" + uid(), accountId, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        // 非零余额 -> 拒绝，账户保持 ACTIVE
        String req1 = "REQ-CLOSE-NONZERO-" + uid();
        ResponseEntity<JsonNode> nonZero = post("/v1/accounts/" + accountId + "/closures",
                body("requestNo", req1, "approvalNo", "APR-" + uid()), "trace-" + uid());
        assertThat(nonZero.getStatusCode().value()).isEqualTo(422);
        assertThat(nonZero.getBody().get("code").asText()).isEqualTo("ACCOUNT_NOT_EMPTY");
        assertThat(get("/v1/accounts/" + accountId).getBody().get("status").asText()).isEqualTo("ACTIVE");
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'ACCOUNT_CLOSE' AND biz_no = ?", req1)).isZero();

        // 有冻结 -> 拒绝
        String holdNo = "HLD-" + uid();
        assertThat(hold(holdNo, accountId, 30000L, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        String req2 = "REQ-CLOSE-FROZEN-" + uid();
        ResponseEntity<JsonNode> frozen = post("/v1/accounts/" + accountId + "/closures",
                body("requestNo", req2, "approvalNo", "APR-" + uid()), "trace-" + uid());
        assertThat(frozen.getStatusCode().value()).isEqualTo(422);
        assertThat(frozen.getBody().get("code").asText()).isEqualTo("ACCOUNT_HAS_FROZEN");
        assertThat(get("/v1/accounts/" + accountId).getBody().get("status").asText()).isEqualTo("ACTIVE");
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'ACCOUNT_CLOSE' AND biz_no = ?", req2)).isZero();

        // 非法申请号格式审批号 -> 400
        ResponseEntity<JsonNode> badApproval = post("/v1/accounts/" + accountId + "/closures",
                body("requestNo", "REQ-CLOSE-BADAPR-" + uid(), "approvalNo", "NOT-AN-APPROVAL"), "trace-" + uid());
        assertThat(badApproval.getStatusCode().value()).isEqualTo(400);
        assertThat(badApproval.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");

        ResponseEntity<JsonNode> missingAccount = post("/v1/accounts/ACC-missing-" + uid() + "/closures",
                body("requestNo", "REQ-CLOSE-MISSING-" + uid(), "approvalNo", "APR-" + uid()), "trace-" + uid());
        assertThat(missingAccount.getStatusCode().value()).isEqualTo(404);
        assertThat(missingAccount.getBody().get("code").asText()).isEqualTo("ACCOUNT_NOT_FOUND");

        // ACTIVE 状态解除限制是非法迁移
        ResponseEntity<JsonNode> invalidTransition = restrict(accountId, "RELEASE", "REQ-BAD-TRANS-" + uid(), "trace-" + uid());
        assertThat(invalidTransition.getStatusCode().value()).isEqualTo(409);
        assertThat(invalidTransition.getBody().get("code").asText()).isEqualTo("ACCOUNT_STATE_CONFLICT");
    }

    @Test
    void closureWithoutDependencyCheckersFailsClosedAndClosingAccountRejectsNewBusiness() {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountId = newCustomerAccount("PERSONAL");
        // 入金后全额取出，使账面与冻结均为 0
        assertThat(deposit("SLIP-FUND-" + uid(), accountId, 50000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        String withdrawalSlip = "SLIP-EMPTY-" + uid();
        assertThat(withdraw(withdrawalSlip, accountId, 50000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        // A02-R1：销户要求本地取款已完成交付（DELIVERED）；先交付再验证“无外部检查器不放行”
        ResponseEntity<JsonNode> delivered = post("/v1/cash-withdrawals/" + withdrawalSlip + "/delivery",
                body("requestNo", "REQ-DLV-EMPTY-" + uid(), "outcome", "DELIVERED", "confirmationRef", "CONF-" + uid()), "trace-" + uid());
        assertThat(delivered.getStatusCode().value()).isEqualTo(200);
        assertThat(delivered.getBody().get("deliveryState").asText()).isEqualTo("DELIVERED");
        assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("bookFen").asLong()).isZero();

        String req = "REQ-CLOSE-" + uid();
        Map<String, Object> closureBody = body("requestNo", req, "approvalNo", "APR-" + uid());
        ResponseEntity<JsonNode> pending = post("/v1/accounts/" + accountId + "/closures", closureBody, "trace-" + uid());
        // 没有支付/差错隔离替身检查器：不得默认放行，返回 202 + CLOSING
        assertThat(pending.getStatusCode().value()).isEqualTo(202);
        JsonNode body = pending.getBody();
        assertThat(body.get("status").asText()).isEqualTo("CLOSING");
        assertThat(body.get("closureStatus").asText()).isEqualTo("PENDING_VERIFICATION");
        assertThat(body.get("replayed").asBoolean()).isFalse();
        assertThat(body.get("dependencies")).hasSize(2);
        Set<String> names = new HashSet<>();
        for (JsonNode dep : body.get("dependencies")) {
            names.add(dep.get("name").asText());
            assertThat(dep.get("state").asText()).isEqualTo("UNAVAILABLE");
            assertThat(dep.get("detail").asText()).isNotBlank();
        }
        assertThat(names).containsExactlyInAnyOrder("payment-in-flight", "clearing-exceptions");
        assertThat(body.get("explanation").asText()).isNotBlank();
        assertThat(get("/v1/accounts/" + accountId).getBody().get("status").asText()).isEqualTo("CLOSING");
        assertThat(count("SELECT COUNT(*) FROM account_event WHERE account_id = ? AND event_type = 'CLOSING_REQUESTED' AND after_status = 'CLOSING'", accountId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM account_event WHERE account_id = ? AND event_type = 'CLOSED'", accountId)).isZero();

        // 同申请号重试：仍为 CLOSING，不会因缺失检查器而关闭
        ResponseEntity<JsonNode> replay = post("/v1/accounts/" + accountId + "/closures", closureBody, "trace-" + uid());
        assertThat(replay.getStatusCode().value()).isEqualTo(202);
        assertThat(replay.getBody().get("status").asText()).isEqualTo("CLOSING");
        assertThat(replay.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(get("/v1/accounts/" + accountId).getBody().get("status").asText()).isEqualTo("CLOSING");

        // 待销户后拒绝新业务
        ResponseEntity<JsonNode> depositClosing = deposit("SLIP-CLOSING-DP-" + uid(), accountId, 100L, sessionId, "trace-" + uid());
        assertThat(depositClosing.getStatusCode().value()).isEqualTo(422);
        assertThat(depositClosing.getBody().get("code").asText()).isEqualTo("ACCOUNT_CLOSING");
        ResponseEntity<JsonNode> withdrawClosing = withdraw("SLIP-CLOSING-WD-" + uid(), accountId, 100L, sessionId, "trace-" + uid());
        assertThat(withdrawClosing.getStatusCode().value()).isEqualTo(422);
        assertThat(withdrawClosing.getBody().get("code").asText()).isEqualTo("ACCOUNT_CLOSING");
        ResponseEntity<JsonNode> holdClosing = hold("HLD-CLOSING-" + uid(), accountId, 100L, "trace-" + uid());
        assertThat(holdClosing.getStatusCode().value()).isEqualTo(422);
        assertThat(holdClosing.getBody().get("code").asText()).isEqualTo("HOLD_NOT_ALLOWED");
        ResponseEntity<JsonNode> restrictClosing = restrict(accountId, "DEBIT_BLOCK", "REQ-REST-CLOSING-" + uid(), "trace-" + uid());
        assertThat(restrictClosing.getStatusCode().value()).isEqualTo(409);
        assertThat(restrictClosing.getBody().get("code").asText()).isEqualTo("ACCOUNT_STATE_CONFLICT");
        // 查询仍可用
        assertThat(get("/v1/accounts/" + accountId).getStatusCode().value()).isEqualTo(200);
        assertThat(get("/v1/accounts/" + accountId + "/entries").getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void entriesQueryPaginatesByCursorAndTransactionQueryExplainsCashSlips() {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountId = newCustomerAccount("CORPORATE");
        String d1 = "SLIP-ENT-D1-" + uid();
        String w1 = "SLIP-ENT-W1-" + uid();
        String d2 = "SLIP-ENT-D2-" + uid();
        ResponseEntity<JsonNode> r1 = deposit(d1, accountId, 100000L, sessionId, "trace-" + uid());
        assertThat(r1.getStatusCode().value()).isEqualTo(200);
        ResponseEntity<JsonNode> r2 = withdraw(w1, accountId, 30000L, sessionId, "trace-" + uid());
        assertThat(r2.getStatusCode().value()).isEqualTo(200);
        ResponseEntity<JsonNode> r3 = deposit(d2, accountId, 20000L, sessionId, "trace-" + uid());
        assertThat(r3.getStatusCode().value()).isEqualTo(200);
        assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(90000L);

        // 分页：limit=2 -> 2 条 + nextCursor；第二页 1 条，无重复无遗漏
        ResponseEntity<JsonNode> page1 = get("/v1/accounts/" + accountId + "/entries?limit=2");
        assertThat(page1.getStatusCode().value()).isEqualTo(200);
        assertThat(page1.getBody().get("accountId").asText()).isEqualTo(accountId);
        assertThat(page1.getBody().get("entries")).hasSize(2);
        assertThat(page1.getBody().get("hasMore").asBoolean()).isTrue();
        String cursor = page1.getBody().get("nextCursor").asText();
        assertThat(cursor).isNotBlank();

        ResponseEntity<JsonNode> page2 = get("/v1/accounts/" + accountId + "/entries?limit=2&cursor=" + cursor);
        assertThat(page2.getStatusCode().value()).isEqualTo(200);
        assertThat(page2.getBody().get("entries")).hasSize(1);
        assertThat(page2.getBody().get("hasMore").asBoolean()).isFalse();
        assertThat(page2.getBody().get("nextCursor").isNull()).isTrue();

        Set<String> keys = new HashSet<>();
        long effectSum = 0L;
        Set<Long> effects = new HashSet<>();
        for (ResponseEntity<JsonNode> page : List.of(page1, page2)) {
            for (JsonNode entry : page.getBody().get("entries")) {
                assertThat(keys.add(entry.get("journalNo").asText() + "#" + entry.get("lineNo").asInt())).isTrue();
                assertThat(entry.get("bizDate").asText()).isEqualTo(BIZ_DATE);
                assertThat(entry.get("journalType").asText()).isIn("CASH_DEPOSIT", "CASH_WITHDRAWAL");
                assertThat(entry.get("bizNo").asText()).isIn(d1, w1, d2);
                assertThat(entry.get("summary").asText()).isNotBlank();
                assertThat(entry.get("currency").asText()).isEqualTo("CNY");
                assertThat(entry.get("sign").asInt()).isEqualTo(1);
                assertThat(entry.get("amountFen").asLong()).isPositive();
                assertThat(entry.get("side").asText()).isIn("DEBIT", "CREDIT");
                long effect = entry.get("effectFen").asLong();
                effectSum += effect;
                effects.add(effect);
            }
        }
        assertThat(keys).hasSize(3);
        assertThat(effectSum).isEqualTo(90000L);
        assertThat(effects).containsExactlyInAnyOrder(100000L, -30000L, 20000L);

        // 日期过滤（闭区间）
        ResponseEntity<JsonNode> inRange = get("/v1/accounts/" + accountId + "/entries?fromDate=" + BIZ_DATE + "&toDate=" + BIZ_DATE + "&limit=10");
        assertThat(inRange.getBody().get("entries")).hasSize(3);
        ResponseEntity<JsonNode> afterRange = get("/v1/accounts/" + accountId + "/entries?fromDate=2027-01-02");
        assertThat(afterRange.getStatusCode().value()).isEqualTo(200);
        assertThat(afterRange.getBody().get("entries")).isEmpty();
        assertThat(afterRange.getBody().get("hasMore").asBoolean()).isFalse();
        ResponseEntity<JsonNode> beforeRange = get("/v1/accounts/" + accountId + "/entries?toDate=2026-12-31");
        assertThat(beforeRange.getBody().get("entries")).isEmpty();

        // 非法参数
        ResponseEntity<JsonNode> badCursor = get("/v1/accounts/" + accountId + "/entries?cursor=!!!not-a-cursor!!!");
        assertThat(badCursor.getStatusCode().value()).isEqualTo(400);
        assertThat(badCursor.getBody().get("code").asText()).isEqualTo("INVALID_CURSOR");
        ResponseEntity<JsonNode> badLimit = get("/v1/accounts/" + accountId + "/entries?limit=0");
        assertThat(badLimit.getStatusCode().value()).isEqualTo(400);
        assertThat(badLimit.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");
        ResponseEntity<JsonNode> tooBigLimit = get("/v1/accounts/" + accountId + "/entries?limit=201");
        assertThat(tooBigLimit.getStatusCode().value()).isEqualTo(400);
        ResponseEntity<JsonNode> missingAccount = get("/v1/accounts/ACC-missing-" + uid() + "/entries");
        assertThat(missingAccount.getStatusCode().value()).isEqualTo(404);
        assertThat(missingAccount.getBody().get("code").asText()).isEqualTo("ACCOUNT_NOT_FOUND");

        // 交易查询：存款单可解释状态；非法类型同样 404
        // A03：交易查单按调用方 + 业务类型精确匹配（get 辅助方法携带 X-Client-Id）
        ResponseEntity<JsonNode> txDeposit = get("/v1/transactions/" + d2 + "?type=CASH_DEPOSIT");
        assertThat(txDeposit.getStatusCode().value()).isEqualTo(200);
        assertThat(txDeposit.getBody().get("bizNo").asText()).isEqualTo(d2);
        assertThat(txDeposit.getBody().get("businessType").asText()).isEqualTo("CASH_DEPOSIT");
        assertThat(txDeposit.getBody().get("status").asText()).isEqualTo("POSTED");
        assertThat(txDeposit.getBody().get("journalNo").asText()).isEqualTo(r3.getBody().get("journalNo").asText());
        assertThat(txDeposit.getBody().get("bizDate").asText()).isEqualTo(BIZ_DATE);
        assertThat(txDeposit.getBody().get("deliveryState").asText()).isEqualTo("RECEIVED");
        assertThat(txDeposit.getBody().get("manualReviewRequired").asBoolean()).isFalse();
        assertThat(txDeposit.getBody().get("discrepancyId").isNull()).isTrue();

        ResponseEntity<JsonNode> txWithdraw = get("/v1/transactions/" + w1 + "?type=CASH_WITHDRAWAL");
        assertThat(txWithdraw.getStatusCode().value()).isEqualTo(200);
        assertThat(txWithdraw.getBody().get("businessType").asText()).isEqualTo("CASH_WITHDRAWAL");
        assertThat(txWithdraw.getBody().get("journalNo").asText()).isEqualTo(r2.getBody().get("journalNo").asText());
        assertThat(txWithdraw.getBody().get("deliveryState").asText()).isEqualTo("PENDING");
        assertThat(txWithdraw.getBody().get("manualReviewRequired").asBoolean()).isFalse();

        ResponseEntity<JsonNode> missing = get("/v1/transactions/SLIP-NOPE-" + uid() + "?type=CASH_DEPOSIT");
        assertThat(missing.getStatusCode().value()).isEqualTo(404);
        assertThat(missing.getBody().get("code").asText()).isEqualTo("TRANSACTION_NOT_FOUND");
    }
}
