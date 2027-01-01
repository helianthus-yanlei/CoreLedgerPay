package com.example.bank.ledger;

import com.example.bank.ledger.api.dto.AccountResponse;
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
import java.util.Iterator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A01-R1 P0 回归：InternalPostingService 入口必须只取一次不可变快照，校验、指纹、锁、余额、凭证、审计与重试
 * 全部只使用这一份；调用方持有的可变 List 在校验之后被修改（包括在后续 iterator() 调用时被替换）不得影响已提交结果。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
class PostingInputSnapshotTest {

    @Autowired
    private CustomerService customerService;

    @Autowired
    private AccountService accountService;

    @Autowired
    private InternalPostingService postingService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void creditReplacedOnThirdIteratorCallCannotCommitAnUnbalancedJournal() {
        AccountResponse clearing = TestFixtures.newInternalAccount(accountService, "1002");
        AccountResponse customer = TestFixtures.newCustomerAccount(customerService, accountService, "CORPORATE");
        String bizNo = "BIZ-SNAP-ITER-" + TestFixtures.uid();

        // 校验时的内容是 借 100 / 贷 100；第三次对原集合调用 iterator()（写入分录时）把贷方替换为 101。
        MutatingLines lines = new MutatingLines(3, 1,
                new InternalPostingLine(customer.accountId(), "CREDIT", 101L, "CNY"));
        lines.add(new InternalPostingLine(clearing.accountId(), "DEBIT", 100L, "CNY"));
        lines.add(new InternalPostingLine(customer.accountId(), "CREDIT", 100L, "CNY"));
        InternalPostingCommand command = new InternalPostingCommand(TestFixtures.CLIENT, bizNo, TestFixtures.BIZ_DATE,
                "INTERNAL_FUNDING", TestFixtures.trace(), lines);

        InternalPostingResult result = postingService.postInternal(command);

        assertThat(result.replayed()).isFalse();
        // 已提交凭证必须等于入口快照内容：借 100、贷 100
        assertThat(result.entries()).containsExactly(
                new PostedEntry(1, clearing.accountId(), "DEBIT", 100L, 1, "CNY"),
                new PostedEntry(2, customer.accountId(), "CREDIT", 100L, 1, "CNY"));

        // 独立 SQL 核对落库分录与凭证借贷平衡
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ?", result.journalNo())).isEqualTo(2);
        assertThat(sumForJournal(result.journalNo(), "DEBIT")).isEqualTo(100L);
        assertThat(sumForJournal(result.journalNo(), "CREDIT")).isEqualTo(100L);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ? AND amount_fen = 101", result.journalNo())).isZero();

        // 余额与版本按快照计算：两账户各 +100，版本各 1
        assertThat(accountService.getBalance(clearing.accountId()).bookFen()).isEqualTo(100L);
        assertThat(accountService.getBalance(customer.accountId()).bookFen()).isEqualTo(100L);
        assertThat(accountService.getAccount(clearing.accountId()).version()).isEqualTo(1L);
        assertThat(accountService.getAccount(customer.accountId()).version()).isEqualTo(1L);

        // 提交后逐笔独立重放：全库账户快照与分录重放一致；无失衡凭证、无少于两行的凭证
        assertThat(replayMismatchAccounts()).isZero();
        assertThat(unbalancedJournals()).isZero();
        assertThat(thinJournals()).isZero();
        assertThat(accountService.getAccount(clearing.accountId()).version())
                .isEqualTo(accountService.getAccount(customer.accountId()).version());
    }

