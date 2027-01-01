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
 * A03 行内转账与并发真实 HTTP 集成测试（00-core 第 5 节逐项 + 查单隔离 + 大小写 + 100 并发）。
 */
class TransferIntegrationTest extends ApiTestBase {

    private Map<String, Object> transferBody(String transferNo, String payer, String payee, long amountFen) {
        return body("transferNo", transferNo, "payerAccountId", payer, "payeeRef", payee, "amountFen", amountFen, "currency", "CNY");
    }

    private ResponseEntity<JsonNode> transfer(String transferNo, String payer, String payee, long amountFen, String traceId) {
        return post("/v1/transfers", transferBody(transferNo, payer, payee, amountFen), traceId);
    }

    private long book(String accountId) {
        return get("/v1/accounts/" + accountId + "/balance").getBody().get("bookFen").asLong();
    }

    private String[] newCustomerWithTwoAccounts() {
        String u = uid();
        ResponseEntity<JsonNode> customer = post("/v1/customers",
                body("customerType", "PERSONAL", "credentialRef", "SIM-REF-" + u, "requestNo", "REQ-CUST-" + u), "trace-" + u);
        assertThat(customer.getStatusCode().value()).isEqualTo(200);
        String customerId = customer.getBody().get("customerId").asText();
        String[] accounts = new String[2];
        for (int i = 0; i < 2; i++) {
            ResponseEntity<JsonNode> account = post("/v1/accounts",
                    body("customerId", customerId, "productCode", "DEMAND_CNY", "currency", "CNY", "requestNo", "REQ-ACC-" + uid()),
                    "trace-" + uid());
            assertThat(account.getStatusCode().value()).isEqualTo(200);
            accounts[i] = account.getBody().get("accountId").asText();
        }
        return accounts;
    }

