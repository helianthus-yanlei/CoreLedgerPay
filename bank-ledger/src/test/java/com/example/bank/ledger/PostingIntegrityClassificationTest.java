package com.example.bank.ledger;

import com.example.bank.ledger.api.dto.AccountResponse;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.posting.InternalPostingCommand;
import com.example.bank.ledger.posting.InternalPostingService;
import com.example.bank.ledger.repository.JournalEntryMapper;
import com.example.bank.ledger.repository.entity.JournalEntryEntity;
import com.example.bank.ledger.service.AccountService;
import com.example.bank.ledger.service.CustomerService;
import com.example.bank.ledger.support.TestFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * A02 前置修正：只有 ledger_command 主键冲突（幂等键竞争）才允许走重放/冲突判定；
 * 其他数据完整性错误（如余额/金额 CHECK 约束）必须原样作为非幂等失败上报，且不得重复重试或误报
 * IDEMPOTENCY_CONFLICT / IDEMPOTENCY_CONTENTION。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
class PostingIntegrityClassificationTest {

    @Autowired
    private CustomerService customerService;

    @Autowired
    private AccountService accountService;

    @Autowired
    private InternalPostingService postingService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoSpyBean
    private JournalEntryMapper journalEntryMapper;

    @AfterEach
    void resetSpy() {
        Mockito.reset(journalEntryMapper);
    }

    @Test
    void nonIdempotencyIntegrityViolationIsNotRetriedAsIdempotencyConflict() {
        AccountResponse clearing = TestFixtures.newInternalAccount(accountService, "1002");
        AccountResponse customer = TestFixtures.newCustomerAccount(customerService, accountService, "CORPORATE");
        String bizNo = "BIZ-A02-INTEGRITY-" + TestFixtures.uid();
        InternalPostingCommand command = TestFixtures.funding(bizNo, clearing, customer, 100L);

        doThrow(new DataIntegrityViolationException("Check constraint 'ck_entry_amount' is violated"))
                .when(journalEntryMapper).insert(any(JournalEntryEntity.class));

        LedgerException error = null;
        try {
            postingService.postInternal(command);
        } catch (LedgerException ex) {
            error = ex;
        }
        assertThat(error).as("integrity violation must surface as a non-idempotency ledger error").isNotNull();
        assertThat(error.getCode()).isNotIn("IDEMPOTENCY_CONFLICT", "IDEMPOTENCY_CONTENTION");
        assertThat(error.getCode()).isEqualTo("LEDGER_INTEGRITY_VIOLATION");
        assertThat(error.getStatus()).isEqualTo(422);
        assertThat(error.isRetryable()).isFalse();

        // 不得按幂等竞争重试：分录写入只尝试了一次
        verify(journalEntryMapper, times(1)).insert(any(JournalEntryEntity.class));

        // 事务完整回滚
        assertThat(accountService.getBalance(clearing.accountId()).bookFen()).isZero();
        assertThat(accountService.getBalance(customer.accountId()).bookFen()).isZero();
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", bizNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'INTERNAL_POST' AND biz_no = ?", bizNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'JOURNAL_POSTED' AND biz_no = ?", bizNo)).isZero();
    }

    private int count(String sql, Object... args) {
        Integer value = jdbcTemplate.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }
}
