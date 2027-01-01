package com.example.bank.ledger;

import com.example.bank.ledger.api.dto.AccountResponse;
import com.example.bank.ledger.api.dto.CashDtos.CashSlipRequest;
import com.example.bank.ledger.api.dto.CashDtos.CashSlipResponse;
import com.example.bank.ledger.api.dto.CashDtos.DeliveryConfirmRequest;
import com.example.bank.ledger.api.dto.CustomerResponse;
import com.example.bank.ledger.api.dto.HoldDtos.CreateHoldRequest;
import com.example.bank.ledger.api.dto.HoldDtos.HoldResponse;
import com.example.bank.ledger.api.dto.HoldDtos.ReleaseHoldRequest;
import com.example.bank.ledger.api.dto.TellerDtos.CloseSessionRequest;
import com.example.bank.ledger.api.dto.TellerDtos.CloseSessionResponse;
import com.example.bank.ledger.api.dto.TellerDtos.CreateTillRequest;
import com.example.bank.ledger.api.dto.TellerDtos.OpenSessionRequest;
import com.example.bank.ledger.api.dto.TellerDtos.SessionResponse;
import com.example.bank.ledger.api.dto.TellerDtos.TillResponse;
import com.example.bank.ledger.service.AccountService;
import com.example.bank.ledger.service.CashService;
import com.example.bank.ledger.service.CustomerService;
import com.example.bank.ledger.service.HoldService;
import com.example.bank.ledger.service.TellerService;
import com.example.bank.ledger.service.command.OpenAccountCommand;
import com.example.bank.ledger.service.command.OpenCustomerCommand;
import com.example.bank.ledger.support.TestFixtures;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A02 独立 SQL 验收：A02 新增的只追加历史表对运行账号只允许 SELECT/INSERT；
 * 经过钱箱存取、交付确认（含交付不明）、人工冻结/解冻、关班盘点之后，以运行账号直读表独立重放全部已提交分录，
 * 账户账面快照与重放结果一致，冻结当前态等于有效冻结明细合计，凭证借贷平衡且每张至少两条分录。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
class A02AppendOnlyAndConsistencyTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TellerService tellerService;

    @Autowired
    private CashService cashService;

    @Autowired
    private HoldService holdService;

    @Autowired
    private CustomerService customerService;

    @Autowired
    private AccountService accountService;

    @Test
    void a02AppendOnlyTablesRejectUpdateAndDeleteForRuntimeAccount() {
        String currentUser = jdbcTemplate.queryForObject("SELECT CURRENT_USER()", String.class);
        assertThat(currentUser).startsWith("bank_ledger_app@");
        String[] forbidden = {
                "UPDATE hold_event SET detail = detail",
                "DELETE FROM hold_event",
                "UPDATE cash_delivery_event SET outcome = outcome",
                "DELETE FROM cash_delivery_event",
                "UPDATE till_count SET counted_fen = counted_fen",
                "DELETE FROM till_count",
                "UPDATE till_discrepancy SET detail = detail",
                "DELETE FROM till_discrepancy"
        };
        for (String sql : forbidden) {
            assertThatThrownBy(() -> jdbcTemplate.update(sql))
                    .as("runtime account must be denied: %s", sql)
                    .isInstanceOf(DataAccessException.class)
                    .satisfies(ex -> {
                        Throwable cause = ((DataAccessException) ex).getMostSpecificCause();
                        assertThat(cause).isInstanceOf(SQLException.class);
                        assertThat(((SQLException) cause).getErrorCode()).as("MySQL error code for: %s", sql).isEqualTo(1142);
                    });
        }
        // 当前态可变表仍允许运行账号更新（teller_till 有 UPDATE 权限；WHERE 1=0 不改变数据）
        assertThat(jdbcTemplate.update("UPDATE teller_till SET version = version WHERE 1 = 0")).isZero();
    }

    @Test
    void independentReplayAndFrozenInvariantHoldAfterA02Operations() {
        String u = TestFixtures.uid();
        String client = "a02-consistency";
        String trace = "trace-" + u;
        String teller = "TELLER-07";

        TillResponse till = tellerService.createTill(new CreateTillRequest(teller, "CNY", "REQ-T-" + u), client, trace);
        SessionResponse session = tellerService.openSession(till.tillId(),
                new OpenSessionRequest(teller, LocalDate.of(2027, 1, 1), "REQ-S-" + u), client, trace);
        CustomerResponse customer = customerService.openCustomer(new OpenCustomerCommand(
                client, "PERSONAL", "SIM-REF-" + u, "REQ-C-" + u, trace));
        AccountResponse account = accountService.openAccount(new OpenAccountCommand(
                client, customer.customerId(), "DEMAND_CNY", "CNY", "REQ-A-" + u, trace));

        String depositSlip = "SLIP-CD-" + u;
        String withdrawSlip1 = "SLIP-CW1-" + u;
        String withdrawSlip2 = "SLIP-CW2-" + u;
        CashSlipResponse deposited = cashService.deposit(new CashSlipRequest(
                depositSlip, account.accountId(), 100000L, session.sessionId(), "AUTH-R-" + u), client, trace);
        assertThat(deposited.deliveryState()).isEqualTo("RECEIVED");
        CashSlipResponse withdrawn1 = cashService.withdraw(new CashSlipRequest(
                withdrawSlip1, account.accountId(), 25000L, session.sessionId(), "AUTH-W1-" + u), client, trace);
        cashService.confirmDelivery(withdrawSlip1, new DeliveryConfirmRequest(
                "REQ-DL1-" + u, "DELIVERED", "CONF-" + u), client, trace);
        cashService.withdraw(new CashSlipRequest(
                withdrawSlip2, account.accountId(), 15000L, session.sessionId(), "AUTH-W2-" + u), client, trace);
        CashSlipResponse unknown = cashService.confirmDelivery(withdrawSlip2, new DeliveryConfirmRequest(
                "REQ-DL2-" + u, "UNKNOWN", "CONF-" + u + "x"), client, trace);
        assertThat(unknown.deliveryState()).isEqualTo("UNKNOWN");
        assertThat(unknown.manualReviewRequired()).isTrue();

        String holdNo = "HLD-" + u;
        HoldResponse held = holdService.createHold(new CreateHoldRequest(
                holdNo, account.accountId(), 20000L, "CNY", "consistency hold", "APR-" + u), client, trace);
        assertThat(held.state()).isEqualTo("ACTIVE");
        HoldResponse released = holdService.releaseHold(holdNo, new ReleaseHoldRequest(
                "REQ-HR-" + u, "consistency release", "APR-" + u + "r"), client, trace);
        assertThat(released.state()).isEqualTo("RELEASED");

        long expectedTillCash = 100000L - 25000L - 15000L; // 60000
        CloseSessionResponse closed = tellerService.closeSession(till.tillId(),
                new CloseSessionRequest(session.sessionId(), expectedTillCash, "REQ-CL-" + u), client, trace);
        assertThat(closed.differenceFen()).isZero();

        // 独立 SQL：① 从零重放全部 journal_entry 与每个 account.book_fen 快照一致
        assertThat(count("SELECT COUNT(*) FROM (SELECT a.account_id FROM account a "
                + "LEFT JOIN journal_entry e ON e.account_id = a.account_id "
                + "GROUP BY a.account_id, a.book_fen, a.normal_side HAVING a.book_fen <> COALESCE(SUM(CASE WHEN e.side = a.normal_side "
                + "THEN e.amount_fen * e.sign ELSE -e.amount_fen * e.sign END), 0)) t")).isZero();
        // ② 每张凭证每币种借贷平衡且至少两条分录
        assertThat(count("SELECT COUNT(*) FROM (SELECT journal_no, currency, "
                + "SUM(CASE WHEN side = 'DEBIT' THEN amount_fen * sign ELSE 0 END) d, "
                + "SUM(CASE WHEN side = 'CREDIT' THEN amount_fen * sign ELSE 0 END) c "
                + "FROM journal_entry GROUP BY journal_no, currency HAVING d <> c OR d <= 0) t")).isZero();
        assertThat(count("SELECT COUNT(*) FROM journal j WHERE (SELECT COUNT(*) FROM journal_entry e WHERE e.journal_no = j.journal_no) < 2")).isZero();
        // ③ 账户冻结当前态 == 有效冻结明细合计；无负余额；冻结不超过账面
        assertThat(count("SELECT COUNT(*) FROM account a WHERE a.frozen_fen <> "
                + "(SELECT COALESCE(SUM(h.amount_fen), 0) FROM fund_hold h WHERE h.account_id = a.account_id AND h.state = 'ACTIVE')")).isZero();
        assertThat(count("SELECT COUNT(*) FROM account WHERE book_fen < 0 OR frozen_fen < 0 OR frozen_fen > book_fen")).isZero();
        // ④ 全库借贷总额（分币种）相等
        List<Map<String, Object>> totals = jdbcTemplate.queryForList(
                "SELECT currency, SUM(CASE WHEN side = 'DEBIT' THEN amount_fen * sign ELSE 0 END) AS debit_total, "
                        + "SUM(CASE WHEN side = 'CREDIT' THEN amount_fen * sign ELSE 0 END) AS credit_total "
                        + "FROM journal_entry GROUP BY currency");
        assertThat(totals).isNotEmpty();
        for (Map<String, Object> row : totals) {
            assertThat(((Number) row.get("debit_total")).longValue())
                    .isEqualTo(((Number) row.get("credit_total")).longValue())
                    .isPositive();
        }
        // ⑤ 本用例的具体余额与单据状态
        assertThat(accountService.getBalance(account.accountId()).bookFen()).isEqualTo(60000L);
        assertThat(accountService.getBalance(account.accountId()).frozenFen()).isZero();
        assertThat(accountService.getBalance(account.accountId()).availableFen()).isEqualTo(60000L);
        assertThat(accountService.getBalance(till.cashAccountId()).bookFen()).isEqualTo(expectedTillCash);
        assertThat(count("SELECT COUNT(*) FROM cash_slip WHERE slip_no IN (?, ?, ?) AND status = 'POSTED'",
                depositSlip, withdrawSlip1, withdrawSlip2)).isEqualTo(3);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no IN (?, ?, ?) AND journal_type IN ('CASH_DEPOSIT', 'CASH_WITHDRAWAL')",
                depositSlip, withdrawSlip1, withdrawSlip2)).isEqualTo(3);
        assertThat(count("SELECT COUNT(*) FROM till_discrepancy WHERE kind = 'DELIVERY_UNKNOWN' AND status = 'PENDING' AND slip_no = ?",
                withdrawSlip2)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM till_discrepancy WHERE kind = 'COUNT_DIFF' AND session_id = ?", session.sessionId())).isZero();
        assertThat(count("SELECT COUNT(*) FROM hold_event WHERE hold_no = ?", holdNo)).isEqualTo(2);
        assertThat(withdrawn1.journalNo()).isNotBlank();
    }

    private int count(String sql, Object... args) {
        Integer value = jdbcTemplate.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }
}