    @Test
    void sectionFiveStepsOneToThreeProduceExactBalancesEntriesAndConflict() {
        JsonNode till = newTill();
        String tillId = till.get("tillId").asText();
        String cashAccountId = till.get("cashAccountId").asText();
        String sessionId = newSession(tillId).get("sessionId").asText();
        String accountA = newCustomerAccount("CORPORATE");
        String accountB = newCustomerAccount("PERSONAL");

        // 1) A 存入 1000 元
        String depositSlip = "SLIP-D-" + uid();
        ResponseEntity<JsonNode> deposit = deposit(depositSlip, accountA, 100000L, sessionId, "trace-" + uid());
        assertThat(deposit.getStatusCode().value()).isEqualTo(200);
        String depositJournal = deposit.getBody().get("journalNo").asText();

        // 转给 B 300 元
        String transferNo = "TRF-" + uid();
        Map<String, Object> transferBody = transferBody(transferNo, accountA, accountB, 30000L);
        ResponseEntity<JsonNode> transferred = post("/v1/transfers", transferBody, "trace-" + uid());
        assertThat(transferred.getStatusCode().value()).isEqualTo(200);
        JsonNode tx = transferred.getBody();
        String transferJournal = tx.get("journalNo").asText();
        assertThat(transferJournal).startsWith("JRN-");
        assertThat(tx.get("transferNo").asText()).isEqualTo(transferNo);
        assertThat(tx.get("status").asText()).isEqualTo("POSTED");
        assertThat(tx.get("payerAccountId").asText()).isEqualTo(accountA);
        assertThat(tx.get("payeeAccountId").asText()).isEqualTo(accountB);
        assertThat(tx.get("amountFen").asLong()).isEqualTo(30000L);
        assertThat(tx.get("currency").asText()).isEqualTo("CNY");
        assertThat(tx.get("bizDate").asText()).isNotBlank();
        assertThat(tx.get("recordedAt").asText()).isNotBlank();
        assertThat(tx.get("replayed").asBoolean()).isFalse();

        // 凭证：借 付款方存款 / 贷 收款方存款，各 30000 分
        assertThat(count("SELECT COUNT(*) FROM journal WHERE journal_no = ? AND journal_type = 'TRANSFER' AND biz_no = ?", transferJournal, transferNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ?", transferJournal)).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ? AND account_id = ? AND side = 'DEBIT' AND amount_fen = 30000 AND currency = 'CNY'", transferJournal, accountA)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ? AND account_id = ? AND side = 'CREDIT' AND amount_fen = 30000 AND currency = 'CNY'", transferJournal, accountB)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TRANSFER' AND biz_no = ? AND result_ref = ?", transferNo, transferJournal)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'TRANSFER_POSTED' AND biz_no = ?", transferNo)).isEqualTo(1);

        // B 支取 100 元并交付
        String withdrawSlip = "SLIP-W-" + uid();
        String authRef = "AUTH-REF-" + uid();
        Map<String, Object> withdrawBody = body("slipNo", withdrawSlip, "accountId", accountB, "amountFen", 10000L,
                "sessionId", sessionId, "authorizationRef", authRef);
        ResponseEntity<JsonNode> withdrawal = post("/v1/cash-withdrawals", withdrawBody, "trace-" + uid());
        assertThat(withdrawal.getStatusCode().value()).isEqualTo(200);
        String withdrawJournal = withdrawal.getBody().get("journalNo").asText();
        assertThat(post("/v1/cash-withdrawals/" + withdrawSlip + "/delivery",
                body("requestNo", "REQ-DLV-" + uid(), "outcome", "DELIVERED", "confirmationRef", "CONF-" + uid()), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        // 余额：A 700 元、B 200 元、钱箱 900 元；三张两行凭证
        assertThat(book(accountA)).isEqualTo(70000L);
        assertThat(book(accountB)).isEqualTo(20000L);
        assertThat(book(cashAccountId)).isEqualTo(90000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no IN (?, ?, ?)", depositSlip, transferNo, withdrawSlip)).isEqualTo(3);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no IN (?, ?, ?)", depositJournal, transferJournal, withdrawJournal)).isEqualTo(6);

        // 2) 原样重放第三笔（支取）与转账：凭证与余额不变
        ResponseEntity<JsonNode> withdrawReplay = post("/v1/cash-withdrawals", withdrawBody, "trace-" + uid());
        assertThat(withdrawReplay.getStatusCode().value()).isEqualTo(200);
        assertThat(withdrawReplay.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(withdrawReplay.getBody().get("journalNo").asText()).isEqualTo(withdrawJournal);
        assertThat(withdrawReplay.getBody().get("deliveryState").asText()).isEqualTo("DELIVERED");
        ResponseEntity<JsonNode> transferReplay = post("/v1/transfers", transferBody, "trace-" + uid());
        assertThat(transferReplay.getStatusCode().value()).isEqualTo(200);
        assertThat(transferReplay.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(transferReplay.getBody().get("journalNo").asText()).isEqualTo(transferJournal);
        assertThat(book(accountA)).isEqualTo(70000L);
        assertThat(book(accountB)).isEqualTo(20000L);
        assertThat(book(cashAccountId)).isEqualTo(90000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", withdrawSlip)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", transferNo)).isEqualTo(1);

        // 保留原单号将第三笔金额改为 101 元 -> 409 幂等冲突并留痕
        Map<String, Object> withdrawChanged = new HashMap<>(withdrawBody);
        withdrawChanged.put("amountFen", 10100L);
        ResponseEntity<JsonNode> withdrawConflict = post("/v1/cash-withdrawals", withdrawChanged, "trace-" + uid());
        assertThat(withdrawConflict.getStatusCode().value()).isEqualTo(409);
        assertThat(withdrawConflict.getBody().get("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'IDEMPOTENCY_CONFLICT' AND biz_no = ?", withdrawSlip)).isEqualTo(1);
        // 转账同号异额同理
        Map<String, Object> transferChanged = new HashMap<>(transferBody);
        transferChanged.put("amountFen", 10100L);
        ResponseEntity<JsonNode> transferConflict = post("/v1/transfers", transferChanged, "trace-" + uid());
        assertThat(transferConflict.getStatusCode().value()).isEqualTo(409);
        assertThat(transferConflict.getBody().get("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'IDEMPOTENCY_CONFLICT' AND biz_no = ?", transferNo)).isEqualTo(1);
        assertThat(book(accountA)).isEqualTo(70000L);
        assertThat(book(accountB)).isEqualTo(20000L);

        // 3) 冻结 A 500 元：账面仍 700 元，可用 200 元；转 201 元失败；解冻后恢复
        String holdNo = "HLD-" + uid();
        assertThat(hold(holdNo, accountA, 50000L, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        JsonNode balance = get("/v1/accounts/" + accountA + "/balance").getBody();
        assertThat(balance.get("bookFen").asLong()).isEqualTo(70000L);
        assertThat(balance.get("frozenFen").asLong()).isEqualTo(50000L);
        assertThat(balance.get("availableFen").asLong()).isEqualTo(20000L);
        String blockedTransfer = "TRF-FROZEN-" + uid();
        ResponseEntity<JsonNode> rejected = transfer(blockedTransfer, accountA, accountB, 20100L, "trace-" + uid());
        assertThat(rejected.getStatusCode().value()).isEqualTo(422);
        assertThat(rejected.getBody().get("code").asText()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(book(accountA)).isEqualTo(70000L);
        assertThat(book(accountB)).isEqualTo(20000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", blockedTransfer)).isZero();
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TRANSFER' AND biz_no = ?", blockedTransfer)).isZero();

        assertThat(post("/v1/holds/" + holdNo + "/releases",
                body("requestNo", "REQ-REL-" + uid(), "reason", "release after frozen transfer test", "approvalRef", "APR-" + uid()), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        assertThat(get("/v1/accounts/" + accountA + "/balance").getBody().get("availableFen").asLong()).isEqualTo(70000L);
        // 解冻后同一被拒业务号（此前已完整回滚）重新转 201 元成功
        ResponseEntity<JsonNode> recovered = transfer(blockedTransfer, accountA, accountB, 20100L, "trace-" + uid());
        assertThat(recovered.getStatusCode().value()).isEqualTo(200);
        assertThat(recovered.getBody().get("replayed").asBoolean()).isFalse();
        assertThat(book(accountA)).isEqualTo(49900L);
        assertThat(book(accountB)).isEqualTo(40100L);
        assertThat(book(cashAccountId)).isEqualTo(90000L);

        // 钱箱实盘 899 元 vs 账面 900 元 -> 产生 1 元（100 分）差错
        ResponseEntity<JsonNode> closed = post("/v1/tills/" + tillId + "/closures",
                body("sessionId", sessionId, "countedFen", 89900L, "requestNo", "REQ-CLOSE-" + uid()), "trace-" + uid());
        assertThat(closed.getStatusCode().value()).isEqualTo(200);
        assertThat(closed.getBody().get("status").asText()).isEqualTo("CLOSED");
        assertThat(closed.getBody().get("countedFen").asLong()).isEqualTo(89900L);
        assertThat(closed.getBody().get("bookFen").asLong()).isEqualTo(90000L);
        assertThat(closed.getBody().get("differenceFen").asLong()).isEqualTo(-100L);
        String discrepancyId = closed.getBody().get("discrepancyId").asText();
        assertThat(discrepancyId).startsWith("DSP-");
        assertThat(count("SELECT COUNT(*) FROM till_discrepancy WHERE discrepancy_id = ? AND kind = 'COUNT_DIFF' AND status = 'PENDING' AND amount_fen = -100", discrepancyId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM till_count WHERE session_id = ? AND difference_fen = -100", sessionId)).isEqualTo(1);

        // 转账查单（调用方 CLIENT + type=TRANSFER）
        ResponseEntity<JsonNode> txQuery = getAs("/v1/transactions/" + transferNo + "?type=TRANSFER", CLIENT);
        assertThat(txQuery.getStatusCode().value()).isEqualTo(200);
        assertThat(txQuery.getBody().get("businessType").asText()).isEqualTo("TRANSFER");
        assertThat(txQuery.getBody().get("status").asText()).isEqualTo("POSTED");
        assertThat(txQuery.getBody().get("journalNo").asText()).isEqualTo(transferJournal);
    }

    @Test
    void validationRejectsSameAccountSameCustomerWrongAccountTypeRestrictionsAndBadInputs() {
        JsonNode till = newTill();
        String cashAccountId = till.get("cashAccountId").asText();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String[] two = newCustomerWithTwoAccounts();
        String a1 = two[0];
        String a2 = two[1];
        String b1 = newCustomerAccount("CORPORATE");
        assertThat(deposit("SLIP-FUND-" + uid(), a1, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        // 同账户 / 同客户 / 非客户账户
        String sameAccount = "TRF-SAME-ACC-" + uid();
        ResponseEntity<JsonNode> rSame = transfer(sameAccount, a1, a1, 1000L, "trace-" + uid());
        assertThat(rSame.getStatusCode().value()).isEqualTo(422);
        assertThat(rSame.getBody().get("code").asText()).isEqualTo("TRANSFER_SAME_ACCOUNT");
        ResponseEntity<JsonNode> rSameCustomer = transfer("TRF-SAME-CUS-" + uid(), a1, a2, 1000L, "trace-" + uid());
        assertThat(rSameCustomer.getStatusCode().value()).isEqualTo(422);
        assertThat(rSameCustomer.getBody().get("code").asText()).isEqualTo("TRANSFER_SAME_CUSTOMER");
        ResponseEntity<JsonNode> rPayerInternal = transfer("TRF-INT-P-" + uid(), cashAccountId, b1, 1000L, "trace-" + uid());
        assertThat(rPayerInternal.getStatusCode().value()).isEqualTo(422);
        assertThat(rPayerInternal.getBody().get("code").asText()).isEqualTo("TRANSFER_ACCOUNT_NOT_ALLOWED");
        ResponseEntity<JsonNode> rPayeeInternal = transfer("TRF-INT-R-" + uid(), a1, cashAccountId, 1000L, "trace-" + uid());
        assertThat(rPayeeInternal.getStatusCode().value()).isEqualTo(422);
        assertThat(rPayeeInternal.getBody().get("code").asText()).isEqualTo("TRANSFER_ACCOUNT_NOT_ALLOWED");
        ResponseEntity<JsonNode> rUnknownPayer = transfer("TRF-UNK-P-" + uid(), "ACC-missing-" + uid(), b1, 1000L, "trace-" + uid());
        assertThat(rUnknownPayer.getStatusCode().value()).isEqualTo(404);
        assertThat(rUnknownPayer.getBody().get("code").asText()).isEqualTo("ACCOUNT_NOT_FOUND");
        ResponseEntity<JsonNode> rUnknownPayee = transfer("TRF-UNK-R-" + uid(), a1, "ACC-missing-" + uid(), 1000L, "trace-" + uid());
        assertThat(rUnknownPayee.getStatusCode().value()).isEqualTo(404);
        assertThat(rUnknownPayee.getBody().get("code").asText()).isEqualTo("ACCOUNT_NOT_FOUND");
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", sameAccount)).isZero();

        // 币种/金额错误
        ResponseEntity<JsonNode> badCurrency = post("/v1/transfers", body("transferNo", "TRF-USD-" + uid(), "payerAccountId", a1,
                "payeeRef", b1, "amountFen", 1000L, "currency", "USD"), "trace-" + uid());
        assertThat(badCurrency.getStatusCode().value()).isEqualTo(400);
        assertThat(badCurrency.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");
        for (String bad : List.of("-1", "0", "1000000000000000001", "10.9", "\"10\"", "null", "true")) {
            String transferNo = "TRF-BAD-" + uid();
            String raw = "{\"transferNo\":\"" + transferNo + "\",\"payerAccountId\":\"" + a1 + "\",\"payeeRef\":\"" + b1
                    + "\",\"amountFen\":" + bad + ",\"currency\":\"CNY\"}";
            ResponseEntity<JsonNode> response = postRaw("/v1/transfers", raw, "trace-" + uid());
            assertThat(response.getStatusCode().value()).as("amountFen=%s must be rejected", bad).isEqualTo(400);
            assertThat(response.getBody().get("code").asText()).isIn("INVALID_REQUEST", "AMOUNT_OUT_OF_RANGE");
            assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TRANSFER' AND biz_no = ?", transferNo)).isZero();
            assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", transferNo)).isZero();
        }
        // 重复字段（transferNo / amountFen）拒绝
        String dupNo = "TRF-DUP-" + uid();
        String dupRaw = "{\"transferNo\":\"" + dupNo + "\",\"transferNo\":\"" + dupNo + "x\",\"payerAccountId\":\"" + a1
                + "\",\"payeeRef\":\"" + b1 + "\",\"amountFen\":1000,\"currency\":\"CNY\"}";
        ResponseEntity<JsonNode> dupResp = postRaw("/v1/transfers", dupRaw, "trace-" + uid());
        assertThat(dupResp.getStatusCode().value()).isEqualTo(400);
        assertThat(dupResp.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TRANSFER' AND biz_no = ?", dupNo)).isZero();
        // 纠正（严格整数）后同业务号成功
        String correctedNo = "TRF-CORRECT-" + uid();
        String badRaw = "{\"transferNo\":\"" + correctedNo + "\",\"payerAccountId\":\"" + a1 + "\",\"payeeRef\":\"" + b1
                + "\",\"amountFen\":10.9,\"currency\":\"CNY\"}";
        assertThat(postRaw("/v1/transfers", badRaw, "trace-" + uid()).getStatusCode().value()).isEqualTo(400);
        ResponseEntity<JsonNode> corrected = transfer(correctedNo, a1, b1, 1000L, "trace-" + uid());
        assertThat(corrected.getStatusCode().value()).isEqualTo(200);
        assertThat(corrected.getBody().get("replayed").asBoolean()).isFalse();

        // 状态：付款方止付/全部限制拒绝；收款方全部限制拒绝、止付允许收款；待销户拒绝
        assertThat(restrict(a1, "DEBIT_BLOCK", "REQ-R-" + uid(), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        ResponseEntity<JsonNode> payerBlocked = transfer("TRF-P-BLK-" + uid(), a1, b1, 1000L, "trace-" + uid());
        assertThat(payerBlocked.getStatusCode().value()).isEqualTo(422);
        assertThat(payerBlocked.getBody().get("code").asText()).isEqualTo("ACCOUNT_RESTRICTED");
        assertThat(restrict(a1, "RELEASE", "REQ-R-" + uid(), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        assertThat(restrict(b1, "BLOCK_ALL", "REQ-R-" + uid(), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        ResponseEntity<JsonNode> payeeBlocked = transfer("TRF-R-BLK-" + uid(), a1, b1, 1000L, "trace-" + uid());
        assertThat(payeeBlocked.getStatusCode().value()).isEqualTo(422);
        assertThat(payeeBlocked.getBody().get("code").asText()).isEqualTo("ACCOUNT_BLOCKED");
        assertThat(restrict(b1, "RELEASE", "REQ-R-" + uid(), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        assertThat(restrict(b1, "DEBIT_BLOCK", "REQ-R-" + uid(), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        assertThat(transfer("TRF-R-DEBITBLK-" + uid(), a1, b1, 1000L, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        assertThat(restrict(b1, "RELEASE", "REQ-R-" + uid(), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        // 待销户（CLOSING）账户：付款方或收款方均拒绝
        String closingAccount = newCustomerAccount("PERSONAL");
        String dep2 = "SLIP-CL-FUND-" + uid();
        assertThat(deposit(dep2, closingAccount, 5000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        String wd2 = "SLIP-CL-WD-" + uid();
        assertThat(withdraw(wd2, closingAccount, 5000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        assertThat(post("/v1/cash-withdrawals/" + wd2 + "/delivery",
                body("requestNo", "REQ-CL-DLV-" + uid(), "outcome", "DELIVERED", "confirmationRef", "CONF-" + uid()), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        ResponseEntity<JsonNode> closure = post("/v1/accounts/" + closingAccount + "/closures",
                body("requestNo", "REQ-CL-" + uid(), "approvalNo", "APR-" + uid()), "trace-" + uid());
        assertThat(closure.getStatusCode().value()).isEqualTo(202);
        assertThat(closure.getBody().get("status").asText()).isEqualTo("CLOSING");
        ResponseEntity<JsonNode> payerClosing = transfer("TRF-P-CLOSING-" + uid(), closingAccount, b1, 100L, "trace-" + uid());
        assertThat(payerClosing.getStatusCode().value()).isEqualTo(422);
        assertThat(payerClosing.getBody().get("code").asText()).isEqualTo("ACCOUNT_CLOSING");
        ResponseEntity<JsonNode> payeeClosing = transfer("TRF-R-CLOSING-" + uid(), a1, closingAccount, 100L, "trace-" + uid());
        assertThat(payeeClosing.getStatusCode().value()).isEqualTo(422);
        assertThat(payeeClosing.getBody().get("code").asText()).isEqualTo("ACCOUNT_CLOSING");
    }

    @Test
    void transactionQueryIsScopedByCallerAndBusinessTypeWithoutLeakage() {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountA = newCustomerAccount("PERSONAL");
        String accountB = newCustomerAccount("CORPORATE");

        String depositSlip = "SLIP-Q-D-" + uid();
        ResponseEntity<JsonNode> depositResp = deposit(depositSlip, accountA, 100000L, sessionId, "trace-" + uid());
        assertThat(depositResp.getStatusCode().value()).isEqualTo(200);
        String depositJournal = depositResp.getBody().get("journalNo").asText();
        String withdrawSlip = "SLIP-Q-W-" + uid();
        ResponseEntity<JsonNode> withdrawResp = withdraw(withdrawSlip, accountA, 1000L, sessionId, "trace-" + uid());
        assertThat(withdrawResp.getStatusCode().value()).isEqualTo(200);
        String withdrawJournal = withdrawResp.getBody().get("journalNo").asText();

        // 同调用方 + 正确业务类型才可查
        ResponseEntity<JsonNode> dq = getAs("/v1/transactions/" + depositSlip + "?type=CASH_DEPOSIT", CLIENT);
        assertThat(dq.getStatusCode().value()).isEqualTo(200);
        assertThat(dq.getBody().get("businessType").asText()).isEqualTo("CASH_DEPOSIT");
        assertThat(dq.getBody().get("journalNo").asText()).isEqualTo(depositJournal);
        assertThat(dq.getBody().get("status").asText()).isEqualTo("POSTED");
        assertThat(dq.getBody().get("deliveryState").asText()).isEqualTo("RECEIVED");
        ResponseEntity<JsonNode> wq = getAs("/v1/transactions/" + withdrawSlip + "?type=CASH_WITHDRAWAL", CLIENT);
        assertThat(wq.getStatusCode().value()).isEqualTo(200);
        assertThat(wq.getBody().get("journalNo").asText()).isEqualTo(withdrawJournal);
        assertThat(wq.getBody().get("deliveryState").asText()).isEqualTo("PENDING");

        // 业务类型不匹配 -> 404（不得误查）
        ResponseEntity<JsonNode> wrongType = getAs("/v1/transactions/" + depositSlip + "?type=CASH_WITHDRAWAL", CLIENT);
        assertThat(wrongType.getStatusCode().value()).isEqualTo(404);
        assertThat(wrongType.getBody().get("code").asText()).isEqualTo("TRANSACTION_NOT_FOUND");
        // 不同调用方同号 -> 404（不得泄露）
        ResponseEntity<JsonNode> otherCaller = getAs("/v1/transactions/" + depositSlip + "?type=CASH_DEPOSIT", "OTHER-" + uid());
        assertThat(otherCaller.getStatusCode().value()).isEqualTo(404);
        assertThat(otherCaller.getBody().get("code").asText()).isEqualTo("TRANSACTION_NOT_FOUND");
        // 缺少/非法业务类型 -> 400
        ResponseEntity<JsonNode> missingType = getAs("/v1/transactions/" + depositSlip, CLIENT);
        assertThat(missingType.getStatusCode().value()).isEqualTo(400);
        assertThat(missingType.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");
        ResponseEntity<JsonNode> badType = getAs("/v1/transactions/" + depositSlip + "?type=NOT_A_TYPE", CLIENT);
        assertThat(badType.getStatusCode().value()).isEqualTo(400);
        assertThat(badType.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");

        // 不同调用方、不同业务类型复用同一业务号：互不串单
        String sharedNo = "SHARED-" + uid();
        String client1 = "CLI-ONE-" + uid();
        String client2 = "CLI-TWO-" + uid();
        ResponseEntity<JsonNode> c1Deposit = post("/v1/cash-deposits",
                body("slipNo", sharedNo, "accountId", accountA, "amountFen", 5000L, "sessionId", sessionId,
                        "authorizationRef", "AUTH-REF-" + sharedNo), client1, "trace-" + uid());
        assertThat(c1Deposit.getStatusCode().value()).isEqualTo(200);
        String c1Journal = c1Deposit.getBody().get("journalNo").asText();
        ResponseEntity<JsonNode> c2Transfer = post("/v1/transfers", transferBody(sharedNo, accountA, accountB, 1000L), client2, "trace-" + uid());
        assertThat(c2Transfer.getStatusCode().value()).isEqualTo(200);
        String c2Journal = c2Transfer.getBody().get("journalNo").asText();
        assertThat(c2Journal).isNotEqualTo(c1Journal);

        ResponseEntity<JsonNode> c1DepositQ = getAs("/v1/transactions/" + sharedNo + "?type=CASH_DEPOSIT", client1);
        assertThat(c1DepositQ.getStatusCode().value()).isEqualTo(200);
        assertThat(c1DepositQ.getBody().get("journalNo").asText()).isEqualTo(c1Journal);
        ResponseEntity<JsonNode> c1TransferQ = getAs("/v1/transactions/" + sharedNo + "?type=TRANSFER", client1);
        assertThat(c1TransferQ.getStatusCode().value()).isEqualTo(404);
        ResponseEntity<JsonNode> c2TransferQ = getAs("/v1/transactions/" + sharedNo + "?type=TRANSFER", client2);
        assertThat(c2TransferQ.getStatusCode().value()).isEqualTo(200);
        assertThat(c2TransferQ.getBody().get("journalNo").asText()).isEqualTo(c2Journal);
        assertThat(c2TransferQ.getBody().get("businessType").asText()).isEqualTo("TRANSFER");
        ResponseEntity<JsonNode> c2DepositQ = getAs("/v1/transactions/" + sharedNo + "?type=CASH_DEPOSIT", client2);
        assertThat(c2DepositQ.getStatusCode().value()).isEqualTo(404);
        ResponseEntity<JsonNode> thirdDepositQ = getAs("/v1/transactions/" + sharedNo + "?type=CASH_DEPOSIT", "CLI-THREE-" + uid());
        assertThat(thirdDepositQ.getStatusCode().value()).isEqualTo(404);
        ResponseEntity<JsonNode> thirdTransferQ = getAs("/v1/transactions/" + sharedNo + "?type=TRANSFER", "CLI-THREE-" + uid());
        assertThat(thirdTransferQ.getStatusCode().value()).isEqualTo(404);

        // 支取单据查询同样按调用方范围隔离
        String c1WithdrawSlip = "SLIP-Q-C1W-" + uid();
        ResponseEntity<JsonNode> c1Withdraw = post("/v1/cash-withdrawals",
                body("slipNo", c1WithdrawSlip, "accountId", accountA, "amountFen", 1000L, "sessionId", sessionId,
                        "authorizationRef", "AUTH-REF-" + c1WithdrawSlip), client1, "trace-" + uid());
        assertThat(c1Withdraw.getStatusCode().value()).isEqualTo(200);
        assertThat(getAs("/v1/cash-withdrawals/" + c1WithdrawSlip, client1).getStatusCode().value()).isEqualTo(200);
        ResponseEntity<JsonNode> foreign = getAs("/v1/cash-withdrawals/" + c1WithdrawSlip, client2);
        assertThat(foreign.getStatusCode().value()).isEqualTo(404);
        assertThat(foreign.getBody().get("code").asText()).isEqualTo("SLIP_NOT_FOUND");
        assertThat(get("/v1/cash-withdrawals/" + c1WithdrawSlip).getStatusCode().value()).isEqualTo(404);
    }

    @Test
    void businessNumberCaseFollowsDatabaseCaseInsensitiveUniqueKey() {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountA = newCustomerAccount("PERSONAL");
        String accountB = newCustomerAccount("CORPORATE");
        assertThat(deposit("SLIP-FUND-" + uid(), accountA, 50000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        String mixedNo = "Tr-Case-No-" + uid();
        String lowerNo = mixedNo.toLowerCase();
        assertThat(lowerNo).isNotEqualTo(mixedNo);
        String client = "Cli-Case-" + uid();
        String upperClient = client.toUpperCase();
        assertThat(upperClient).isNotEqualTo(client);

        ResponseEntity<JsonNode> first = post("/v1/transfers", transferBody(mixedNo, accountA, accountB, 2000L), client, "trace-" + uid());
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(first.getBody().get("replayed").asBoolean()).isFalse();
        String journalNo = first.getBody().get("journalNo").asText();
        assertThat(first.getBody().get("transferNo").asText()).isEqualTo(mixedNo);

        // 业务号与调用方仅大小写不同、内容相同 -> 视为同一指令重放（与 utf8mb4_0900_ai_ci 唯一键一致）
        ResponseEntity<JsonNode> replay = post("/v1/transfers", transferBody(lowerNo, accountA, accountB, 2000L), upperClient, "trace-" + uid());
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(replay.getBody().get("journalNo").asText()).isEqualTo(journalNo);
        assertThat(book(accountA)).isEqualTo(48000L);
        assertThat(book(accountB)).isEqualTo(2000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE journal_type = 'TRANSFER' AND biz_no = ?", mixedNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TRANSFER' AND biz_no = ?", lowerNo)).isEqualTo(1);

        // 不同内容 + 大小写变体业务号 -> 幂等冲突
        ResponseEntity<JsonNode> conflict = post("/v1/transfers", transferBody(lowerNo, accountA, accountB, 3000L), upperClient, "trace-" + uid());
        assertThat(conflict.getStatusCode().value()).isEqualTo(409);
        assertThat(conflict.getBody().get("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(count("SELECT COUNT(*) FROM journal WHERE journal_type = 'TRANSFER' AND biz_no = ?", mixedNo)).isEqualTo(1);
        // 大小写变体查单同样命中（调用方范围由 DB CI 唯一键语义决定）
        ResponseEntity<JsonNode> query = getAs("/v1/transactions/" + lowerNo + "?type=TRANSFER", upperClient);
        assertThat(query.getStatusCode().value()).isEqualTo(200);
        assertThat(query.getBody().get("journalNo").asText()).isEqualTo(journalNo);

        // 现金单据业务号大小写变体重放（正确类型/调用方范围内），不重复入账
        String slipMixed = "Slip-Case-" + uid();
        Map<String, Object> depositBody = body("slipNo", slipMixed, "accountId", accountA, "amountFen", 1000L,
                "sessionId", sessionId, "authorizationRef", "AUTH-REF-" + uid());
        ResponseEntity<JsonNode> d1 = post("/v1/cash-deposits", depositBody, "trace-" + uid());
        assertThat(d1.getStatusCode().value()).isEqualTo(200);
        Map<String, Object> variantBody = new HashMap<>(depositBody);
        variantBody.put("slipNo", slipMixed.toLowerCase());
        ResponseEntity<JsonNode> d2 = post("/v1/cash-deposits", variantBody, CLIENT.toUpperCase(), "trace-" + uid());
        assertThat(d2.getStatusCode().value()).isEqualTo(200);
        assertThat(d2.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(d2.getBody().get("journalNo").asText()).isEqualTo(d1.getBody().get("journalNo").asText());
        assertThat(count("SELECT COUNT(*) FROM journal WHERE journal_type = 'CASH_DEPOSIT' AND biz_no = ?", slipMixed)).isEqualTo(1);
    }

    @Test
    void hundredConcurrentIdenticalTransfersCreateOnlyOneJournal() throws Exception {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountA = newCustomerAccount("CORPORATE");
        String accountB = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-FUND-" + uid(), accountA, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        String transferNo = "TRF-100-SAME-" + uid();
        Map<String, Object> body = transferBody(transferNo, accountA, accountB, 2000L);
        int threads = 100;
        List<ResponseEntity<JsonNode>> responses = runConcurrently(threads, i -> post("/v1/transfers", new HashMap<>(body), "trace-" + uid()));

        String journalNo = null;
        int created = 0;
        int replayed = 0;
        for (ResponseEntity<JsonNode> response : responses) {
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
        assertThat(count("SELECT COUNT(*) FROM journal WHERE journal_type = 'TRANSFER' AND biz_no = ?", transferNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ?", journalNo)).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TRANSFER' AND biz_no = ?", transferNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'TRANSFER_POSTED' AND biz_no = ?", transferNo)).isEqualTo(1);
        assertThat(book(accountA)).isEqualTo(98000L);
        assertThat(book(accountB)).isEqualTo(2000L);
    }

    @Test
    void hundredDistinctTwentyYuanTransfersCompeteForThousandYuanWithExactlyFiftySuccesses() throws Exception {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountA = newCustomerAccount("CORPORATE");
        String accountB = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-FUND-" + uid(), accountA, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        String prefix = "CMP-" + uid() + "-";
        int threads = 100;
        List<ResponseEntity<JsonNode>> responses = runConcurrently(threads, i -> {
            String transferNo = prefix + String.format("%03d", i);
            return transfer(transferNo, accountA, accountB, 2000L, "trace-" + uid());
        });
        int success = 0;
        int insufficient = 0;
        int other = 0;
        for (ResponseEntity<JsonNode> response : responses) {
            if (response.getStatusCode().value() == 200) {
                assertThat(response.getBody().get("status").asText()).isEqualTo("POSTED");
                success++;
            } else if (response.getStatusCode().value() == 422) {
                assertThat(response.getBody().get("code").asText()).isEqualTo("INSUFFICIENT_FUNDS");
                insufficient++;
            } else {
                other++;
            }
        }
        assertThat(success).isEqualTo(50);
        assertThat(insufficient).isEqualTo(50);
        assertThat(other).isZero();
        assertThat(book(accountA)).isZero();
        assertThat(book(accountB)).isEqualTo(100000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE journal_type = 'TRANSFER' AND biz_no LIKE ?", prefix + "%")).isEqualTo(50);
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TRANSFER' AND biz_no LIKE ?", prefix + "%")).isEqualTo(50);
        assertThat(count("SELECT COUNT(*) FROM journal_entry e JOIN journal j ON j.journal_no = e.journal_no WHERE j.journal_type = 'TRANSFER' AND j.biz_no LIKE ?", prefix + "%")).isEqualTo(100);
        assertThat(count("SELECT COUNT(*) FROM account WHERE book_fen < 0 OR frozen_fen < 0 OR frozen_fen > book_fen")).isZero();
        assertThat(count("SELECT COUNT(*) FROM (SELECT journal_no, currency, SUM(CASE WHEN side = 'DEBIT' THEN amount_fen * sign ELSE 0 END) d, "
                + "SUM(CASE WHEN side = 'CREDIT' THEN amount_fen * sign ELSE 0 END) c FROM journal_entry GROUP BY journal_no, currency HAVING d <> c OR d <= 0) t")).isZero();
    }

    @Test
    void bidirectionalConcurrentTransfersConserveTotalFunds() throws Exception {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountA = newCustomerAccount("CORPORATE");
        String accountB = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-FUND-A-" + uid(), accountA, 60000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        assertThat(deposit("SLIP-FUND-B-" + uid(), accountB, 40000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        String prefix = "BID-" + uid() + "-";
        int threads = 100;
        List<ResponseEntity<JsonNode>> responses = runConcurrently(threads, i -> {
            String transferNo = prefix + String.format("%03d", i);
            if (i < 50) {
                return transfer(transferNo, accountA, accountB, 2000L, "trace-" + uid());
            }
            return transfer(transferNo, accountB, accountA, 2000L, "trace-" + uid());
        });
        int successAB = 0;
        int successBA = 0;
        int insufficient = 0;
        for (int i = 0; i < responses.size(); i++) {
            ResponseEntity<JsonNode> response = responses.get(i);
            if (response.getStatusCode().value() == 200) {
                if (i < 50) {
                    successAB++;
                } else {
                    successBA++;
                }
            } else {
                assertThat(response.getStatusCode().value()).isEqualTo(422);
                assertThat(response.getBody().get("code").asText()).isEqualTo("INSUFFICIENT_FUNDS");
                insufficient++;
            }
        }
        assertThat(successAB + successBA + insufficient).isEqualTo(100);
        assertThat(successAB + successBA).isPositive();
        long expectedA = 60000L - 2000L * successAB + 2000L * successBA;
        long expectedB = 40000L + 2000L * successAB - 2000L * successBA;
        assertThat(book(accountA)).isEqualTo(expectedA);
        assertThat(book(accountB)).isEqualTo(expectedB);
        assertThat(book(accountA) + book(accountB)).isEqualTo(100000L);
        assertThat(book(accountA)).isGreaterThanOrEqualTo(0L);
        assertThat(book(accountB)).isGreaterThanOrEqualTo(0L);
        int expectedJournals = successAB + successBA;
        assertThat(count("SELECT COUNT(*) FROM journal WHERE journal_type = 'TRANSFER' AND biz_no LIKE ?", prefix + "%")).isEqualTo(expectedJournals);
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TRANSFER' AND biz_no LIKE ?", prefix + "%")).isEqualTo(expectedJournals);
        assertThat(count("SELECT COUNT(*) FROM account WHERE book_fen < 0 OR frozen_fen < 0 OR frozen_fen > book_fen")).isZero();
        assertThat(count("SELECT COUNT(*) FROM (SELECT journal_no, currency, SUM(CASE WHEN side = 'DEBIT' THEN amount_fen * sign ELSE 0 END) d, "
                + "SUM(CASE WHEN side = 'CREDIT' THEN amount_fen * sign ELSE 0 END) c FROM journal_entry GROUP BY journal_no, currency HAVING d <> c OR d <= 0) t")).isZero();
    }

    @FunctionalInterface
    private interface Call {
        ResponseEntity<JsonNode> run(int index) throws Exception;
    }

    private List<ResponseEntity<JsonNode>> runConcurrently(int threads, Call call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int index = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(30, TimeUnit.SECONDS);
                    return call.run(index);
                }));
            }
            assertThat(ready.await(60, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<ResponseEntity<JsonNode>> responses = new ArrayList<>(threads);
            for (Future<ResponseEntity<JsonNode>> future : futures) {
                responses.add(future.get(180, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            pool.shutdownNow();
        }
    }

}
