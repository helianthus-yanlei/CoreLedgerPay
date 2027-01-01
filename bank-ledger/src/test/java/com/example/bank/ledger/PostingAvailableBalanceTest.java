package com.example.bank.ledger;

import com.example.bank.ledger.api.dto.AccountResponse;
import com.example.bank.ledger.api.dto.BalanceResponse;
import com.example.bank.ledger.api.dto.HoldDtos.CreateHoldRequest;
import com.example.bank.ledger.api.dto.HoldDtos.HoldResponse;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.posting.InternalPostingCommand;
import com.example.bank.ledger.posting.InternalPostingLine;
import com.example.bank.ledger.posting.InternalPostingService;
import com.example.bank.ledger.service.AccountService;
import com.example.bank.ledger.service.CustomerService;
import com.example.bank.ledger.service.HoldService;
import com.example.bank.ledger.support.TestFixtures;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static com.example.bank.ledger.support.TestFixtures.postFunding;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A02 前置修正：扣账必须显式校验可用余额（账面 − 冻结），不得侵占冻结金额；
 * 不得依赖数据库 CHECK 约束兜底，更不能把约束错误误判为幂等冲突。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
class PostingAvailableBalanceTest {

    @Autowired
    private CustomerService customerService;

    @Autowired
    private AccountService accountService;

    @Autowired
    private InternalPostingService postingService;

    @Autowired
    private HoldService holdService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void debitCannotInvadeFrozenAmountAndExactAvailableBalanceSucceeds() {
        AccountResponse clearing = TestFixtures.newInternalAccount(accountService, "1002");
        AccountResponse customer = TestFixtures.newCustomerAccount(customerService, accountService, "CORPORATE");

        // 客户存款 700 分
        postFunding(postingService, "BIZ-A02-FUND-" + TestFixtures.uid(), clearing, customer, 700L);
        // 通过 A02 人工冻结真实写入冻结态：账面 700、冻结 500、可用 200（保持 frozen_fen == 有效冻结明细合计）
        HoldResponse hold = holdService.createHold(new CreateHoldRequest("HLD-" + TestFixtures.uid(), customer.accountId(),
                500L, "CNY", "available balance test hold", "APR-" + TestFixtures.uid()),
                "a02-client", "trace-" + TestFixtures.uid());
        assertThat(hold.state()).isEqualTo("ACTIVE");

        BalanceResponse before = accountService.getBalance(customer.accountId());
        assertThat(before.bookFen()).isEqualTo(700L);
        assertThat(before.frozenFen()).isEqualTo(500L);
        assertThat(before.availableFen()).isEqualTo(200L);

        // 借记 201 分：账面余额仍 >= 0，但会侵占冻结（新账面 499 < 冻结 500），必须业务拒绝
        String bizNo = "BIZ-A02-INVADE-" + TestFixtures.uid();
        InternalPostingCommand invade = TestFixtures.command(bizNo, "INTERNAL_REPAYMENT",
                List.of(new InternalPostingLine(customer.accountId(), "DEBIT", 201L, "CNY"),
                        new InternalPostingLine(clearing.accountId(), "CREDIT", 201L, "CNY")));
        LedgerException error = null;
        try {
            postingService.postInternal(invade);
        } catch (LedgerException ex) {
            error = ex;
        }
        assertThat(error).as("debit that invades frozen funds must be rejected as a business error").isNotNull();
        assertThat(error.getStatus()).isEqualTo(422);
        assertThat(error.getCode()).isEqualTo("INSUFFICIENT_FUNDS");

        // 无副作用：余额/冻结/版本不变，无凭证、无分录、无幂等指令
        BalanceResponse afterReject = accountService.getBalance(customer.accountId());
        assertThat(afterReject.bookFen()).isEqualTo(700L);
        assertThat(afterReject.frozenFen()).isEqualTo(500L);
        assertThat(afterReject.availableFen()).isEqualTo(200L);
        assertThat(accountService.getBalance(clearing.accountId()).bookFen()).isEqualTo(700L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", bizNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM journal_entry e JOIN journal j ON j.journal_no = e.journal_no WHERE j.biz_no = ?",
                bizNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'INTERNAL_POST' AND biz_no = ?", bizNo)).isZero();

        // 借记恰好等于可用余额 200：成功，新账面 500 == 冻结 500，可用 0
        postingService.postInternal(TestFixtures.command("BIZ-A02-EXACT-" + TestFixtures.uid(), "INTERNAL_REPAYMENT",
                List.of(new InternalPostingLine(customer.accountId(), "DEBIT", 200L, "CNY"),
                        new InternalPostingLine(clearing.accountId(), "CREDIT", 200L, "CNY"))));
        BalanceResponse afterExact = accountService.getBalance(customer.accountId());
        assertThat(afterExact.bookFen()).isEqualTo(500L);
        assertThat(afterExact.frozenFen()).isEqualTo(500L);
        assertThat(afterExact.availableFen()).isZero();
        assertThat(accountService.getBalance(clearing.accountId()).bookFen()).isEqualTo(500L);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbcTemplate.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }
}
