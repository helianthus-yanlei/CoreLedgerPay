package com.example.bank.ledger;

import com.example.bank.ledger.support.ApiTestBase;
import com.example.bank.ledger.support.Digests;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.time.LocalDate;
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
 * A03-R1 P0-01 回归（真实 HTTP）：同一付款账户 + 转账业务号的唯一入账不能依赖自报 X-Client-Id。
 * 保留原调用方同参重放与异参冲突、调用方+动作+业务号查单隔离；其他调用方/大小写/内容变更均不得再次扣款，
 * 也不得取得原凭证；不同付款账户合法同号；升级前历史成功单在迁移回填后同样受保护。
 */
class TransferBusinessGuardIntegrationTest extends ApiTestBase {

    private static final String TRANSFER_BACKFILL_SQL = "INSERT INTO transfer_order (payer_account_id, transfer_no, journal_no, client_id, request_digest, created_at, updated_at) "
            + "SELECT e.account_id, j.biz_no, j.journal_no, c.client_id, c.request_digest, j.recorded_at, j.recorded_at "
            + "FROM journal j "
            + "JOIN journal_entry e ON e.journal_no = j.journal_no AND e.side = 'DEBIT' AND e.sign = 1 "
            + "JOIN ledger_command c ON c.client_id = j.client_id AND c.action = 'TRANSFER' AND c.biz_no = j.biz_no AND c.result_ref = j.journal_no "
            + "WHERE j.journal_type = 'TRANSFER' AND NOT EXISTS (SELECT 1 FROM transfer_order t WHERE t.payer_account_id = e.account_id AND t.transfer_no = j.biz_no)";

    private Map<String, Object> transferBody(String transferNo, String payer, String payee, long amountFen) {
        return body("transferNo", transferNo, "payerAccountId", payer, "payeeRef", payee, "amountFen", amountFen, "currency", "CNY");
    }

    private long book(String accountId) {
        return get("/v1/accounts/" + accountId + "/balance").getBody().get("bookFen").asLong();
    }

