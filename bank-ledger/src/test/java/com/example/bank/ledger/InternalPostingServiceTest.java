package com.example.bank.ledger;

import com.example.bank.ledger.api.dto.AccountResponse;
import com.example.bank.ledger.api.dto.BalanceResponse;
import com.example.bank.ledger.domain.AmountLimits;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.posting.InternalPostingCommand;
import com.example.bank.ledger.posting.InternalPostingLine;
import com.example.bank.ledger.posting.InternalPostingResult;
import com.example.bank.ledger.posting.InternalPostingService;
import com.example.bank.ledger.posting.PostedEntry;
import com.example.bank.ledger.service.AccountService;
import com.example.bank.ledger.service.CustomerService;
import com.example.bank.ledger.support.TestFixtures;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static com.example.bank.ledger.support.TestFixtures.postFunding;

/**
 * 内部复式记账内核测试：借贷平衡与余额方向、金额边界、余额不足、幂等重放/冲突、并发同号只记一次。
 * 仅服务内调用，不经过 HTTP（HTTP 层无任意记账接口由 AccountOpeningIntegrationTest 验证）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
class InternalPostingServiceTest {

    @Autowired
    private CustomerService customerService;

    @Autowired
    private AccountService accountService;

    @Autowired
    private InternalPostingService postingService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void balancedPostingUpdatesBalancesAndWritesJournalAndEntries() {
        AccountResponse clearing = TestFixtures.newInternalAccount(accountService, "1002");
        AccountResponse customer = TestFixtures.newCustomerAccount(customerService, accountService, "CORPORATE");
        assertThat(clearing.normalSide()).isEqualTo("DEBIT");
        assertThat(clearing.bookFen()).isZero();
        assertThat(customer.normalSide()).isEqualTo("CREDIT");
        assertThat(customer.subjectCode()).isEqualTo("2002");

        String bizNo = "BIZ-FUND-" + TestFixtures.uid();
        InternalPostingCommand cmd = TestFixtures.funding(bizNo, clearing, customer, 100_000L);
        InternalPostingResult result = postingService.postInternal(cmd);

        assertThat(result.journalNo()).startsWith("JRN-");
        assertThat(result.replayed()).isFalse();
        assertThat(result.bizNo()).isEqualTo(bizNo);
        assertThat(result.journalType()).isEqualTo("INTERNAL_FUNDING");
        assertThat(result.bizDate()).isEqualTo(TestFixtures.BIZ_DATE);
        assertThat(result.traceId()).isEqualTo(cmd.traceId());
        assertThat(result.recordedAt()).isNotNull();
        assertThat(result.entries()).containsExactly(
                new PostedEntry(1, clearing.accountId(), "DEBIT", 100_000L, 1, "CNY"),
                new PostedEntry(2, customer.accountId(), "CREDIT", 100_000L, 1, "CNY"));

        // 独立 SQL 核对凭证与分录落库
        Map<String, Object> journal = jdbcTemplate.queryForMap(
                "SELECT journal_type, biz_no, client_id, trace_id, biz_date, recorded_at FROM journal WHERE journal_no = ?",
                result.journalNo());
        assertThat(journal.get("journal_type")).isEqualTo("INTERNAL_FUNDING");
        assertThat(journal.get("biz_no")).isEqualTo(bizNo);
        assertThat(journal.get("client_id")).isEqualTo(TestFixtures.CLIENT);
        assertThat(journal.get("trace_id")).isEqualTo(cmd.traceId());
        assertThat(String.valueOf(journal.get("biz_date"))).isEqualTo("2027-01-01");
        assertThat(journal.get("recorded_at")).isNotNull();
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ?", result.journalNo())).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ? AND amount_fen > 0 AND sign = 1 AND currency = 'CNY'",
                result.journalNo())).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ? AND line_no = 1 AND account_id = ? AND side = 'DEBIT' AND amount_fen = ?",
                result.journalNo(), clearing.accountId(), 100_000L)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ? AND line_no = 2 AND account_id = ? AND side = 'CREDIT' AND amount_fen = ?",
                result.journalNo(), customer.accountId(), 100_000L)).isEqualTo(1);
        assertThat(auditCount(result.journalNo(), "JOURNAL_POSTED")).isEqualTo(1);

        // 余额方向：借 清算资金（资产借增）+100000；贷 企业存款（负债贷增）+100000
        BalanceResponse clearingBalance = accountService.getBalance(clearing.accountId());
        BalanceResponse customerBalance = accountService.getBalance(customer.accountId());
        assertThat(clearingBalance.bookFen()).isEqualTo(100_000L);
        assertThat(clearingBalance.frozenFen()).isZero();
        assertThat(clearingBalance.availableFen()).isEqualTo(100_000L);
        assertThat(customerBalance.bookFen()).isEqualTo(100_000L);
        assertThat(customerBalance.frozenFen()).isZero();
        assertThat(customerBalance.availableFen()).isEqualTo(100_000L);
        assertThat(accountService.getAccount(clearing.accountId()).version()).isEqualTo(1L);
        assertThat(accountService.getAccount(customer.accountId()).version()).isEqualTo(1L);

        // 原样重放：返回同一凭证，replayed=true，余额与版本不变，不新增凭证/分录/入账审计
        InternalPostingResult replay = postingService.postInternal(cmd);
        assertThat(replay.journalNo()).isEqualTo(result.journalNo());
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.entries()).isEqualTo(result.entries());
        assertThat(bookFen(clearing.accountId())).isEqualTo(100_000L);
        assertThat(bookFen(customer.accountId())).isEqualTo(100_000L);
        assertThat(accountService.getAccount(clearing.accountId()).version()).isEqualTo(1L);
        assertThat(accountService.getAccount(customer.accountId()).version()).isEqualTo(1L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE client_id = ? AND journal_type = 'INTERNAL_FUNDING' AND biz_no = ?",
                TestFixtures.CLIENT, bizNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ?", result.journalNo())).isEqualTo(2);
        assertThat(auditCount(result.journalNo(), "JOURNAL_POSTED")).isEqualTo(1);
        assertThat(auditCount(result.journalNo(), "IDEMPOTENT_REPLAY")).isEqualTo(1);
        assertThat(auditCountByBiz("IDEMPOTENCY_CONFLICT", bizNo)).isZero();

        // 第二笔：借 企业存款 -30000，贷 清算资金 -30000（减少负债/资产）
        InternalPostingResult second = postingService.postInternal(TestFixtures.command(
                "BIZ-REPAY-" + TestFixtures.uid(), "INTERNAL_REPAYMENT",
                List.of(new InternalPostingLine(customer.accountId(), "DEBIT", 30_000L, "CNY"),
                        new InternalPostingLine(clearing.accountId(), "CREDIT", 30_000L, "CNY"))));
        assertThat(second.replayed()).isFalse();
        assertThat(bookFen(customer.accountId())).isEqualTo(70_000L);
        assertThat(bookFen(clearing.accountId())).isEqualTo(70_000L);
        assertThat(accountService.getAccount(customer.accountId()).version()).isEqualTo(2L);
        assertThat(accountService.getAccount(clearing.accountId()).version()).isEqualTo(2L);
    }

    @Test
    void unbalancedZeroNegativeAndOutOfRangeAmountsAreRejectedWithoutSideEffects() {
        AccountResponse clearing = TestFixtures.newInternalAccount(accountService, "1002");
        AccountResponse customer = TestFixtures.newCustomerAccount(customerService, accountService, "CORPORATE");
        List<String> rejectedBizNos = new ArrayList<>();

        // 借贷不平衡：借 100 分、贷 99 分
        String unbalanced = "BIZ-UNBAL-" + TestFixtures.uid();
        rejectedBizNos.add(unbalanced);
        expectError(TestFixtures.command(unbalanced, "INTERNAL_FUNDING",
                List.of(new InternalPostingLine(clearing.accountId(), "DEBIT", 100L, "CNY"),
                        new InternalPostingLine(customer.accountId(), "CREDIT", 99L, "CNY"))), 422, "JOURNAL_UNBALANCED");

        // 零金额
        String zero = "BIZ-ZERO-" + TestFixtures.uid();
        rejectedBizNos.add(zero);
        expectError(TestFixtures.command(zero, "INTERNAL_FUNDING",
                List.of(new InternalPostingLine(clearing.accountId(), "DEBIT", 0L, "CNY"),
                        new InternalPostingLine(customer.accountId(), "CREDIT", 0L, "CNY"))), 400, "AMOUNT_OUT_OF_RANGE");

        // 负金额
        String negative = "BIZ-NEG-" + TestFixtures.uid();
        rejectedBizNos.add(negative);
        expectError(TestFixtures.command(negative, "INTERNAL_FUNDING",
                List.of(new InternalPostingLine(clearing.accountId(), "DEBIT", -100L, "CNY"),
                        new InternalPostingLine(customer.accountId(), "CREDIT", 100L, "CNY"))), 400, "AMOUNT_OUT_OF_RANGE");

        // 超过单条分录上限
        String aboveMax = "BIZ-ABOVE-" + TestFixtures.uid();
        rejectedBizNos.add(aboveMax);
        long tooLarge = AmountLimits.MAX_AMOUNT_FEN + 1L;
        expectError(TestFixtures.command(aboveMax, "INTERNAL_FUNDING",
                List.of(new InternalPostingLine(clearing.accountId(), "DEBIT", tooLarge, "CNY"),
                        new InternalPostingLine(customer.accountId(), "CREDIT", tooLarge, "CNY"))), 400, "AMOUNT_OUT_OF_RANGE");

        // Long.MAX_VALUE 越界
        String longMax = "BIZ-LONGMAX-" + TestFixtures.uid();
        rejectedBizNos.add(longMax);
        expectError(TestFixtures.command(longMax, "INTERNAL_FUNDING",
                List.of(new InternalPostingLine(clearing.accountId(), "DEBIT", Long.MAX_VALUE, "CNY"),
                        new InternalPostingLine(customer.accountId(), "CREDIT", Long.MAX_VALUE, "CNY"))), 400, "AMOUNT_OUT_OF_RANGE");

        // 合计溢出：10 条借方 + 10 条贷方，每条 MAX_AMOUNT_FEN，单侧合计超过 Long.MAX_VALUE
        String overflow = "BIZ-OVERFLOW-" + TestFixtures.uid();
        rejectedBizNos.add(overflow);
        List<InternalPostingLine> manyLines = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            manyLines.add(new InternalPostingLine(clearing.accountId(), "DEBIT", AmountLimits.MAX_AMOUNT_FEN, "CNY"));
            manyLines.add(new InternalPostingLine(customer.accountId(), "CREDIT", AmountLimits.MAX_AMOUNT_FEN, "CNY"));
        }
        expectError(TestFixtures.command(overflow, "INTERNAL_FUNDING", manyLines), 400, "AMOUNT_OUT_OF_RANGE");

        // 只有一条分录
        String single = "BIZ-SINGLE-" + TestFixtures.uid();
        rejectedBizNos.add(single);
        expectError(TestFixtures.command(single, "INTERNAL_FUNDING",
                List.of(new InternalPostingLine(clearing.accountId(), "DEBIT", 100L, "CNY"))), 400, "INVALID_REQUEST");

        // 非法借贷方向
        String badSide = "BIZ-SIDE-" + TestFixtures.uid();
        rejectedBizNos.add(badSide);
        expectError(TestFixtures.command(badSide, "INTERNAL_FUNDING",
                List.of(new InternalPostingLine(clearing.accountId(), "DEBIT", 100L, "CNY"),
                        new InternalPostingLine(customer.accountId(), "BOTH", 100L, "CNY"))), 400, "INVALID_REQUEST");

        // 账户不存在（事务内回滚）
        String unknown = "BIZ-UNKNOWN-" + TestFixtures.uid();
        rejectedBizNos.add(unknown);
        expectError(TestFixtures.command(unknown, "INTERNAL_FUNDING",
                List.of(new InternalPostingLine("ACC-missing-" + TestFixtures.uid(), "DEBIT", 100L, "CNY"),
                        new InternalPostingLine(customer.accountId(), "CREDIT", 100L, "CNY"))), 404, "ACCOUNT_NOT_FOUND");

        // 所有被拒请求都不留账：余额、版本不变，无凭证、无分录、无幂等指令、无入账审计
        assertThat(bookFen(clearing.accountId())).isZero();
        assertThat(bookFen(customer.accountId())).isZero();
        assertThat(accountService.getAccount(clearing.accountId()).version()).isZero();
        assertThat(accountService.getAccount(customer.accountId()).version()).isZero();
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE account_id IN (?, ?)", clearing.accountId(), customer.accountId())).isZero();
        for (String bizNo : rejectedBizNos) {
            assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", bizNo)).as("journal for %s", bizNo).isZero();
            assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'INTERNAL_POST' AND biz_no = ?", bizNo))
                    .as("command for %s", bizNo).isZero();
            assertThat(auditCountByBiz("JOURNAL_POSTED", bizNo)).as("audit for %s", bizNo).isZero();
        }
    }

    @Test
    void insufficientFundsIsRejectedAndLeavesNoTrace() {
        AccountResponse clearing = TestFixtures.newInternalAccount(accountService, "1002");
        AccountResponse customer = TestFixtures.newCustomerAccount(customerService, accountService, "CORPORATE");

        // 客户账面为 0 时借记客户存款（减少负债）-> 余额不足，整笔回滚
        String insufficient = "BIZ-INSUFF-" + TestFixtures.uid();
        expectError(TestFixtures.command(insufficient, "INTERNAL_REPAYMENT",
                List.of(new InternalPostingLine(customer.accountId(), "DEBIT", 500L, "CNY"),
                        new InternalPostingLine(clearing.accountId(), "CREDIT", 500L, "CNY"))), 422, "INSUFFICIENT_FUNDS");
        assertThat(bookFen(customer.accountId())).isZero();
        assertThat(bookFen(clearing.accountId())).isZero();
        assertThat(accountService.getAccount(customer.accountId()).version()).isZero();
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", insufficient)).isZero();
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'INTERNAL_POST' AND biz_no = ?", insufficient)).isZero();
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE account_id IN (?, ?)", clearing.accountId(), customer.accountId())).isZero();

        // 入金 100 分
        postFunding(postingService, "BIZ-FUND-" + TestFixtures.uid(), clearing, customer, 100L);
        assertThat(bookFen(customer.accountId())).isEqualTo(100L);
        assertThat(bookFen(clearing.accountId())).isEqualTo(100L);

        // 超额 1 分被拒，余额不变
        String overdraft = "BIZ-OVERDRAFT-" + TestFixtures.uid();
        expectError(TestFixtures.command(overdraft, "INTERNAL_REPAYMENT",
                List.of(new InternalPostingLine(customer.accountId(), "DEBIT", 101L, "CNY"),
                        new InternalPostingLine(clearing.accountId(), "CREDIT", 101L, "CNY"))), 422, "INSUFFICIENT_FUNDS");
        assertThat(bookFen(customer.accountId())).isEqualTo(100L);
        assertThat(accountService.getAccount(customer.accountId()).version()).isEqualTo(1L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", overdraft)).isZero();

        // 恰好扣完可以成功
        postingService.postInternal(TestFixtures.command("BIZ-EXACT-" + TestFixtures.uid(), "INTERNAL_REPAYMENT",
                List.of(new InternalPostingLine(customer.accountId(), "DEBIT", 100L, "CNY"),
                        new InternalPostingLine(clearing.accountId(), "CREDIT", 100L, "CNY"))));
        assertThat(bookFen(customer.accountId())).isZero();
        assertThat(bookFen(clearing.accountId())).isZero();
        assertThat(accountService.getAccount(customer.accountId()).version()).isEqualTo(2L);
    }

    @Test
    void sameBizNoWithDifferentContentIsRejectedAndAuditedWhileSameContentReplays() {
        AccountResponse clearing = TestFixtures.newInternalAccount(accountService, "1002");
        AccountResponse customer = TestFixtures.newCustomerAccount(customerService, accountService, "CORPORATE");
        String bizNo = "BIZ-CONF-" + TestFixtures.uid();

        InternalPostingResult original = postFunding(postingService, bizNo, clearing, customer, 500L);
        assertThat(bookFen(clearing.accountId())).isEqualTo(500L);
        assertThat(bookFen(customer.accountId())).isEqualTo(500L);

        // 同一业务号、不同金额：409 幂等冲突，不改余额、不新增凭证/分录，写审计留痕
        InternalPostingCommand changed = TestFixtures.command(bizNo, "INTERNAL_FUNDING",
                List.of(new InternalPostingLine(clearing.accountId(), "DEBIT", 499L, "CNY"),
                        new InternalPostingLine(customer.accountId(), "CREDIT", 499L, "CNY")));
        LedgerException ex = expectError(changed, 409, "IDEMPOTENCY_CONFLICT");
        assertThat(ex.getBizNo()).isEqualTo(bizNo);
        assertThat(ex.isRetryable()).isFalse();

        assertThat(bookFen(clearing.accountId())).isEqualTo(500L);
        assertThat(bookFen(customer.accountId())).isEqualTo(500L);
        assertThat(accountService.getAccount(clearing.accountId()).version()).isEqualTo(1L);
        assertThat(accountService.getAccount(customer.accountId()).version()).isEqualTo(1L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE client_id = ? AND journal_type = 'INTERNAL_FUNDING' AND biz_no = ?",
                TestFixtures.CLIENT, bizNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ?", original.journalNo())).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT result_ref FROM ledger_command WHERE client_id = ? AND action = 'INTERNAL_POST' AND biz_no = ?",
                String.class, TestFixtures.CLIENT, bizNo)).isEqualTo(original.journalNo());
        assertThat(auditCount("LEDGER_COMMAND", "INTERNAL_POST:" + bizNo, "IDEMPOTENCY_CONFLICT")).isEqualTo(1);
        assertThat(auditCount(original.journalNo(), "JOURNAL_POSTED")).isEqualTo(1);

        // 原内容（金额 500）重放：返回原凭证
        InternalPostingResult replay = postingService.postInternal(TestFixtures.funding(bizNo, clearing, customer, 500L));
        assertThat(replay.journalNo()).isEqualTo(original.journalNo());
        assertThat(replay.replayed()).isTrue();
        assertThat(bookFen(clearing.accountId())).isEqualTo(500L);
        assertThat(bookFen(customer.accountId())).isEqualTo(500L);
    }

    @Test
    void concurrentSameBizNoProducesExactlyOneJournalAndOneBalanceUpdate() throws Exception {
        AccountResponse clearing = TestFixtures.newInternalAccount(accountService, "1002");
        AccountResponse customer = TestFixtures.newCustomerAccount(customerService, accountService, "CORPORATE");
        String bizNo = "BIZ-CONC-" + TestFixtures.uid();
        InternalPostingCommand cmd = TestFixtures.funding(bizNo, clearing, customer, 500L);

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<InternalPostingResult>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    return postingService.postInternal(cmd);
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            String journalNo = null;
            int createdCount = 0;
            int replayCount = 0;
            for (Future<InternalPostingResult> future : futures) {
                InternalPostingResult result = future.get(30, TimeUnit.SECONDS);
                if (journalNo == null) {
                    journalNo = result.journalNo();
                }
                assertThat(result.journalNo()).isEqualTo(journalNo);
                if (result.replayed()) {
                    replayCount++;
                } else {
                    createdCount++;
                }
            }
            assertThat(createdCount).isEqualTo(1);
            assertThat(replayCount).isEqualTo(threads - 1);
            assertThat(bookFen(clearing.accountId())).isEqualTo(500L);
            assertThat(bookFen(customer.accountId())).isEqualTo(500L);
            assertThat(accountService.getAccount(clearing.accountId()).version()).isEqualTo(1L);
            assertThat(accountService.getAccount(customer.accountId()).version()).isEqualTo(1L);
            assertThat(count("SELECT COUNT(*) FROM journal WHERE client_id = ? AND journal_type = 'INTERNAL_FUNDING' AND biz_no = ?",
                    TestFixtures.CLIENT, bizNo)).isEqualTo(1);
            assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ?", journalNo)).isEqualTo(2);
            assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE client_id = ? AND action = 'INTERNAL_POST' AND biz_no = ?",
                    TestFixtures.CLIENT, bizNo)).isEqualTo(1);
            assertThat(auditCount(journalNo, "JOURNAL_POSTED")).isEqualTo(1);
            assertThat(auditCount(journalNo, "IDEMPOTENT_REPLAY")).isEqualTo(threads - 1);
        } finally {
            pool.shutdownNow();
        }
    }

    private LedgerException expectError(InternalPostingCommand cmd, int status, String code) {
        try {
            postingService.postInternal(cmd);
        } catch (LedgerException ex) {
            assertThat(ex.getStatus()).as("HTTP-status-like code for %s", ex.getCode()).isEqualTo(status);
            assertThat(ex.getCode()).as("business code for message %s", ex.getMessage()).isEqualTo(code);
            return ex;
        }
        throw new AssertionError("expected LedgerException status=" + status + " code=" + code);
    }

    private long bookFen(String accountId) {
        return accountService.getBalance(accountId).bookFen();
    }

    private int count(String sql, Object... args) {
        Integer value = jdbcTemplate.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private int auditCount(String journalNo, String action) {
        return count("SELECT COUNT(*) FROM audit_log WHERE entity_type = 'JOURNAL' AND entity_id = ? AND action = ?",
                journalNo, action);
    }

    private int auditCount(String entityType, String entityId, String action) {
        return count("SELECT COUNT(*) FROM audit_log WHERE entity_type = ? AND entity_id = ? AND action = ?",
                entityType, entityId, action);
    }

    private int auditCountByBiz(String action, String bizNo) {
        return count("SELECT COUNT(*) FROM audit_log WHERE action = ? AND biz_no = ?", action, bizNo);
    }
}
