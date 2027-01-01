package com.example.bank.ledger;

import com.example.bank.ledger.api.dto.AccountResponse;
import com.example.bank.ledger.posting.InternalPostingCommand;
import com.example.bank.ledger.posting.InternalPostingResult;
import com.example.bank.ledger.posting.InternalPostingService;
import com.example.bank.ledger.repository.JournalEntryMapper;
import com.example.bank.ledger.repository.JournalMapper;
import com.example.bank.ledger.repository.entity.JournalEntity;
import com.example.bank.ledger.repository.entity.JournalEntryEntity;
import com.example.bank.ledger.service.AccountService;
import com.example.bank.ledger.service.CustomerService;
import com.example.bank.ledger.support.TestFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

/**
 * 事务中途失败注入（对 MyBatis Mapper 做 spy，在账户余额已更新之后抛异常），验证整笔事务全量回滚：
 * 无半张凭证、无分录、无余额/版本变化、无幂等指令、无入账审计；回滚后允许用同一业务号重试成功。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
class PostingRollbackTest {

    @Autowired
    private CustomerService customerService;

    @Autowired
    private AccountService accountService;

    @Autowired
    private InternalPostingService postingService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoSpyBean
    private JournalMapper journalMapper;

    @MockitoSpyBean
    private JournalEntryMapper journalEntryMapper;

    @AfterEach
    void resetSpies() {
        Mockito.reset(journalMapper, journalEntryMapper);
    }

    @Test
    void failureAfterAccountUpdatesRollsBackBalancesJournalEntriesCommandAndAudit() {
        AccountResponse clearing = TestFixtures.newInternalAccount(accountService, "1002");
        AccountResponse customer = TestFixtures.newCustomerAccount(customerService, accountService, "CORPORATE");
        String bizNo = "BIZ-RB-JOURNAL-" + TestFixtures.uid();
        InternalPostingCommand cmd = TestFixtures.funding(bizNo, clearing, customer, 100_000L);

        // 此时账户余额更新语句已经执行，随后写凭证头失败
        doThrow(new RuntimeException("injected failure after account update")).when(journalMapper).insert(any(JournalEntity.class));

        assertThatThrownBy(() -> postingService.postInternal(cmd))
                .hasMessageContaining("injected failure after account update");

        assertThat(bookFen(clearing.accountId())).isZero();
        assertThat(bookFen(customer.accountId())).isZero();
        assertThat(accountService.getAccount(clearing.accountId()).version()).isZero();
        assertThat(accountService.getAccount(customer.accountId()).version()).isZero();
        assertThat(count("SELECT COUNT(*) FROM journal WHERE client_id = ? AND biz_no = ?", TestFixtures.CLIENT, bizNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE account_id IN (?, ?)", clearing.accountId(), customer.accountId())).isZero();
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE client_id = ? AND action = 'INTERNAL_POST' AND biz_no = ?",
                TestFixtures.CLIENT, bizNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'JOURNAL_POSTED' AND biz_no = ?", bizNo)).isZero();

        // 故障解除后，同一业务号、同一内容重试成功（第一次事务已完整回滚）
        Mockito.reset(journalMapper);
        InternalPostingResult retried = postingService.postInternal(cmd);
        assertThat(retried.replayed()).isFalse();
        assertThat(retried.journalNo()).startsWith("JRN-");
        assertThat(bookFen(clearing.accountId())).isEqualTo(100_000L);
        assertThat(bookFen(customer.accountId())).isEqualTo(100_000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE client_id = ? AND biz_no = ?", TestFixtures.CLIENT, bizNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ?", retried.journalNo())).isEqualTo(2);
    }

    @Test
    void failureWhileWritingSecondEntryRollsBackJournalAndBalances() {
        AccountResponse clearing = TestFixtures.newInternalAccount(accountService, "1002");
        AccountResponse customer = TestFixtures.newCustomerAccount(customerService, accountService, "CORPORATE");
        String bizNo = "BIZ-RB-ENTRY-" + TestFixtures.uid();
        InternalPostingCommand cmd = TestFixtures.funding(bizNo, clearing, customer, 100_000L);

        // 账户余额与凭证头均已写入，随后写分录失败
        doThrow(new RuntimeException("injected failure on entry insert"))
                .when(journalEntryMapper).insert(any(JournalEntryEntity.class));

        assertThatThrownBy(() -> postingService.postInternal(cmd))
                .hasMessageContaining("injected failure on entry insert");

        assertThat(bookFen(clearing.accountId())).isZero();
        assertThat(bookFen(customer.accountId())).isZero();
        assertThat(accountService.getAccount(clearing.accountId()).version()).isZero();
        assertThat(accountService.getAccount(customer.accountId()).version()).isZero();
        assertThat(count("SELECT COUNT(*) FROM journal WHERE client_id = ? AND biz_no = ?", TestFixtures.CLIENT, bizNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE account_id IN (?, ?)", clearing.accountId(), customer.accountId())).isZero();
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE client_id = ? AND action = 'INTERNAL_POST' AND biz_no = ?",
                TestFixtures.CLIENT, bizNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'JOURNAL_POSTED' AND biz_no = ?", bizNo)).isZero();
    }

    private long bookFen(String accountId) {
        return accountService.getBalance(accountId).bookFen();
    }

    private int count(String sql, Object... args) {
        Integer value = jdbcTemplate.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }
}
