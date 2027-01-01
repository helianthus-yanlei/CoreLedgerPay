package com.example.bank.ledger;

import com.example.bank.ledger.support.ApiTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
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
 * A03：账户流水稳定分页（新分录并发插入期间不重复、不遗漏已有分录、顺序确定）与
 * 转账/冻结后的独立 SQL 账实重算（重放=快照、冻结汇总、凭证平衡、总额守恒）。
 */
class A03ConsistencyAndPaginationTest extends ApiTestBase {

    @Test
    void entryPaginationIsStableWhileNewEntriesAreInsertedConcurrently() throws Exception {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountId = newCustomerAccount("CORPORATE");
        List<String> initialKeys = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            String slipNo = "SLIP-PG-INIT-" + uid();
            ResponseEntity<JsonNode> resp = deposit(slipNo, accountId, 100L, sessionId, "trace-" + uid());
            assertThat(resp.getStatusCode().value()).isEqualTo(200);
            initialKeys.add(entryKey(resp.getBody().get("journalNo").asText(), accountId));
        }
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE account_id = ?", accountId)).isEqualTo(12);

        // 先取第一页固定游标，然后并发插入 20 条新分录，同时用游标继续翻页
        ResponseEntity<JsonNode> firstPage = get("/v1/accounts/" + accountId + "/entries?limit=3");
        assertThat(firstPage.getStatusCode().value()).isEqualTo(200);
        List<JsonNode> seen = new ArrayList<>();
        firstPage.getBody().get("entries").forEach(seen::add);
        String cursor = firstPage.getBody().get("nextCursor").asText();
        assertThat(cursor).isNotBlank();

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            CountDownLatch ready = new CountDownLatch(4);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Integer>> writers = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                writers.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(30, TimeUnit.SECONDS);
                    int ok = 0;
                    for (int i = 0; i < 5; i++) {
                        ResponseEntity<JsonNode> r = deposit("SLIP-PG-INS-" + uid(), accountId, 100L, sessionId, "trace-" + uid());
                        if (r.getStatusCode().value() == 200) {
                            ok++;
                        }
                    }
                    return ok;
                }));
            }
            assertThat(ready.await(30, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            while (true) {
                ResponseEntity<JsonNode> page = get("/v1/accounts/" + accountId + "/entries?limit=3&cursor=" + cursor);
                assertThat(page.getStatusCode().value()).isEqualTo(200);
                page.getBody().get("entries").forEach(seen::add);
                if (!page.getBody().get("hasMore").asBoolean()) {
                    break;
                }
                cursor = page.getBody().get("nextCursor").asText();
                assertThat(cursor).isNotBlank();
            }
            int inserted = 0;
            for (Future<Integer> writer : writers) {
                inserted += writer.get(60, TimeUnit.SECONDS);
            }
            assertThat(inserted).isEqualTo(20);

            // 第一轮翻页：无重复、严格升序，且初始 12 条全部出现
            List<String> seenKeys = new ArrayList<>();
            for (JsonNode entry : seen) {
                seenKeys.add(key(entry));
            }
            assertThat(new HashSet<>(seenKeys)).hasSameSizeAs(seenKeys);
            assertStrictlyAscending(seen);
            assertThat(seenKeys).containsAll(initialKeys);

            // 新开一轮完整分页（limit=7）：与数据库按 (biz_date, journal_no, line_no) 的稳定顺序完全一致
            List<JsonNode> fresh = new ArrayList<>();
            String next = null;
            while (true) {
                ResponseEntity<JsonNode> page = get("/v1/accounts/" + accountId + "/entries?limit=7" + (next == null ? "" : "&cursor=" + next));
                assertThat(page.getStatusCode().value()).isEqualTo(200);
                page.getBody().get("entries").forEach(fresh::add);
                if (!page.getBody().get("hasMore").asBoolean()) {
                    break;
                }
                next = page.getBody().get("nextCursor").asText();
                assertThat(next).isNotBlank();
            }
            List<String> dbKeys = jdbcTemplate.query(
                    "SELECT journal_no, line_no FROM journal_entry WHERE account_id = ? ORDER BY biz_date, journal_no, line_no",
                    (rs, rowNum) -> rs.getString("journal_no") + "#" + rs.getInt("line_no"), accountId);
            List<String> freshKeys = new ArrayList<>();
            for (JsonNode entry : fresh) {
                freshKeys.add(key(entry));
            }
            assertThat(freshKeys).containsExactlyElementsOf(dbKeys);
            assertThat(dbKeys).hasSize(32);
            assertStrictlyAscending(fresh);
            // 再次读取第一页，结果与上一轮 fresh 的第一页完全一致（确定性）
            ResponseEntity<JsonNode> firstAgain = get("/v1/accounts/" + accountId + "/entries?limit=7");
            List<String> firstAgainKeys = new ArrayList<>();
            firstAgain.getBody().get("entries").forEach(e -> firstAgainKeys.add(key(e)));
            assertThat(firstAgainKeys).containsExactlyElementsOf(freshKeys.subList(0, 7));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void independentSqlReplayAfterTransfersAndHoldsMatchesEveryAccountSnapshot() {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountA = newCustomerAccount("CORPORATE");
        String accountB = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-SQL-FUND-" + uid(), accountA, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        assertThat(post("/v1/transfers", body("transferNo", "TRF-SQL-1-" + uid(), "payerAccountId", accountA, "payeeRef", accountB,
                "amountFen", 30000L, "currency", "CNY"), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        assertThat(post("/v1/transfers", body("transferNo", "TRF-SQL-2-" + uid(), "payerAccountId", accountB, "payeeRef", accountA,
                "amountFen", 5000L, "currency", "CNY"), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        String holdNo = "HLD-SQL-" + uid();
        assertThat(hold(holdNo, accountA, 20000L, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        assertThat(post("/v1/holds/" + holdNo + "/releases",
                body("requestNo", "REQ-SQL-REL-" + uid(), "reason", "release for sql replay", "approvalRef", "APR-" + uid()), "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        // 期望余额：A = 100000 - 30000 + 5000 = 75000；B = 30000 - 5000 = 25000；A+B 守恒 = 100000
        assertThat(get("/v1/accounts/" + accountA + "/balance").getBody().get("bookFen").asLong()).isEqualTo(75000L);
        assertThat(get("/v1/accounts/" + accountB + "/balance").getBody().get("bookFen").asLong()).isEqualTo(25000L);
        assertThat(get("/v1/accounts/" + accountA + "/balance").getBody().get("frozenFen").asLong()).isZero();

        // ① 从零重放全部 journal_entry 与每个 account.book_fen 快照一致
        assertThat(count("SELECT COUNT(*) FROM (SELECT a.account_id FROM account a LEFT JOIN journal_entry e ON e.account_id = a.account_id "
                + "GROUP BY a.account_id, a.book_fen, a.normal_side HAVING a.book_fen <> COALESCE(SUM(CASE WHEN e.side = a.normal_side "
                + "THEN e.amount_fen * e.sign ELSE -e.amount_fen * e.sign END), 0)) t")).isZero();
        // ② 每张凭证每币种借贷平衡且至少两条分录
        assertThat(count("SELECT COUNT(*) FROM (SELECT journal_no, currency, SUM(CASE WHEN side = 'DEBIT' THEN amount_fen * sign ELSE 0 END) d, "
                + "SUM(CASE WHEN side = 'CREDIT' THEN amount_fen * sign ELSE 0 END) c FROM journal_entry GROUP BY journal_no, currency "
                + "HAVING d <> c OR d <= 0) t")).isZero();
        assertThat(count("SELECT COUNT(*) FROM journal j WHERE (SELECT COUNT(*) FROM journal_entry e WHERE e.journal_no = j.journal_no) < 2")).isZero();
        // ③ 冻结当前态 == 有效冻结明细合计；无负余额；冻结不超过账面
        assertThat(count("SELECT COUNT(*) FROM account a WHERE a.frozen_fen <> (SELECT COALESCE(SUM(h.amount_fen), 0) FROM fund_hold h "
                + "WHERE h.account_id = a.account_id AND h.state = 'ACTIVE')")).isZero();
        assertThat(count("SELECT COUNT(*) FROM account WHERE book_fen < 0 OR frozen_fen < 0 OR frozen_fen > book_fen")).isZero();
        // ④ 全库分币种借贷总额相等
        List<Map<String, Object>> totals = jdbcTemplate.queryForList(
                "SELECT currency, SUM(CASE WHEN side = 'DEBIT' THEN amount_fen * sign ELSE 0 END) AS debit_total, "
                        + "SUM(CASE WHEN side = 'CREDIT' THEN amount_fen * sign ELSE 0 END) AS credit_total FROM journal_entry GROUP BY currency");
        assertThat(totals).isNotEmpty();
        for (Map<String, Object> row : totals) {
            long debit = ((Number) row.get("debit_total")).longValue();
            long credit = ((Number) row.get("credit_total")).longValue();
            assertThat(debit).isEqualTo(credit).isPositive();
        }
        // ⑤ 本用例每户独立重放（SQL 聚合 effect）与该户账面快照一致
        assertThat(replayedBook(accountA)).isEqualTo(75000L);
        assertThat(replayedBook(accountB)).isEqualTo(25000L);
        assertThat(replayedBook(accountA) + replayedBook(accountB)).isEqualTo(100000L);
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TRANSFER' AND biz_no LIKE 'TRF-SQL-%' AND result_ref IS NOT NULL")).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE journal_type = 'TRANSFER' AND biz_no LIKE 'TRF-SQL-%'")).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM fund_hold WHERE hold_no = ? AND state = 'RELEASED'", holdNo)).isEqualTo(1);
    }

    private long replayedBook(String accountId) {
        Long value = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(CASE WHEN e.side = a.normal_side THEN e.amount_fen * e.sign ELSE -e.amount_fen * e.sign END), 0) "
                        + "FROM journal_entry e JOIN account a ON a.account_id = e.account_id WHERE e.account_id = ?", Long.class, accountId);
        return value == null ? 0L : value;
    }

    private String entryKey(String journalNo, String accountId) {
        Integer lineNo = jdbcTemplate.queryForObject(
                "SELECT line_no FROM journal_entry WHERE journal_no = ? AND account_id = ?", Integer.class, journalNo, accountId);
        return journalNo + "#" + lineNo;
    }

    private String key(JsonNode entry) {
        return entry.get("journalNo").asText() + "#" + entry.get("lineNo").asInt();
    }

    private void assertStrictlyAscending(List<JsonNode> entries) {
        for (int i = 1; i < entries.size(); i++) {
            JsonNode prev = entries.get(i - 1);
            JsonNode cur = entries.get(i);
            int cmp = prev.get("bizDate").asText().compareTo(cur.get("bizDate").asText());
            if (cmp == 0) {
                cmp = prev.get("journalNo").asText().compareTo(cur.get("journalNo").asText());
            }
            if (cmp == 0) {
                cmp = Integer.compare(prev.get("lineNo").asInt(), cur.get("lineNo").asInt());
            }
            assertThat(cmp).as("entries must be strictly ascending by (bizDate, journalNo, lineNo)").isLessThan(0);
        }
    }

}
