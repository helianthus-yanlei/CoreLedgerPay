package com.example.bank.ledger;

import com.example.bank.ledger.api.dto.AccountResponse;
import com.example.bank.ledger.posting.InternalPostingService;
import com.example.bank.ledger.service.AccountService;
import com.example.bank.ledger.service.CustomerService;
import com.example.bank.ledger.support.TestFixtures;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static com.example.bank.ledger.support.TestFixtures.postFunding;

/**
 * 独立重放与历史表只追加权限：
 * 1) 用运行账号直接读 journal_entry，从零重放全部已提交分录，结果与 account.book_fen 快照逐账户相等；
 * 2) 运行账号对历史表（journal、journal_entry、audit_log、account_event）的 UPDATE / DELETE 被 MySQL 拒绝（错误码 1142）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
class LedgerReplayAndPermissionTest {

    @Autowired
    private CustomerService customerService;

    @Autowired
    private AccountService accountService;

    @Autowired
    private InternalPostingService postingService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void subjectsAreSeededWithExpectedSides() {
        List<Map<String, Object>> subjects = jdbcTemplate.queryForList(
                "SELECT subject_code, subject_name, category, normal_side, status FROM subject ORDER BY subject_code");
        assertThat(subjects).extracting(row -> row.get("subject_code").toString())
                .containsExactly("1001", "1002", "2001", "2002", "2101");
        Map<String, String> normalSides = new HashMap<>();
        for (Map<String, Object> row : subjects) {
            normalSides.put(row.get("subject_code").toString(), row.get("normal_side").toString());
            assertThat(row.get("status")).isEqualTo("ACTIVE");
        }
        assertThat(normalSides).containsEntry("1001", "DEBIT").containsEntry("1002", "DEBIT")
                .containsEntry("2001", "CREDIT").containsEntry("2002", "CREDIT").containsEntry("2101", "CREDIT");
    }

    @Test
    void independentReplayFromEntriesMatchesAccountSnapshots() {
        // 当前测试 JVM 连接的是运行账号（最小权限）
        String currentUser = jdbcTemplate.queryForObject("SELECT CURRENT_USER()", String.class);
        assertThat(currentUser).startsWith("bank_ledger_app@");

        AccountResponse clearing = TestFixtures.newInternalAccount(accountService, "1002");
        AccountResponse customer = TestFixtures.newCustomerAccount(customerService, accountService, "CORPORATE");

        // 入金 1000.00 元；再分两笔扣回 250.00 元与 50.00 元（借 企业存款、贷 清算资金）
        postFunding(postingService, "BIZ-REPLAY-F1-" + TestFixtures.uid(), clearing, customer, 100_000L);
        postingService.postInternal(TestFixtures.command("BIZ-REPLAY-R1-" + TestFixtures.uid(), "INTERNAL_REPAYMENT",
                List.of(new com.example.bank.ledger.posting.InternalPostingLine(customer.accountId(), "DEBIT", 25_000L, "CNY"),
                        new com.example.bank.ledger.posting.InternalPostingLine(clearing.accountId(), "CREDIT", 25_000L, "CNY"))));
        postingService.postInternal(TestFixtures.command("BIZ-REPLAY-R2-" + TestFixtures.uid(), "INTERNAL_REPAYMENT",
                List.of(new com.example.bank.ledger.posting.InternalPostingLine(customer.accountId(), "DEBIT", 5_000L, "CNY"),
                        new com.example.bank.ledger.posting.InternalPostingLine(clearing.accountId(), "CREDIT", 5_000L, "CNY"))));

        // 1) 账户快照（直接读表）：清算资金 70000 分，企业存款 70000 分
        Map<String, Long> snapshots = new HashMap<>();
        jdbcTemplate.query("SELECT account_id, book_fen FROM account", rs -> {
            snapshots.put(rs.getString("account_id"), rs.getLong("book_fen"));
        });
        assertThat(snapshots.get(clearing.accountId())).isEqualTo(70_000L);
        assertThat(snapshots.get(customer.accountId())).isEqualTo(70_000L);

        // 2) 按币种汇总全部已提交分录：借方合计 == 贷方合计，且金额为正
        Map<String, Long> debitByCurrency = new HashMap<>();
        Map<String, Long> creditByCurrency = new HashMap<>();
        jdbcTemplate.query("SELECT currency, side, SUM(amount_fen * sign) AS total FROM journal_entry GROUP BY currency, side",
                rs -> {
                    String currency = rs.getString("currency");
                    long total = rs.getLong("total");
                    if ("DEBIT".equals(rs.getString("side"))) {
                        debitByCurrency.put(currency, total);
                    } else if ("CREDIT".equals(rs.getString("side"))) {
                        creditByCurrency.put(currency, total);
                    } else {
                        throw new IllegalStateException("unexpected side in journal_entry: " + rs.getString("side"));
                    }
                });
        assertThat(debitByCurrency.keySet()).isEqualTo(creditByCurrency.keySet());
        assertThat(debitByCurrency).isNotEmpty();
        for (String currency : debitByCurrency.keySet()) {
            assertThat(debitByCurrency.get(currency)).as("debit total for %s", currency).isPositive();
            assertThat(debitByCurrency.get(currency)).as("debit == credit for %s", currency)
                    .isEqualTo(creditByCurrency.get(currency));
        }

        // 3) 独立重放：从零开始逐条应用全部分录（不调用记账服务），按账户科目余额方向计算
        Map<String, Long> replayed = new HashMap<>();
        jdbcTemplate.query("SELECT a.account_id, a.normal_side, e.side, e.amount_fen, e.sign "
                        + "FROM journal_entry e JOIN account a ON a.account_id = e.account_id "
                        + "ORDER BY e.journal_no, e.line_no",
                rs -> {
                    String accountId = rs.getString("account_id");
                    String normalSide = rs.getString("normal_side");
                    String entrySide = rs.getString("side");
                    long amount = rs.getLong("amount_fen");
                    int sign = rs.getInt("sign");
                    long delta = (normalSide.equals(entrySide) ? amount : -amount) * sign;
                    replayed.merge(accountId, delta, Math::addExact);
                });
        assertThat(replayed.keySet()).isSubsetOf(snapshots.keySet());
        for (Map.Entry<String, Long> snapshot : snapshots.entrySet()) {
            assertThat(replayed.getOrDefault(snapshot.getKey(), 0L))
                    .as("replayed book_fen for account %s", snapshot.getKey())
                    .isEqualTo(snapshot.getValue());
        }
        assertThat(replayed.get(clearing.accountId())).isEqualTo(70_000L);
        assertThat(replayed.get(customer.accountId())).isEqualTo(70_000L);

        // 4) 约束不变量：无负余额；每张凭证至少两条分录且借贷平衡（独立 SQL 复算全库）
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM account WHERE book_fen < 0 OR frozen_fen < 0 OR frozen_fen > book_fen", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM journal j WHERE (SELECT COUNT(*) FROM journal_entry e WHERE e.journal_no = j.journal_no) < 2",
                Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM (SELECT journal_no, currency, "
                        + "SUM(CASE WHEN side = 'DEBIT' THEN amount_fen * sign ELSE 0 END) AS debit_total, "
                        + "SUM(CASE WHEN side = 'CREDIT' THEN amount_fen * sign ELSE 0 END) AS credit_total "
                        + "FROM journal_entry GROUP BY journal_no, currency "
                        + "HAVING debit_total <> credit_total OR debit_total <= 0) unbalanced", Integer.class)).isZero();
    }

    @Test
    void historyTablesRejectUpdateAndDeleteForRuntimeAccount() {
        AccountResponse clearing = TestFixtures.newInternalAccount(accountService, "1002");
        AccountResponse customer = TestFixtures.newCustomerAccount(customerService, accountService, "CORPORATE");
        postFunding(postingService, "BIZ-PERM-" + TestFixtures.uid(), clearing, customer, 1_000L);

        String currentUser = jdbcTemplate.queryForObject("SELECT CURRENT_USER()", String.class);
        assertThat(currentUser).startsWith("bank_ledger_app@");

        String[] forbidden = {
                "UPDATE journal_entry SET amount_fen = amount_fen",
                "DELETE FROM journal_entry",
                "UPDATE journal SET trace_id = trace_id",
                "DELETE FROM journal",
                "UPDATE audit_log SET action = action",
                "DELETE FROM audit_log",
                "UPDATE account_event SET reason = reason",
                "DELETE FROM account_event"
        };
        for (String sql : forbidden) {
            assertThatThrownBy(() -> jdbcTemplate.update(sql))
                    .as("runtime account must be denied: %s", sql)
                    .isInstanceOf(DataAccessException.class)
                    .satisfies(ex -> {
                        Throwable cause = ((DataAccessException) ex).getMostSpecificCause();
                        assertThat(cause).isInstanceOf(SQLException.class);
                        // MySQL 8: ER_TABLEACCESS_DENIED_ERROR = 1142
                        assertThat(((SQLException) cause).getErrorCode()).as("MySQL error code for: %s", sql).isEqualTo(1142);
                    });
        }

        // 当前态表 account 允许运行账号更新（余额与版本），且历史分录未被修改
        int updated = jdbcTemplate.update("UPDATE account SET version = version WHERE account_id = ?", clearing.accountId());
        assertThat(updated).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM journal_entry WHERE account_id IN (?, ?)",
                Integer.class, clearing.accountId(), customer.accountId())).isEqualTo(2);
    }
}