    @Test
    void changingCallerHeaderCannotDebitSamePayerTwiceOrLeakOriginalVoucher() {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountA = newCustomerAccount("PERSONAL");
        String accountB = newCustomerAccount("CORPORATE");
        String accountC = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-GUARD-FUND-" + uid(), accountA, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        // A → B 1000 元：A 为 0，B 为 100000 分
        assertThat(post("/v1/transfers", transferBody("TRF-GUARD-AB-" + uid(), accountA, accountB, 100000L), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        assertThat(book(accountA)).isZero();
        assertThat(book(accountB)).isEqualTo(100000L);

        // 以默认调用方提交 RV-ONCE：B → A 转 500 元，只成功一次
        String transferNo = "RV-ONCE-" + uid();
        Map<String, Object> body = transferBody(transferNo, accountB, accountA, 50000L);
        ResponseEntity<JsonNode> first = post("/v1/transfers", body, "trace-" + uid());
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(first.getBody().get("replayed").asBoolean()).isFalse();
        String journalNo = first.getBody().get("journalNo").asText();
        assertThat(book(accountA)).isEqualTo(50000L);
        assertThat(book(accountB)).isEqualTo(50000L);

        // 原调用方同参重放：返回原凭证
        ResponseEntity<JsonNode> replay = post("/v1/transfers", body, "trace-" + uid());
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(replay.getBody().get("journalNo").asText()).isEqualTo(journalNo);

        // 仅把 X-Client-Id 改为 OTHER：必须 409，不能再扣款、不能取得原凭证
        ResponseEntity<JsonNode> foreign = post("/v1/transfers", body, "OTHER", "trace-" + uid());
        assertThat(foreign.getStatusCode().value()).isEqualTo(409);
        assertThat(foreign.getBody().get("code").asText()).isEqualTo("TRANSFER_NUMBER_CONFLICT");
        assertThat(foreign.getBody().get("journalNo")).isNull();
        assertThat(foreign.getBody().get("replayed")).isNull();
        assertThat(foreign.getBody().toString()).doesNotContain(journalNo).doesNotContain("JRN-");
        assertGuardState(accountA, accountB, transferNo, journalNo, accountB, 50000L, 50000L);

        // 其他调用方串行重发、改金额、改收款人、大小写变体：一律 409 且不泄露、不再扣款
        ResponseEntity<JsonNode> foreignAgain = post("/v1/transfers", body, "OTHER", "trace-" + uid());
        assertConflictWithoutVoucher(foreignAgain, journalNo);
        assertConflictWithoutVoucher(post("/v1/transfers", transferBody(transferNo, accountB, accountA, 50001L), "OTHER", "trace-" + uid()), journalNo);
        assertConflictWithoutVoucher(post("/v1/transfers", transferBody(transferNo, accountB, accountC, 50000L), "OTHER", "trace-" + uid()), journalNo);
        assertConflictWithoutVoucher(post("/v1/transfers", transferBody(transferNo.toLowerCase(), accountB, accountA, 50000L), "OTHER", "trace-" + uid()), journalNo);
        assertConflictWithoutVoucher(post("/v1/transfers", transferBody(transferNo.toLowerCase(), accountB, accountA, 50000L), "Other", "trace-" + uid()), journalNo);
        assertGuardState(accountA, accountB, transferNo, journalNo, accountB, 50000L, 50000L);

        // 原调用方异参仍为 409 IDEMPOTENCY_CONFLICT
        ResponseEntity<JsonNode> changedAmount = post("/v1/transfers", transferBody(transferNo, accountB, accountA, 50001L), "trace-" + uid());
        assertThat(changedAmount.getStatusCode().value()).isEqualTo(409);
        assertThat(changedAmount.getBody().get("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
        ResponseEntity<JsonNode> changedPayee = post("/v1/transfers", transferBody(transferNo, accountB, accountC, 50000L), "trace-" + uid());
        assertThat(changedPayee.getStatusCode().value()).isEqualTo(409);
        assertThat(changedPayee.getBody().get("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertGuardState(accountA, accountB, transferNo, journalNo, accountB, 50000L, 50000L);

        // 查单隔离保持：其他调用方 404，原调用方命中原凭证
        ResponseEntity<JsonNode> foreignQuery = getAs("/v1/transactions/" + transferNo + "?type=TRANSFER", "OTHER");
        assertThat(foreignQuery.getStatusCode().value()).isEqualTo(404);
        assertThat(foreignQuery.getBody().get("code").asText()).isEqualTo("TRANSACTION_NOT_FOUND");
        ResponseEntity<JsonNode> ownQuery = getAs("/v1/transactions/" + transferNo + "?type=TRANSFER", CLIENT);
        assertThat(ownQuery.getStatusCode().value()).isEqualTo(200);
        assertThat(ownQuery.getBody().get("journalNo").asText()).isEqualTo(journalNo);
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'TRANSFER_NUMBER_CONFLICT' AND biz_no = ?", transferNo)).isGreaterThanOrEqualTo(1);
    }

    @Test
    void concurrentFirstSubmissionsByDifferentCallersDebitSamePayerOnlyOnce() throws Exception {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String payer = newCustomerAccount("PERSONAL");
        String payee = newCustomerAccount("CORPORATE");
        assertThat(deposit("SLIP-TWOC-FUND-" + uid(), payer, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        String transferNo = "RV-TWOC-" + uid();
        int callers = 8;
        String[] clientIds = new String[callers];
        String u = uid();
        for (int i = 0; i < callers; i++) {
            clientIds[i] = "CL-TWOC-" + i + "-" + u;
        }
        Map<String, Object> body = transferBody(transferNo, payer, payee, 20000L);
        List<ResponseEntity<JsonNode>> responses = runConcurrently(callers, i -> post("/v1/transfers", new HashMap<>(body), clientIds[i], "trace-" + uid()));

        int winnerIndex = -1;
        int conflicts = 0;
        for (int i = 0; i < callers; i++) {
            ResponseEntity<JsonNode> response = responses.get(i);
            if (response.getStatusCode().value() == 200) {
                assertThat(winnerIndex).as("only one caller may book the transfer").isEqualTo(-1);
                winnerIndex = i;
                assertThat(response.getBody().get("replayed").asBoolean()).isFalse();
            } else {
                assertThat(response.getStatusCode().value()).isEqualTo(409);
                assertThat(response.getBody().get("code").asText()).isEqualTo("TRANSFER_NUMBER_CONFLICT");
                assertThat(response.getBody().get("journalNo")).isNull();
                conflicts++;
            }
        }
        assertThat(winnerIndex).isGreaterThanOrEqualTo(0);
        assertThat(conflicts).isEqualTo(callers - 1);
        String winnerJournal = responses.get(winnerIndex).getBody().get("journalNo").asText();
        assertGuardState(payer, payee, transferNo, winnerJournal, payer, 80000L, 20000L);

        // 只有一次扣款：付款方 100000-20000=80000、收款方 20000；仅 1 张凭证、1 条转账指令
        assertThat(book(payer)).isEqualTo(80000L);
        assertThat(book(payee)).isEqualTo(20000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE journal_type = 'TRANSFER' AND biz_no = ?", transferNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ?", winnerJournal)).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TRANSFER' AND biz_no = ?", transferNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM transfer_order WHERE transfer_no = ? AND journal_no = ? AND client_id = ?", transferNo, winnerJournal, clientIds[winnerIndex])).isEqualTo(1);

        // 胜出调用方重放/查单正常；失败调用方查单 404，重试仍冲突
        ResponseEntity<JsonNode> winnerReplay = post("/v1/transfers", body, clientIds[winnerIndex], "trace-" + uid());
        assertThat(winnerReplay.getStatusCode().value()).isEqualTo(200);
        assertThat(winnerReplay.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(winnerReplay.getBody().get("journalNo").asText()).isEqualTo(winnerJournal);
        assertThat(getAs("/v1/transactions/" + transferNo + "?type=TRANSFER", clientIds[winnerIndex]).getBody().get("journalNo").asText()).isEqualTo(winnerJournal);
        for (int i = 0; i < callers; i++) {
            if (i == winnerIndex) {
                continue;
            }
            ResponseEntity<JsonNode> query = getAs("/v1/transactions/" + transferNo + "?type=TRANSFER", clientIds[i]);
            assertThat(query.getStatusCode().value()).isEqualTo(404);
            assertConflictWithoutVoucher(post("/v1/transfers", body, clientIds[i], "trace-" + uid()), winnerJournal);
        }
        assertThat(book(payer)).isEqualTo(80000L);
        assertThat(book(payee)).isEqualTo(20000L);
    }

    @Test
    void sameBusinessNumberOnDifferentPayerAccountsIsLegalAndIsolated() throws Exception {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountA = newCustomerAccount("PERSONAL");
        String accountB = newCustomerAccount("CORPORATE");
        String accountC = newCustomerAccount("PERSONAL");
        String accountD = newCustomerAccount("CORPORATE");
        assertThat(deposit("SLIP-MULTI-FA-" + uid(), accountA, 50000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        assertThat(deposit("SLIP-MULTI-FC-" + uid(), accountC, 50000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        String sharedNo = "SAME-PAYER-" + uid();
        String caller1 = "CL-PAYER1-" + uid();
        String caller2 = "CL-PAYER2-" + uid();
        Map<String, Object> body1 = transferBody(sharedNo, accountA, accountB, 2000L);
        Map<String, Object> body2 = transferBody(sharedNo, accountC, accountD, 3000L);
        List<ResponseEntity<JsonNode>> responses = runConcurrently(2, i -> i == 0
                ? post("/v1/transfers", body1, caller1, "trace-" + uid())
                : post("/v1/transfers", body2, caller2, "trace-" + uid()));
        assertThat(responses.get(0).getStatusCode().value()).isEqualTo(200);
        assertThat(responses.get(1).getStatusCode().value()).isEqualTo(200);
        String journal1 = responses.get(0).getBody().get("journalNo").asText();
        String journal2 = responses.get(1).getBody().get("journalNo").asText();
        assertThat(journal1).isNotEqualTo(journal2);
        assertThat(responses.get(0).getBody().get("replayed").asBoolean()).isFalse();
        assertThat(responses.get(1).getBody().get("replayed").asBoolean()).isFalse();

        // 两笔均独立入账：业务号不是全局唯一，只按付款账户 + 业务号防重
        assertThat(book(accountA)).isEqualTo(48000L);
        assertThat(book(accountB)).isEqualTo(2000L);
        assertThat(book(accountC)).isEqualTo(47000L);
        assertThat(book(accountD)).isEqualTo(3000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE journal_type = 'TRANSFER' AND biz_no = ?", sharedNo)).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM transfer_order WHERE transfer_no = ?", sharedNo)).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM transfer_order WHERE transfer_no = ? AND payer_account_id = ?", sharedNo, accountA)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM transfer_order WHERE transfer_no = ? AND payer_account_id = ?", sharedNo, accountC)).isEqualTo(1);

        // 各自重放/查单只得到自己的凭证；跨调用方重试同一付款账户被拒且不泄露
        ResponseEntity<JsonNode> r1 = post("/v1/transfers", body1, caller1, "trace-" + uid());
        ResponseEntity<JsonNode> r2 = post("/v1/transfers", body2, caller2, "trace-" + uid());
        assertThat(r1.getStatusCode().value()).isEqualTo(200);
        assertThat(r1.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(r1.getBody().get("journalNo").asText()).isEqualTo(journal1);
        assertThat(r2.getStatusCode().value()).isEqualTo(200);
        assertThat(r2.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(r2.getBody().get("journalNo").asText()).isEqualTo(journal2);
        assertThat(getAs("/v1/transactions/" + sharedNo + "?type=TRANSFER", caller1).getBody().get("journalNo").asText()).isEqualTo(journal1);
        assertThat(getAs("/v1/transactions/" + sharedNo + "?type=TRANSFER", caller2).getBody().get("journalNo").asText()).isEqualTo(journal2);
        // 第三调用方（未占用该调用方+业务号键）对付款账户 A 重试同号 -> 由 (付款账户, 业务号) 占位拦截
        String caller3 = "CL-PAYER3-" + uid();
        ResponseEntity<JsonNode> crossRetry = post("/v1/transfers", transferBody(sharedNo, accountA, accountB, 2000L), caller3, "trace-" + uid());
        assertThat(crossRetry.getStatusCode().value()).isEqualTo(409);
        assertThat(crossRetry.getBody().get("code").asText()).isEqualTo("TRANSFER_NUMBER_CONFLICT");
        assertThat(crossRetry.getBody().get("journalNo")).isNull();
        // 同一调用方复用自己已占用的业务号去转另一个付款人：保留既有 调用方+业务号 幂等语义 -> IDEMPOTENCY_CONFLICT
        ResponseEntity<JsonNode> sameCallerOtherPayer = post("/v1/transfers", transferBody(sharedNo, accountA, accountB, 2000L), caller2, "trace-" + uid());
        assertThat(sameCallerOtherPayer.getStatusCode().value()).isEqualTo(409);
        assertThat(sameCallerOtherPayer.getBody().get("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(sameCallerOtherPayer.getBody().get("journalNo")).isNull();
        assertThat(book(accountA)).isEqualTo(48000L);
        assertThat(book(accountB)).isEqualTo(2000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", sharedNo)).isEqualTo(2);
    }

    @Test
    void preUpgradeHistoricalSuccessfulTransferIsProtectedAfterBackfillWithoutRewritingHistory() {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String payer = newCustomerAccount("CORPORATE");
        String payee = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-LEGACY-FUND-" + uid(), payer, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        // 构造“升级前已成功”的转账历史数据：仅有 ledger_command/journal/journal_entry 与余额，尚无 transfer_order 占位
        String legacyNo = "LEGACY-TR-" + uid();
        String legacyJournal = "JRN-LEGACY-" + uid();
        String legacyClient = "LEGACY-CLI-" + uid();
        long amount = 10000L;
        LocalDate bizDate = LocalDate.of(2026, 12, 31);
        String digest = Digests.sha256Hex("TRANSFER\n" + Digests.canonicalKey(legacyNo) + "\n" + Digests.canonicalKey(payer)
                + "\n" + Digests.canonicalKey(payee) + "\n" + amount + "\nCNY");
        jdbcTemplate.update("INSERT INTO journal (journal_no, biz_date, journal_type, biz_no, client_id, trace_id, recorded_at) "
                + "VALUES (?, ?, 'TRANSFER', ?, ?, ?, UTC_TIMESTAMP(3))", legacyJournal, java.sql.Date.valueOf(bizDate), legacyNo, legacyClient, "trace-legacy-" + uid());
        jdbcTemplate.update("INSERT INTO journal_entry (journal_no, line_no, account_id, side, amount_fen, sign, currency, biz_date) "
                + "VALUES (?, 1, ?, 'DEBIT', ?, 1, 'CNY', ?)", legacyJournal, payer, amount, java.sql.Date.valueOf(bizDate));
        jdbcTemplate.update("INSERT INTO journal_entry (journal_no, line_no, account_id, side, amount_fen, sign, currency, biz_date) "
                + "VALUES (?, 2, ?, 'CREDIT', ?, 1, 'CNY', ?)", legacyJournal, payee, amount, java.sql.Date.valueOf(bizDate));
        jdbcTemplate.update("INSERT INTO ledger_command (client_id, action, biz_no, request_digest, result_ref, created_at, updated_at) "
                + "VALUES (?, 'TRANSFER', ?, ?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", legacyClient, legacyNo, digest, legacyJournal);
        assertThat(jdbcTemplate.update("UPDATE account SET book_fen = book_fen - ?, version = version + 1, updated_at = UTC_TIMESTAMP(3) WHERE account_id = ?", amount, payer)).isEqualTo(1);
        assertThat(jdbcTemplate.update("UPDATE account SET book_fen = book_fen + ?, version = version + 1, updated_at = UTC_TIMESTAMP(3) WHERE account_id = ?", amount, payee)).isEqualTo(1);
        assertThat(book(payer)).isEqualTo(90000L);
        assertThat(book(payee)).isEqualTo(10000L);
        assertThat(count("SELECT COUNT(*) FROM transfer_order WHERE payer_account_id = ? AND transfer_no = ?", payer, legacyNo)).isZero();

        // 升级迁移中的历史回填（与 V5 相同 SQL）：为既有成功单补充占位
        assertThat(jdbcTemplate.update(TRANSFER_BACKFILL_SQL)).isGreaterThanOrEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM transfer_order WHERE payer_account_id = ? AND transfer_no = ? AND journal_no = ? AND client_id = ?", payer, legacyNo, legacyJournal, legacyClient)).isEqualTo(1);

        // 原调用方同参重放（含大小写变体）：返回原凭证，不再入账
        ResponseEntity<JsonNode> replay = post("/v1/transfers", transferBody(legacyNo, payer, payee, amount), legacyClient, "trace-" + uid());
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(replay.getBody().get("journalNo").asText()).isEqualTo(legacyJournal);
        ResponseEntity<JsonNode> replayLower = post("/v1/transfers", transferBody(legacyNo.toLowerCase(), payer, payee, amount), legacyClient.toUpperCase(), "trace-" + uid());
        assertThat(replayLower.getStatusCode().value()).isEqualTo(200);
        assertThat(replayLower.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(replayLower.getBody().get("journalNo").asText()).isEqualTo(legacyJournal);

        // 其他调用方用同一付款账户 + 历史业务号（含大小写变体、变更内容）：409，不得再扣款、不得取得原凭证
        String otherCaller = "OTHER-LEGACY-" + uid();
        assertConflictWithoutVoucher(post("/v1/transfers", transferBody(legacyNo, payer, payee, amount), otherCaller, "trace-" + uid()), legacyJournal);
        assertConflictWithoutVoucher(post("/v1/transfers", transferBody(legacyNo.toLowerCase(), payer, payee, amount), otherCaller, "trace-" + uid()), legacyJournal);
        assertConflictWithoutVoucher(post("/v1/transfers", transferBody(legacyNo, payer, payee, amount + 1L), otherCaller, "trace-" + uid()), legacyJournal);

        // 原调用方异参：409 IDEMPOTENCY_CONFLICT
        ResponseEntity<JsonNode> conflict = post("/v1/transfers", transferBody(legacyNo, payer, payee, amount + 1L), legacyClient, "trace-" + uid());
        assertThat(conflict.getStatusCode().value()).isEqualTo(409);
        assertThat(conflict.getBody().get("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");

        // 历史未被改写：仅一张原凭证、余额不变、占位唯一且回填凭证号与原调用方不变
        assertThat(book(payer)).isEqualTo(90000L);
        assertThat(book(payee)).isEqualTo(10000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", legacyNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE journal_no = ? AND biz_no = ? AND client_id = ?", legacyJournal, legacyNo, legacyClient)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM transfer_order WHERE payer_account_id = ? AND transfer_no = ? AND journal_no = ? AND client_id = ?", payer, legacyNo, legacyJournal, legacyClient)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TRANSFER' AND biz_no = ?", legacyNo)).isEqualTo(1);
    }

    private void assertGuardState(String accountA, String accountB, String transferNo, String journalNo, String payer,
                                   long expectedBookA, long expectedBookB) {
        assertThat(book(accountA)).isEqualTo(expectedBookA);
        assertThat(book(accountB)).isEqualTo(expectedBookB);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE journal_type = 'TRANSFER' AND biz_no = ?", transferNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TRANSFER' AND biz_no = ?", transferNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM transfer_order WHERE payer_account_id = ? AND transfer_no = ? AND journal_no = ?", payer, transferNo, journalNo)).isEqualTo(1);
    }

    private void assertConflictWithoutVoucher(ResponseEntity<JsonNode> response, String originalJournalNo) {
        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(response.getBody().get("code").asText()).isEqualTo("TRANSFER_NUMBER_CONFLICT");
        assertThat(response.getBody().get("journalNo")).isNull();
        assertThat(response.getBody().get("replayed")).isNull();
        assertThat(response.getBody().toString()).doesNotContain(originalJournalNo).doesNotContain("JRN-");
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
            assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<ResponseEntity<JsonNode>> responses = new ArrayList<>(threads);
            for (Future<ResponseEntity<JsonNode>> future : futures) {
                responses.add(future.get(120, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            pool.shutdownNow();
        }
    }
}
