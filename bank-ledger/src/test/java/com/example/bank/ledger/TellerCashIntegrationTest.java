package com.example.bank.ledger;

import com.example.bank.ledger.support.ApiTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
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
 * A02 柜面与钱箱真实 HTTP 集成测试：钱箱/班次、现金存取、交付确认、交付不明转人工、实盘差异、反例与并发幂等。
 */
class TellerCashIntegrationTest extends ApiTestBase {

    @Test
    void tillCashDepositWithdrawalDeliveryAndCloseHappyPath() {
        // 钱箱创建 + 重放 + 掩码 + 柜员归属
        String u = uid();
        String tillReq = "REQ-TILL-" + u;
        Map<String, Object> tillBody = body("tellerId", TELLER, "currency", "CNY", "requestNo", tillReq);
        ResponseEntity<JsonNode> tillCreated = post("/v1/tills", tillBody, "trace-" + u);
        assertThat(tillCreated.getStatusCode().value()).isEqualTo(200);
        JsonNode till = tillCreated.getBody();
        String tillId = till.get("tillId").asText();
        String cashAccountId = till.get("cashAccountId").asText();
        assertThat(tillId).startsWith("TILL-");
        assertThat(till.get("tellerId").asText()).isEqualTo(TELLER);
        assertThat(till.get("status").asText()).isEqualTo("ACTIVE");
        assertThat(till.get("cashAccountNo").asText()).matches("62\\*{12}\\d{4}");
        assertThat(till.get("replayed").asBoolean()).isFalse();
        ResponseEntity<JsonNode> tillReplay = post("/v1/tills", tillBody, "trace-" + u + "-r");
        assertThat(tillReplay.getStatusCode().value()).isEqualTo(200);
        assertThat(tillReplay.getBody().get("tillId").asText()).isEqualTo(tillId);
        assertThat(tillReplay.getBody().get("replayed").asBoolean()).isTrue();
        String rawCashAccountNo = jdbcTemplate.queryForObject("SELECT account_no FROM account WHERE account_id = ?", String.class, cashAccountId);
        assertThat(tillCreated.getBody().toString()).doesNotContain(rawCashAccountNo);

        // 班次：核对柜员、重放、同钱箱只允许一个活动班次
        ResponseEntity<JsonNode> wrongTeller = post("/v1/tills/" + tillId + "/sessions",
                body("tellerId", "TELLER-99", "bizDate", BIZ_DATE, "requestNo", "REQ-SES-BAD-" + uid()), "trace-" + uid());
        assertThat(wrongTeller.getStatusCode().value()).isEqualTo(403);
        assertThat(wrongTeller.getBody().get("code").asText()).isEqualTo("TELLER_MISMATCH");

        String sessionReq = "REQ-SES-" + uid();
        Map<String, Object> sessionBody = body("tellerId", TELLER, "bizDate", BIZ_DATE, "requestNo", sessionReq);
        ResponseEntity<JsonNode> sessionResp = post("/v1/tills/" + tillId + "/sessions", sessionBody, "trace-" + uid());
        assertThat(sessionResp.getStatusCode().value()).isEqualTo(200);
        JsonNode session = sessionResp.getBody();
        String sessionId = session.get("sessionId").asText();
        assertThat(sessionId).startsWith("SES-");
        assertThat(session.get("status").asText()).isEqualTo("OPEN");
        assertThat(session.get("bizDate").asText()).isEqualTo(BIZ_DATE);
        assertThat(session.get("replayed").asBoolean()).isFalse();
        ResponseEntity<JsonNode> sessionReplay = post("/v1/tills/" + tillId + "/sessions", sessionBody, "trace-" + uid());
        assertThat(sessionReplay.getStatusCode().value()).isEqualTo(200);
        assertThat(sessionReplay.getBody().get("sessionId").asText()).isEqualTo(sessionId);
        assertThat(sessionReplay.getBody().get("replayed").asBoolean()).isTrue();
        ResponseEntity<JsonNode> secondSession = post("/v1/tills/" + tillId + "/sessions",
                body("tellerId", TELLER, "bizDate", BIZ_DATE, "requestNo", "REQ-SES2-" + uid()), "trace-" + uid());
        assertThat(secondSession.getStatusCode().value()).isEqualTo(409);
        assertThat(secondSession.getBody().get("code").asText()).isEqualTo("SESSION_ALREADY_OPEN");

        String accountId = newCustomerAccount("PERSONAL");

        // 现金存入 1000.00 元
        String depositSlip = "SLIP-D-" + uid();
        Map<String, Object> depositBody = body("slipNo", depositSlip, "accountId", accountId, "amountFen", 100000L,
                "sessionId", sessionId, "authorizationRef", "AUTH-RCPT-" + uid());
        ResponseEntity<JsonNode> depositResp = post("/v1/cash-deposits", depositBody, "trace-" + uid());
        assertThat(depositResp.getStatusCode().value()).isEqualTo(200);
        JsonNode deposited = depositResp.getBody();
        String depositJournal = deposited.get("journalNo").asText();
        assertThat(depositJournal).startsWith("JRN-");
        assertThat(deposited.get("slipType").asText()).isEqualTo("DEPOSIT");
        assertThat(deposited.get("status").asText()).isEqualTo("POSTED");
        assertThat(deposited.get("deliveryState").asText()).isEqualTo("RECEIVED");
        assertThat(deposited.get("bizDate").asText()).isEqualTo(BIZ_DATE);
        assertThat(deposited.get("journalNo").asText()).isEqualTo(depositJournal);
        assertThat(deposited.get("replayed").asBoolean()).isFalse();
        assertThat(deposited.get("manualReviewRequired").asBoolean()).isFalse();
        ResponseEntity<JsonNode> depositReplay = post("/v1/cash-deposits", depositBody, "trace-" + uid());
        assertThat(depositReplay.getStatusCode().value()).isEqualTo(200);
        assertThat(depositReplay.getBody().get("journalNo").asText()).isEqualTo(depositJournal);
        assertThat(depositReplay.getBody().get("replayed").asBoolean()).isTrue();
        Map<String, Object> depositChanged = new HashMap<>(depositBody);
        depositChanged.put("amountFen", 100001L);
        ResponseEntity<JsonNode> depositConflict = post("/v1/cash-deposits", depositChanged, "trace-" + uid());
        assertThat(depositConflict.getStatusCode().value()).isEqualTo(409);
        assertThat(depositConflict.getBody().get("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'IDEMPOTENCY_CONFLICT' AND biz_no = ?", depositSlip)).isEqualTo(1);

        // 余额：客户账面/可用 100000，钱箱现金科目 100000；凭证 2 行（借 钱箱现金、贷 客户存款）
        ResponseEntity<JsonNode> customerBalance = get("/v1/accounts/" + accountId + "/balance");
        assertThat(customerBalance.getStatusCode().value()).isEqualTo(200);
        assertThat(customerBalance.getBody().get("bookFen").asLong()).isEqualTo(100000L);
        assertThat(customerBalance.getBody().get("frozenFen").asLong()).isZero();
        assertThat(customerBalance.getBody().get("availableFen").asLong()).isEqualTo(100000L);
        ResponseEntity<JsonNode> tillCash = get("/v1/accounts/" + cashAccountId + "/balance");
        assertThat(tillCash.getStatusCode().value()).isEqualTo(200);
        assertThat(tillCash.getBody().get("bookFen").asLong()).isEqualTo(100000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE journal_no = ? AND journal_type = 'CASH_DEPOSIT' AND biz_no = ?", depositJournal, depositSlip)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ?", depositJournal)).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ? AND account_id = ? AND side = 'DEBIT' AND amount_fen = 100000", depositJournal, cashAccountId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ? AND account_id = ? AND side = 'CREDIT' AND amount_fen = 100000", depositJournal, accountId)).isEqualTo(1);

        // 现金支取 300.00 元：记账完成、交付待确认
        String withdrawSlip = "SLIP-W-" + uid();
        Map<String, Object> withdrawBody = body("slipNo", withdrawSlip, "accountId", accountId, "amountFen", 30000L,
                "sessionId", sessionId, "authorizationRef", "AUTH-WD-" + uid());
        ResponseEntity<JsonNode> withdrawResp = post("/v1/cash-withdrawals", withdrawBody, "trace-" + uid());
        assertThat(withdrawResp.getStatusCode().value()).isEqualTo(200);
        JsonNode withdrawn = withdrawResp.getBody();
        String withdrawJournal = withdrawn.get("journalNo").asText();
        assertThat(withdrawJournal).startsWith("JRN-");
        assertThat(withdrawn.get("slipType").asText()).isEqualTo("WITHDRAWAL");
        assertThat(withdrawn.get("deliveryState").asText()).isEqualTo("PENDING");
        assertThat(withdrawn.get("manualReviewRequired").asBoolean()).isFalse();
        assertThat(withdrawn.get("discrepancyId").isNull()).isTrue();
        assertThat(withdrawn.get("replayed").asBoolean()).isFalse();
        ResponseEntity<JsonNode> withdrawReplay = post("/v1/cash-withdrawals", withdrawBody, "trace-" + uid());
        assertThat(withdrawReplay.getStatusCode().value()).isEqualTo(200);
        assertThat(withdrawReplay.getBody().get("journalNo").asText()).isEqualTo(withdrawJournal);
        assertThat(withdrawReplay.getBody().get("deliveryState").asText()).isEqualTo("PENDING");
        assertThat(withdrawReplay.getBody().get("replayed").asBoolean()).isTrue();
        Map<String, Object> withdrawChanged = new HashMap<>(withdrawBody);
        withdrawChanged.put("amountFen", 30001L);
        ResponseEntity<JsonNode> withdrawConflict = post("/v1/cash-withdrawals", withdrawChanged, "trace-" + uid());
        assertThat(withdrawConflict.getStatusCode().value()).isEqualTo(409);
        assertThat(withdrawConflict.getBody().get("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");

        assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(70000L);
        assertThat(get("/v1/accounts/" + cashAccountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(70000L);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ? AND side = 'DEBIT' AND account_id = ? AND amount_fen = 30000", withdrawJournal, accountId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ? AND side = 'CREDIT' AND account_id = ? AND amount_fen = 30000", withdrawJournal, cashAccountId)).isEqualTo(1);
        ResponseEntity<JsonNode> slipQuery = get("/v1/cash-withdrawals/" + withdrawSlip);
        assertThat(slipQuery.getStatusCode().value()).isEqualTo(200);
        assertThat(slipQuery.getBody().get("deliveryState").asText()).isEqualTo("PENDING");
        assertThat(slipQuery.getBody().get("journalNo").asText()).isEqualTo(withdrawJournal);

        // 交付确认：DELIVERED；重放；再次用新单号确认被拒；重发原支取交易不重复交付/入账
        String deliveryReq = "REQ-DLV-" + uid();
        String confirmRef = "CONF-" + uid();
        Map<String, Object> deliveryBody = body("requestNo", deliveryReq, "outcome", "DELIVERED", "confirmationRef", confirmRef);
        ResponseEntity<JsonNode> delivered = post("/v1/cash-withdrawals/" + withdrawSlip + "/delivery", deliveryBody, "trace-" + uid());
        assertThat(delivered.getStatusCode().value()).isEqualTo(200);
        assertThat(delivered.getBody().get("deliveryState").asText()).isEqualTo("DELIVERED");
        assertThat(delivered.getBody().get("deliveryConfirmedRef").asText()).isEqualTo(confirmRef);
        assertThat(delivered.getBody().get("manualReviewRequired").asBoolean()).isFalse();
        assertThat(delivered.getBody().get("replayed").asBoolean()).isFalse();
        ResponseEntity<JsonNode> deliveryReplay = post("/v1/cash-withdrawals/" + withdrawSlip + "/delivery", deliveryBody, "trace-" + uid());
        assertThat(deliveryReplay.getStatusCode().value()).isEqualTo(200);
        assertThat(deliveryReplay.getBody().get("deliveryState").asText()).isEqualTo("DELIVERED");
        assertThat(deliveryReplay.getBody().get("replayed").asBoolean()).isTrue();
        ResponseEntity<JsonNode> deliveryAgain = post("/v1/cash-withdrawals/" + withdrawSlip + "/delivery",
                body("requestNo", "REQ-DLV2-" + uid(), "outcome", "DELIVERED", "confirmationRef", "CONF-" + uid()), "trace-" + uid());
        assertThat(deliveryAgain.getStatusCode().value()).isEqualTo(409);
        assertThat(deliveryAgain.getBody().get("code").asText()).isEqualTo("DELIVERY_ALREADY_CONFIRMED");
        ResponseEntity<JsonNode> withdrawReplayAfterDelivery = post("/v1/cash-withdrawals", withdrawBody, "trace-" + uid());
        assertThat(withdrawReplayAfterDelivery.getStatusCode().value()).isEqualTo(200);
        assertThat(withdrawReplayAfterDelivery.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(withdrawReplayAfterDelivery.getBody().get("journalNo").asText()).isEqualTo(withdrawJournal);
        assertThat(withdrawReplayAfterDelivery.getBody().get("deliveryState").asText()).isEqualTo("DELIVERED");
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", withdrawSlip)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM cash_delivery_event WHERE slip_no = ?", withdrawSlip)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ?", withdrawJournal)).isEqualTo(2);

        // 钱箱查询 + 日终盘点（实盘相符，不产生差错）
        ResponseEntity<JsonNode> tillQuery = get("/v1/tills/" + tillId);
        assertThat(tillQuery.getStatusCode().value()).isEqualTo(200);
        assertThat(tillQuery.getBody().get("cashBookFen").asLong()).isEqualTo(70000L);
        assertThat(tillQuery.getBody().get("activeSessionId").asText()).isEqualTo(sessionId);
        String closeReq = "REQ-CLOSE-" + uid();
        Map<String, Object> closeBody = body("sessionId", sessionId, "countedFen", 70000L, "requestNo", closeReq);
        ResponseEntity<JsonNode> closed = post("/v1/tills/" + tillId + "/closures", closeBody, "trace-" + uid());
        assertThat(closed.getStatusCode().value()).isEqualTo(200);
        assertThat(closed.getBody().get("status").asText()).isEqualTo("CLOSED");
        assertThat(closed.getBody().get("countedFen").asLong()).isEqualTo(70000L);
        assertThat(closed.getBody().get("bookFen").asLong()).isEqualTo(70000L);
        assertThat(closed.getBody().get("differenceFen").asLong()).isZero();
        assertThat(closed.getBody().get("discrepancyId").isNull()).isTrue();
        assertThat(closed.getBody().get("replayed").asBoolean()).isFalse();
        ResponseEntity<JsonNode> closeReplay = post("/v1/tills/" + tillId + "/closures", closeBody, "trace-" + uid());
        assertThat(closeReplay.getStatusCode().value()).isEqualTo(200);
        assertThat(closeReplay.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(closeReplay.getBody().get("countId").asText()).isEqualTo(closed.getBody().get("countId").asText());
        ResponseEntity<JsonNode> closeAgain = post("/v1/tills/" + tillId + "/closures",
                body("sessionId", sessionId, "countedFen", 70000L, "requestNo", "REQ-CLOSE2-" + uid()), "trace-" + uid());
        assertThat(closeAgain.getStatusCode().value()).isEqualTo(409);
        assertThat(closeAgain.getBody().get("code").asText()).isEqualTo("SESSION_ALREADY_CLOSED");
        assertThat(get("/v1/tills/" + tillId).getBody().get("activeSessionId").isNull()).isTrue();
        ResponseEntity<JsonNode> depositOnClosedSession = deposit("SLIP-AFTER-CLOSE-" + uid(), accountId, 100L, sessionId, "trace-" + uid());
        assertThat(depositOnClosedSession.getStatusCode().value()).isEqualTo(422);
        assertThat(depositOnClosedSession.getBody().get("code").asText()).isEqualTo("SESSION_CLOSED");
    }

    @Test
    void cashInsufficientCustomerInsufficientAndFrozenFundsAreRejected() {
        JsonNode till = newTill();
        String tillId = till.get("tillId").asText();
        String cashAccountId = till.get("cashAccountId").asText();
        String sessionId = newSession(tillId).get("sessionId").asText();
        String accountId = newCustomerAccount("CORPORATE");

        // 现金不足：钱箱为空（客户也为空）时支取被拒
        String slip1 = "SLIP-CASH0-" + uid();
        ResponseEntity<JsonNode> r1 = withdraw(slip1, accountId, 100L, sessionId, "trace-" + uid());
        assertThat(r1.getStatusCode().value()).isEqualTo(422);
        assertThat(r1.getBody().get("code").asText()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(count("SELECT COUNT(*) FROM cash_slip WHERE slip_no = ?", slip1)).isZero();
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", slip1)).isZero();
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE biz_no = ?", slip1)).isZero();

        assertThat(deposit("SLIP-FUND-" + uid(), accountId, 50000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(50000L);
        assertThat(get("/v1/accounts/" + cashAccountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(50000L);

        // 客户余额不足：支取 500.01 元
        String slip2 = "SLIP-OVER-" + uid();
        ResponseEntity<JsonNode> r2 = withdraw(slip2, accountId, 50001L, sessionId, "trace-" + uid());
        assertThat(r2.getStatusCode().value()).isEqualTo(422);
        assertThat(r2.getBody().get("code").asText()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(50000L);
        assertThat(get("/v1/accounts/" + cashAccountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(50000L);
        assertThat(count("SELECT COUNT(*) FROM cash_slip WHERE slip_no = ?", slip2)).isZero();
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE account_id IN (?, ?)",
                accountId, cashAccountId)).isEqualTo(2);

        // 冻结 300.00 元：账面 500.00、冻结 300.00、可用 200.00；支取 200.01 被拒，不得侵占冻结
        String holdNo = "HLD-" + uid();
        ResponseEntity<JsonNode> holdResp = hold(holdNo, accountId, 30000L, "trace-" + uid());
        assertThat(holdResp.getStatusCode().value()).isEqualTo(200);
        assertThat(holdResp.getBody().get("state").asText()).isEqualTo("ACTIVE");
        ResponseEntity<JsonNode> balance = get("/v1/accounts/" + accountId + "/balance");
        assertThat(balance.getBody().get("bookFen").asLong()).isEqualTo(50000L);
        assertThat(balance.getBody().get("frozenFen").asLong()).isEqualTo(30000L);
        assertThat(balance.getBody().get("availableFen").asLong()).isEqualTo(20000L);

        String slip3 = "SLIP-FROZEN-OVER-" + uid();
        ResponseEntity<JsonNode> r3 = withdraw(slip3, accountId, 20001L, sessionId, "trace-" + uid());
        assertThat(r3.getStatusCode().value()).isEqualTo(422);
        assertThat(r3.getBody().get("code").asText()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(50000L);
        assertThat(count("SELECT COUNT(*) FROM cash_slip WHERE slip_no = ?", slip3)).isZero();

        // 恰好支取可用余额 200.00 元成功：账面 300.00 == 冻结 300.00，可用 0
        assertThat(withdraw("SLIP-FROZEN-EXACT-" + uid(), accountId, 20000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        ResponseEntity<JsonNode> zeroAvailable = get("/v1/accounts/" + accountId + "/balance");
        assertThat(zeroAvailable.getBody().get("bookFen").asLong()).isEqualTo(30000L);
        assertThat(zeroAvailable.getBody().get("frozenFen").asLong()).isEqualTo(30000L);
        assertThat(zeroAvailable.getBody().get("availableFen").asLong()).isZero();

        // 解冻后恢复可用
        ResponseEntity<JsonNode> released = post("/v1/holds/" + holdNo + "/releases",
                body("requestNo", "REQ-REL-" + uid(), "reason", "release after test", "approvalRef", "APR-" + uid()), "trace-" + uid());
        assertThat(released.getStatusCode().value()).isEqualTo(200);
        assertThat(released.getBody().get("state").asText()).isEqualTo("RELEASED");
        ResponseEntity<JsonNode> afterRelease = get("/v1/accounts/" + accountId + "/balance");
        assertThat(afterRelease.getBody().get("bookFen").asLong()).isEqualTo(30000L);
        assertThat(afterRelease.getBody().get("frozenFen").asLong()).isZero();
        assertThat(afterRelease.getBody().get("availableFen").asLong()).isEqualTo(30000L);
    }

    @Test
    void debitBlockedAndBlockedRestrictionsAffectCashOperationsForPersonalAndCorporate() {
        JsonNode till = newTill();
        String tillId = till.get("tillId").asText();
        String sessionId = newSession(tillId).get("sessionId").asText();

        for (String type : new String[]{"PERSONAL", "CORPORATE"}) {
            String accountId = newCustomerAccount(type);
            assertThat(deposit("SLIP-FUND-" + uid(), accountId, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

            // 止付：取款拒绝、存款允许
            String blockReq = "REQ-REST-" + uid();
            ResponseEntity<JsonNode> blockedDebit = restrict(accountId, "DEBIT_BLOCK", blockReq, "trace-" + uid());
            assertThat(blockedDebit.getStatusCode().value()).isEqualTo(200);
            assertThat(blockedDebit.getBody().get("status").asText()).isEqualTo("DEBIT_BLOCKED");
            assertThat(blockedDebit.getBody().get("beforeStatus").asText()).isEqualTo("ACTIVE");
            assertThat(blockedDebit.getBody().get("replayed").asBoolean()).isFalse();
            long eventId = blockedDebit.getBody().get("eventId").asLong();

            ResponseEntity<JsonNode> withdrawBlocked = withdraw("SLIP-WD-BLK-" + uid(), accountId, 100L, sessionId, "trace-" + uid());
            assertThat(withdrawBlocked.getStatusCode().value()).isEqualTo(422);
            assertThat(withdrawBlocked.getBody().get("code").asText()).isEqualTo("ACCOUNT_RESTRICTED");
            assertThat(deposit("SLIP-DP-BLK-" + uid(), accountId, 100L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

            // 全部限制：存款与取款都拒绝
            assertThat(restrict(accountId, "BLOCK_ALL", "REQ-REST-" + uid(), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
            ResponseEntity<JsonNode> depositBlocked = deposit("SLIP-DP-BLOCKED-" + uid(), accountId, 100L, sessionId, "trace-" + uid());
            assertThat(depositBlocked.getStatusCode().value()).isEqualTo(422);
            assertThat(depositBlocked.getBody().get("code").asText()).isEqualTo("ACCOUNT_BLOCKED");
            ResponseEntity<JsonNode> withdrawBlockedAll = withdraw("SLIP-WD-BLOCKED-" + uid(), accountId, 100L, sessionId, "trace-" + uid());
            assertThat(withdrawBlockedAll.getStatusCode().value()).isEqualTo(422);
            assertThat(withdrawBlockedAll.getBody().get("code").asText()).isEqualTo("ACCOUNT_RESTRICTED");

            // 解除 -> ACTIVE，恢复业务
            ResponseEntity<JsonNode> released = restrict(accountId, "RELEASE", "REQ-REST-" + uid(), "trace-" + uid());
            assertThat(released.getStatusCode().value()).isEqualTo(200);
            assertThat(released.getBody().get("status").asText()).isEqualTo("ACTIVE");
            assertThat(withdraw("SLIP-WD-OK-" + uid(), accountId, 100L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

            assertThat(count("SELECT COUNT(*) FROM account_event WHERE account_id = ? AND event_type IN ('DEBIT_BLOCK','BLOCK_ALL','RELEASE')", accountId)).isEqualTo(3);
            assertThat(count("SELECT COUNT(*) FROM account_event WHERE event_id = ?", eventId)).isEqualTo(1);
        }
    }

    @Test
    void restrictedAccountReplaysAreIdempotentAndInvalidInputsRejected() {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountId = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-FUND-" + uid(), accountId, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        String req = "REQ-REST-IDEM-" + uid();
        String approval = "APR-" + uid();
        Map<String, Object> restrictionBody = body("requestNo", req, "action", "DEBIT_BLOCK", "reason", "idempotent restriction", "approvalNo", approval);
        ResponseEntity<JsonNode> first = post("/v1/accounts/" + accountId + "/restrictions", restrictionBody, "trace-" + uid());
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        long eventId = first.getBody().get("eventId").asLong();
        ResponseEntity<JsonNode> replay = post("/v1/accounts/" + accountId + "/restrictions", restrictionBody, "trace-" + uid());
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().get("eventId").asLong()).isEqualTo(eventId);
        assertThat(replay.getBody().get("replayed").asBoolean()).isTrue();
        Map<String, Object> changed = new HashMap<>(restrictionBody);
        changed.put("action", "BLOCK_ALL");
        ResponseEntity<JsonNode> conflict = post("/v1/accounts/" + accountId + "/restrictions", changed, "trace-" + uid());
        assertThat(conflict.getStatusCode().value()).isEqualTo(409);
        assertThat(conflict.getBody().get("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(count("SELECT COUNT(*) FROM account_event WHERE account_id = ? AND event_type IN ('DEBIT_BLOCK','BLOCK_ALL')", accountId)).isEqualTo(1);

        // 非法动作 / 非法审批号格式 / 非法状态迁移
        ResponseEntity<JsonNode> badAction = post("/v1/accounts/" + accountId + "/restrictions",
                body("requestNo", "REQ-BADACT-" + uid(), "action", "FREEZE_EVERYTHING", "reason", "bad", "approvalNo", "APR-" + uid()), "trace-" + uid());
        assertThat(badAction.getStatusCode().value()).isEqualTo(400);
        assertThat(badAction.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");
        ResponseEntity<JsonNode> badApproval = post("/v1/accounts/" + accountId + "/restrictions",
                body("requestNo", "REQ-BADAPR-" + uid(), "action", "RELEASE", "reason", "bad approval", "approvalNo", "12345"), "trace-" + uid());
        assertThat(badApproval.getStatusCode().value()).isEqualTo(400);
        ResponseEntity<JsonNode> invalidTransition = restrict(accountId, "DEBIT_BLOCK", "REQ-TRANS-" + uid(), "trace-" + uid());
        assertThat(invalidTransition.getStatusCode().value()).isEqualTo(409);
        assertThat(invalidTransition.getBody().get("code").asText()).isEqualTo("ACCOUNT_STATE_CONFLICT");
    }

    @Test
    void deliveryUnknownEscalatesToManualReviewAndBlocksRedelivery() {
        JsonNode till = newTill();
        String tillId = till.get("tillId").asText();
        String cashAccountId = till.get("cashAccountId").asText();
        String sessionId = newSession(tillId).get("sessionId").asText();
        String accountId = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-FUND-" + uid(), accountId, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        String slipNo = "SLIP-UNKNOWN-" + uid();
        Map<String, Object> withdrawBody = body("slipNo", slipNo, "accountId", accountId, "amountFen", 40000L,
                "sessionId", sessionId, "authorizationRef", "AUTH-WD-" + uid());
        ResponseEntity<JsonNode> withdrawResp = post("/v1/cash-withdrawals", withdrawBody, "trace-" + uid());
        assertThat(withdrawResp.getStatusCode().value()).isEqualTo(200);
        String journalNo = withdrawResp.getBody().get("journalNo").asText();

        ResponseEntity<JsonNode> unknown = post("/v1/cash-withdrawals/" + slipNo + "/delivery",
                body("requestNo", "REQ-DLV-UNKNOWN-" + uid(), "outcome", "UNKNOWN", "confirmationRef", "CONF-" + uid()), "trace-" + uid());
        assertThat(unknown.getStatusCode().value()).isEqualTo(200);
        assertThat(unknown.getBody().get("deliveryState").asText()).isEqualTo("UNKNOWN");
        assertThat(unknown.getBody().get("manualReviewRequired").asBoolean()).isTrue();
        assertThat(unknown.getBody().get("deliveryConfirmedRef").isNull()).isTrue();
        String discrepancyId = unknown.getBody().get("discrepancyId").asText();
        assertThat(discrepancyId).startsWith("DSP-");

        // 查单可解释交付不明
        ResponseEntity<JsonNode> slip = get("/v1/cash-withdrawals/" + slipNo);
        assertThat(slip.getStatusCode().value()).isEqualTo(200);
        assertThat(slip.getBody().get("deliveryState").asText()).isEqualTo("UNKNOWN");
        assertThat(slip.getBody().get("manualReviewRequired").asBoolean()).isTrue();
        assertThat(slip.getBody().get("discrepancyId").asText()).isEqualTo(discrepancyId);
        assertThat(slip.getBody().get("journalNo").asText()).isEqualTo(journalNo);
        assertThat(slip.getBody().get("deliveryExplanation").asText()).isNotBlank();

        // A03：交易查单按调用方 + 业务类型精确匹配（get 辅助方法携带 X-Client-Id）
        ResponseEntity<JsonNode> tx = get("/v1/transactions/" + slipNo + "?type=CASH_WITHDRAWAL");
        assertThat(tx.getStatusCode().value()).isEqualTo(200);
        assertThat(tx.getBody().get("bizNo").asText()).isEqualTo(slipNo);
        assertThat(tx.getBody().get("businessType").asText()).isEqualTo("CASH_WITHDRAWAL");
        assertThat(tx.getBody().get("status").asText()).isEqualTo("POSTED");
        assertThat(tx.getBody().get("journalNo").asText()).isEqualTo(journalNo);
        assertThat(tx.getBody().get("deliveryState").asText()).isEqualTo("UNKNOWN");
        assertThat(tx.getBody().get("manualReviewRequired").asBoolean()).isTrue();
        assertThat(tx.getBody().get("discrepancyId").asText()).isEqualTo(discrepancyId);
        assertThat(tx.getBody().get("deliveryExplanation").asText()).isNotBlank();

        // 交付不明后禁止自动再次交付确认
        ResponseEntity<JsonNode> redelivery = post("/v1/cash-withdrawals/" + slipNo + "/delivery",
                body("requestNo", "REQ-DLV-AGAIN-" + uid(), "outcome", "DELIVERED", "confirmationRef", "CONF-" + uid()), "trace-" + uid());
        assertThat(redelivery.getStatusCode().value()).isEqualTo(422);
        assertThat(redelivery.getBody().get("code").asText()).isEqualTo("DELIVERY_UNKNOWN_MANUAL_REVIEW");
        assertThat(get("/v1/cash-withdrawals/" + slipNo).getBody().get("deliveryState").asText()).isEqualTo("UNKNOWN");

        // 重发原支取交易：不重复入账/交付，仍返回 UNKNOWN 状态与同一凭证
        ResponseEntity<JsonNode> replay = post("/v1/cash-withdrawals", withdrawBody, "trace-" + uid());
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(replay.getBody().get("journalNo").asText()).isEqualTo(journalNo);
        assertThat(replay.getBody().get("deliveryState").asText()).isEqualTo("UNKNOWN");
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", slipNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM cash_delivery_event WHERE slip_no = ?", slipNo)).isEqualTo(1);
        assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(60000L);
        assertThat(get("/v1/accounts/" + cashAccountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(60000L);

        // 待处理记录：交付不明转人工
        assertThat(count("SELECT COUNT(*) FROM till_discrepancy WHERE discrepancy_id = ? AND kind = 'DELIVERY_UNKNOWN' AND status = 'PENDING' AND slip_no = ? AND amount_fen = 40000", discrepancyId, slipNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM cash_slip WHERE slip_no = ? AND discrepancy_id = ?", slipNo, discrepancyId)).isEqualTo(1);

        ResponseEntity<JsonNode> missing = get("/v1/transactions/NO-SUCH-BIZ-" + uid() + "?type=TRANSFER");
        assertThat(missing.getStatusCode().value()).isEqualTo(404);
        assertThat(missing.getBody().get("code").asText()).isEqualTo("TRANSACTION_NOT_FOUND");
    }

    @Test
    void tillCountDifferenceCreatesPendingDiscrepancyAndRejectsInvalidCount() {
        JsonNode till = newTill();
        String tillId = till.get("tillId").asText();
        String sessionId = newSession(tillId).get("sessionId").asText();
        String accountId = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-FUND-" + uid(), accountId, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        // 负数实盘拒绝
        ResponseEntity<JsonNode> negative = post("/v1/tills/" + tillId + "/closures",
                body("sessionId", sessionId, "countedFen", -1L, "requestNo", "REQ-CLOSE-NEG-" + uid()), "trace-" + uid());
        assertThat(negative.getStatusCode().value()).isEqualTo(400);
        assertThat(negative.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");
        assertThat(count("SELECT COUNT(*) FROM till_count WHERE session_id = ?", sessionId)).isZero();

        // 实盘 999.99 元 vs 账面 1000.00 元 -> 短款 1 分，生成 PENDING 差错记录
        String closeReq = "REQ-CLOSE-DIFF-" + uid();
        Map<String, Object> closeBody = body("sessionId", sessionId, "countedFen", 99999L, "requestNo", closeReq);
        ResponseEntity<JsonNode> closed = post("/v1/tills/" + tillId + "/closures", closeBody, "trace-" + uid());
        assertThat(closed.getStatusCode().value()).isEqualTo(200);
        JsonNode result = closed.getBody();
        assertThat(result.get("status").asText()).isEqualTo("CLOSED");
        assertThat(result.get("countedFen").asLong()).isEqualTo(99999L);
        assertThat(result.get("bookFen").asLong()).isEqualTo(100000L);
        assertThat(result.get("differenceFen").asLong()).isEqualTo(-1L);
        String discrepancyId = result.get("discrepancyId").asText();
        String countId = result.get("countId").asText();
        assertThat(discrepancyId).startsWith("DSP-");
        assertThat(countId).startsWith("CNT-");
        assertThat(count("SELECT COUNT(*) FROM till_discrepancy WHERE discrepancy_id = ? AND kind = 'COUNT_DIFF' AND status = 'PENDING' AND count_id = ? AND amount_fen = -1 AND session_id = ?", discrepancyId, countId, sessionId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM till_count WHERE count_id = ? AND counted_fen = 99999 AND book_fen = 100000 AND difference_fen = -1", countId)).isEqualTo(1);
        // 凭证只追加、余额不因盘点差额被改动
        assertThat(get("/v1/accounts/" + till.get("cashAccountId").asText() + "/balance").getBody().get("bookFen").asLong()).isEqualTo(100000L);

        // 重放同一盘点请求：返回同一结果，不重复建单
        ResponseEntity<JsonNode> replay = post("/v1/tills/" + tillId + "/closures", closeBody, "trace-" + uid());
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(replay.getBody().get("countId").asText()).isEqualTo(countId);
        assertThat(replay.getBody().get("discrepancyId").asText()).isEqualTo(discrepancyId);
        assertThat(count("SELECT COUNT(*) FROM till_count WHERE session_id = ?", sessionId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM till_discrepancy WHERE session_id = ?", sessionId)).isEqualTo(1);

        // 已关闭班次用新申请号再次盘点 -> 409
        ResponseEntity<JsonNode> again = post("/v1/tills/" + tillId + "/closures",
                body("sessionId", sessionId, "countedFen", 100000L, "requestNo", "REQ-CLOSE-AGAIN-" + uid()), "trace-" + uid());
        assertThat(again.getStatusCode().value()).isEqualTo(409);
        assertThat(again.getBody().get("code").asText()).isEqualTo("SESSION_ALREADY_CLOSED");
    }

    @Test
    void concurrentDuplicateSlipAndDeliveryRequestsAreIdempotent() throws Exception {
        JsonNode till = newTill();
        String tillId = till.get("tillId").asText();
        String cashAccountId = till.get("cashAccountId").asText();
        String sessionId = newSession(tillId).get("sessionId").asText();
        String accountId = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-FUND-" + uid(), accountId, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        String slipNo = "SLIP-CONC-" + uid();
        Map<String, Object> withdrawBody = body("slipNo", slipNo, "accountId", accountId, "amountFen", 40000L,
                "sessionId", sessionId, "authorizationRef", "AUTH-WD-" + uid());
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    return post("/v1/cash-withdrawals", new HashMap<>(withdrawBody), "trace-conc-" + idx + "-" + uid());
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            String journalNo = null;
            int created = 0;
            int replayed = 0;
            for (Future<ResponseEntity<JsonNode>> future : futures) {
                ResponseEntity<JsonNode> response = future.get(30, TimeUnit.SECONDS);
                assertThat(response.getStatusCode().value()).isEqualTo(200);
                JsonNode json = response.getBody();
                if (journalNo == null) {
                    journalNo = json.get("journalNo").asText();
                }
                assertThat(json.get("journalNo").asText()).isEqualTo(journalNo);
                if (json.get("replayed").asBoolean()) {
                    replayed++;
                } else {
                    created++;
                }
            }
            assertThat(created).isEqualTo(1);
            assertThat(replayed).isEqualTo(threads - 1);
            assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", slipNo)).isEqualTo(1);
            assertThat(count("SELECT COUNT(*) FROM cash_slip WHERE slip_no = ?", slipNo)).isEqualTo(1);
            assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ?", journalNo)).isEqualTo(2);
            assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(60000L);
            assertThat(get("/v1/accounts/" + cashAccountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(60000L);

            // 并发送达同一交付确认请求：只有一次交付事件
            String deliveryReq = "REQ-DLV-CONC-" + uid();
            String confirmRef = "CONF-CONC-" + uid();
            Map<String, Object> deliveryBody = body("requestNo", deliveryReq, "outcome", "DELIVERED", "confirmationRef", confirmRef);
            CountDownLatch ready2 = new CountDownLatch(threads);
            CountDownLatch go2 = new CountDownLatch(1);
            List<Future<ResponseEntity<JsonNode>>> deliveryFutures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                deliveryFutures.add(pool.submit(() -> {
                    ready2.countDown();
                    go2.await(10, TimeUnit.SECONDS);
                    return post("/v1/cash-withdrawals/" + slipNo + "/delivery", new HashMap<>(deliveryBody), "trace-dlv-" + idx + "-" + uid());
                }));
            }
            assertThat(ready2.await(10, TimeUnit.SECONDS)).isTrue();
            go2.countDown();
            int dlvCreated = 0;
            int dlvReplayed = 0;
            for (Future<ResponseEntity<JsonNode>> future : deliveryFutures) {
                ResponseEntity<JsonNode> response = future.get(30, TimeUnit.SECONDS);
                assertThat(response.getStatusCode().value()).isEqualTo(200);
                assertThat(response.getBody().get("deliveryState").asText()).isEqualTo("DELIVERED");
                if (response.getBody().get("replayed").asBoolean()) {
                    dlvReplayed++;
                } else {
                    dlvCreated++;
                }
            }
            assertThat(dlvCreated).isEqualTo(1);
            assertThat(dlvReplayed).isEqualTo(threads - 1);
            assertThat(count("SELECT COUNT(*) FROM cash_delivery_event WHERE slip_no = ?", slipNo)).isEqualTo(1);
            assertThat(count("SELECT COUNT(*) FROM cash_slip WHERE slip_no = ? AND delivery_state = 'DELIVERED' AND delivery_confirmed_ref = ?", slipNo, confirmRef)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }
}