    @Test
    void callerListMutationAfterCommitHasNoEffectOnPersistedStateOrReplay() {
        AccountResponse clearing = TestFixtures.newInternalAccount(accountService, "1002");
        AccountResponse customer = TestFixtures.newCustomerAccount(customerService, accountService, "CORPORATE");
        String bizNo = "BIZ-SNAP-AFTER-" + TestFixtures.uid();

        List<InternalPostingLine> callerLines = new ArrayList<>();
        callerLines.add(new InternalPostingLine(clearing.accountId(), "DEBIT", 500L, "CNY"));
        callerLines.add(new InternalPostingLine(customer.accountId(), "CREDIT", 500L, "CNY"));
        InternalPostingCommand command = new InternalPostingCommand(TestFixtures.CLIENT, bizNo, TestFixtures.BIZ_DATE,
                "INTERNAL_FUNDING", TestFixtures.trace(), callerLines);

        InternalPostingResult first = postingService.postInternal(command);
        assertThat(first.replayed()).isFalse();

        // 调用方在提交后修改自己持有的原列表：替换贷方金额并追加第三条分录
        callerLines.set(1, new InternalPostingLine(customer.accountId(), "CREDIT", 9_999L, "CNY"));
        callerLines.add(new InternalPostingLine(clearing.accountId(), "CREDIT", 1L, "CNY"));

        // 已提交状态不受影响
        assertThat(bookFen(clearing.accountId())).isEqualTo(500L);
        assertThat(bookFen(customer.accountId())).isEqualTo(500L);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ?", first.journalNo())).isEqualTo(2);
        assertThat(sumForJournal(first.journalNo(), "DEBIT")).isEqualTo(500L);
        assertThat(sumForJournal(first.journalNo(), "CREDIT")).isEqualTo(500L);
        assertThat(replayMismatchAccounts()).isZero();
        assertThat(unbalancedJournals()).isZero();

        // 同一命令对象重放仍按入口快照判定：返回原凭证，不因原集合后续变化而冲突或重复记账
        InternalPostingResult replay = postingService.postInternal(command);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.journalNo()).isEqualTo(first.journalNo());
        assertThat(replay.entries()).isEqualTo(first.entries());
        assertThat(bookFen(clearing.accountId())).isEqualTo(500L);
        assertThat(bookFen(customer.accountId())).isEqualTo(500L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE client_id = ? AND journal_type = 'INTERNAL_FUNDING' AND biz_no = ?",
                TestFixtures.CLIENT, bizNo)).isEqualTo(1);
    }

    @Test
    void nullCommandNullLinesAndNullLineRemainBusinessRejections() {
        expectError(null, "内部记账命令不能为空");

        String bizNo = "BIZ-SNAP-NULL-" + TestFixtures.uid();
        InternalPostingCommand nullLines = new InternalPostingCommand(TestFixtures.CLIENT, bizNo, TestFixtures.BIZ_DATE,
                "INTERNAL_FUNDING", TestFixtures.trace(), null);
        expectError(nullLines, "凭证至少需要两条分录");

        List<InternalPostingLine> withNullElement = new ArrayList<>();
        withNullElement.add(new InternalPostingLine("ACC-whatever", "DEBIT", 100L, "CNY"));
        withNullElement.add(null);
        String bizNo2 = "BIZ-SNAP-NULL2-" + TestFixtures.uid();
        InternalPostingCommand nullElement = new InternalPostingCommand(TestFixtures.CLIENT, bizNo2, TestFixtures.BIZ_DATE,
                "INTERNAL_FUNDING", TestFixtures.trace(), withNullElement);
        expectError(nullElement, "分录不能为空");

        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'INTERNAL_POST' AND biz_no IN (?, ?)",
                bizNo, bizNo2)).isZero();
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no IN (?, ?)", bizNo, bizNo2)).isZero();
    }

    private void expectError(InternalPostingCommand command, String messagePart) {
        try {
            postingService.postInternal(command);
        } catch (LedgerException ex) {
            assertThat(ex.getStatus()).isEqualTo(400);
            assertThat(ex.getCode()).isEqualTo("INVALID_REQUEST");
            assertThat(ex.getMessage()).contains(messagePart);
            return;
        }
        throw new AssertionError("expected LedgerException(400 INVALID_REQUEST) containing: " + messagePart);
    }

    private long bookFen(String accountId) {
        return accountService.getBalance(accountId).bookFen();
    }

    private long sumForJournal(String journalNo, String side) {
        Long value = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(CASE WHEN side = ? THEN amount_fen * sign ELSE 0 END), 0) FROM journal_entry WHERE journal_no = ?",
                Long.class, side, journalNo);
        return value == null ? 0L : value;
    }

    private int count(String sql, Object... args) {
        Integer value = jdbcTemplate.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    private int replayMismatchAccounts() {
        return count("SELECT COUNT(*) FROM (SELECT a.account_id FROM account a "
                + "LEFT JOIN journal_entry e ON e.account_id = a.account_id "
                + "GROUP BY a.account_id, a.book_fen, a.normal_side "
                + "HAVING a.book_fen <> COALESCE(SUM(CASE WHEN e.side = a.normal_side THEN e.amount_fen * e.sign "
                + "ELSE -e.amount_fen * e.sign END), 0)) t");
    }

    private int unbalancedJournals() {
        return count("SELECT COUNT(*) FROM (SELECT journal_no, currency, "
                + "SUM(CASE WHEN side = 'DEBIT' THEN amount_fen * sign ELSE 0 END) AS d, "
                + "SUM(CASE WHEN side = 'CREDIT' THEN amount_fen * sign ELSE 0 END) AS c "
                + "FROM journal_entry GROUP BY journal_no, currency HAVING d <> c OR d <= 0) t");
    }

    private int thinJournals() {
        return count("SELECT COUNT(*) FROM journal j WHERE (SELECT COUNT(*) FROM journal_entry e "
                + "WHERE e.journal_no = j.journal_no) < 2");
    }

    /**
     * 调用方可能持有的可变 List：在指定的第 N 次 iterator() 调用时把指定下标替换为另一条分录，
     * 模拟“校验之后、落账之前输入被其他代码修改”。
     */
    private static final class MutatingLines extends ArrayList<InternalPostingLine> {

        private final int mutateOnIteratorCall;
        private final int index;
        private final InternalPostingLine replacement;
        private int iteratorCalls;

        private MutatingLines(int mutateOnIteratorCall, int index, InternalPostingLine replacement) {
            this.mutateOnIteratorCall = mutateOnIteratorCall;
            this.index = index;
            this.replacement = replacement;
        }

        @Override
        public Iterator<InternalPostingLine> iterator() {
            iteratorCalls++;
            if (iteratorCalls == mutateOnIteratorCall) {
                set(index, replacement);
            }
            return super.iterator();
        }
    }
}
