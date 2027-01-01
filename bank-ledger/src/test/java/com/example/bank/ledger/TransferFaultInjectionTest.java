package com.example.bank.ledger;

import com.example.bank.ledger.api.dto.AccountResponse;
import com.example.bank.ledger.api.dto.TransferDtos.TransferRequest;
import com.example.bank.ledger.api.dto.TransferDtos.TransferResponse;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.posting.InternalPostingService;
import com.example.bank.ledger.repository.JournalEntryMapper;
import com.example.bank.ledger.repository.entity.JournalEntryEntity;
import com.example.bank.ledger.service.AccountService;
import com.example.bank.ledger.service.CustomerService;
import com.example.bank.ledger.service.TransferService;
import com.example.bank.ledger.support.TestFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.concurrent.atomic.AtomicInteger;

import static com.example.bank.ledger.support.TestFixtures.postFunding;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * A03 故障注入（仅测试用 Mapper spy，不改生产代码路径）：
 * ① 在扣方账户已更新、付款分录已写入之后、收款方（贷方）分录写入之前注入异常：余额、凭证、分录、幂等指令、
 *    审计全部回滚；同一业务号随后重试成功；再次重放返回原结果。
 * ② 模拟死锁（CannotAcquireLockException）：仅对完整事务做有限重试；重试成功只记一张凭证；重试耗尽返回
 *    TRANSFER_BUSY（retryable=true）且零副作用，随后以原业务号重试成功。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
class TransferFaultInjectionTest {

    private static final String CLIENT = "a03-fault-client";

    @Autowired
    private CustomerService customerService;

    @Autowired
    private AccountService accountService;

    @Autowired
    private InternalPostingService postingService;

    @Autowired
    private TransferService transferService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoSpyBean
    private JournalEntryMapper journalEntryMapper;

    @Autowired
    private SqlSessionTemplate sqlSessionTemplate;

    private JournalEntryMapper realEntryMapper;

    @BeforeEach
    void setUpRealMapper() {
        // @MockitoSpyBean 包装的是 Mapper 接口代理，无法通过 callRealMethod() 调用；真实写入经原始 Mapper 委托
        realEntryMapper = sqlSessionTemplate.getMapper(JournalEntryMapper.class);
    }

    @AfterEach
    void resetSpy() {
        Mockito.reset(journalEntryMapper);
    }

    @Test
    void failureAfterPayerUpdatedBeforePayeeEntryRollsBackEverythingAndRetryWithSameNumberSucceeds() {
        AccountResponse clearing = TestFixtures.newInternalAccount(accountService, "1002");
        AccountResponse payer = TestFixtures.newCustomerAccount(customerService, accountService, "CORPORATE");
        AccountResponse payee = TestFixtures.newCustomerAccount(customerService, accountService, "PERSONAL");
        postFunding(postingService, "BIZ-FAULT-FUND-" + TestFixtures.uid(), clearing, payer, 100000L);
        Mockito.clearInvocations(journalEntryMapper); // 资金准备写入的分录不计入转运维的调用次数断言
        assertThat(bookFen(payer.accountId())).isEqualTo(100000L);
        long payerVersion = version(payer.accountId());
        long payeeVersion = version(payee.accountId());

        String transferNo = "TRF-FAULT-" + TestFixtures.uid();
        TransferRequest request = new TransferRequest(transferNo, payer.accountId(), payee.accountId(), 30000L, "CNY");
        AtomicInteger insertCalls = new AtomicInteger();
        doAnswer(invocation -> {
            if (insertCalls.incrementAndGet() == 2) {
                // 第 1 条分录（借方：扣方账户）已写入并已更新双方余额；第 2 条（贷方：收款方）写入前注入故障
                throw new RuntimeException("injected failure after payer updated before payee entry written");
            }
            return realEntryMapper.insert(invocation.getArgument(0));
        }).when(journalEntryMapper).insert(any(JournalEntryEntity.class));

        Throwable thrown = null;
        try {
            transferService.transfer(request, CLIENT, "trace-" + TestFixtures.uid());
        } catch (RuntimeException ex) {
            thrown = ex;
        }
        assertThat(thrown).isNotNull();
        assertThat(thrown.getMessage()).contains("injected failure after payer updated before payee entry written");
        assertThat(insertCalls.get()).isEqualTo(2);

        // 完整回滚：双方余额、版本、凭证、分录、幂等指令、审计均无变化
        assertThat(bookFen(payer.accountId())).isEqualTo(100000L);
        assertThat(bookFen(payee.accountId())).isZero();
        assertThat(version(payer.accountId())).isEqualTo(payerVersion);
        assertThat(version(payee.accountId())).isEqualTo(payeeVersion);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", transferNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM journal_entry e JOIN account a ON a.account_id = e.account_id WHERE e.account_id IN (?, ?) AND e.journal_no NOT IN (SELECT journal_no FROM journal WHERE biz_no LIKE 'BIZ-FAULT-FUND-%')",
                payer.accountId(), payee.accountId())).isZero();
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TRANSFER' AND biz_no = ?", transferNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'INTERNAL_POST' AND biz_no = ?", transferNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE biz_no = ?", transferNo)).isZero();

        // 故障解除后同业务号同内容重试成功（第一次事务已完整回滚，不占用幂等键，不产生重放）
        Mockito.reset(journalEntryMapper);
        doAnswer(invocation -> realEntryMapper.insert(invocation.getArgument(0)))
                .when(journalEntryMapper).insert(any(JournalEntryEntity.class));
        TransferResponse retried = transferService.transfer(request, CLIENT, "trace-" + TestFixtures.uid());
        assertThat(retried.replayed()).isFalse();
        assertThat(retried.journalNo()).startsWith("JRN-");
        assertThat(retried.payerAccountId()).isEqualTo(payer.accountId());
        assertThat(retried.payeeAccountId()).isEqualTo(payee.accountId());
        assertThat(bookFen(payer.accountId())).isEqualTo(70000L);
        assertThat(bookFen(payee.accountId())).isEqualTo(30000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE journal_type = 'TRANSFER' AND biz_no = ?", transferNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ?", retried.journalNo())).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TRANSFER' AND biz_no = ? AND result_ref = ?", transferNo, retried.journalNo())).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'TRANSFER_POSTED' AND biz_no = ?", transferNo)).isEqualTo(1);

        // 结果不明时的查单/重放策略：客户端以原业务号（原调用方）重试或查单，不重复入账
        TransferResponse replay = transferService.transfer(request, CLIENT, "trace-" + TestFixtures.uid());
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.journalNo()).isEqualTo(retried.journalNo());
        assertThat(bookFen(payer.accountId())).isEqualTo(70000L);
        assertThat(bookFen(payee.accountId())).isEqualTo(30000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", transferNo)).isEqualTo(1);
    }

    @Test
    void deadlockIsRetriedFinitelyOnWholeTransactionAndExhaustionReturnsBusyWithoutSideEffects() {
        AccountResponse clearing = TestFixtures.newInternalAccount(accountService, "1002");
        AccountResponse payer = TestFixtures.newCustomerAccount(customerService, accountService, "CORPORATE");
        AccountResponse payee = TestFixtures.newCustomerAccount(customerService, accountService, "PERSONAL");
        postFunding(postingService, "BIZ-DL-FUND-" + TestFixtures.uid(), clearing, payer, 50000L);
        Mockito.clearInvocations(journalEntryMapper); // 资金准备写入的 2 条分录不计入转账重试次数断言

        // ① 前两次整事务尝试在写分录时模拟死锁，第三次成功：只记一张凭证，余额只变一次
        String okNo = "TRF-DL-OK-" + TestFixtures.uid();
        TransferRequest okRequest = new TransferRequest(okNo, payer.accountId(), payee.accountId(), 20000L, "CNY");
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            if (calls.incrementAndGet() <= 2) {
                throw new CannotAcquireLockException("Deadlock found when trying to get lock; try restarting transaction");
            }
            return realEntryMapper.insert(invocation.getArgument(0));
        }).when(journalEntryMapper).insert(any(JournalEntryEntity.class));

        TransferResponse ok = transferService.transfer(okRequest, CLIENT, "trace-" + TestFixtures.uid());
        assertThat(ok.replayed()).isFalse();
        assertThat(calls.get()).isEqualTo(4); // 失败尝试各 1 次写入 + 成功尝试 2 条分录
        verify(journalEntryMapper, times(4)).insert(any(JournalEntryEntity.class));
        assertThat(bookFen(payer.accountId())).isEqualTo(30000L);
        assertThat(bookFen(payee.accountId())).isEqualTo(20000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE journal_type = 'TRANSFER' AND biz_no = ?", okNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM journal_entry WHERE journal_no = ?", ok.journalNo())).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TRANSFER' AND biz_no = ?", okNo)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE action = 'TRANSFER_POSTED' AND biz_no = ?", okNo)).isEqualTo(1);

        // ② 持续死锁：总尝试 4 次（首次 + 3 次重试）后返回 TRANSFER_BUSY(retryable=true)，零副作用
        Mockito.reset(journalEntryMapper);
        String busyNo = "TRF-DL-BUSY-" + TestFixtures.uid();
        TransferRequest busyRequest = new TransferRequest(busyNo, payer.accountId(), payee.accountId(), 2000L, "CNY");
        doThrow(new CannotAcquireLockException("Deadlock found when trying to get lock; try restarting transaction"))
                .when(journalEntryMapper).insert(any(JournalEntryEntity.class));
        LedgerException busy = null;
        try {
            transferService.transfer(busyRequest, CLIENT, "trace-" + TestFixtures.uid());
        } catch (LedgerException ex) {
            busy = ex;
        }
        assertThat(busy).isNotNull();
        assertThat(busy.getStatus()).isEqualTo(409);
        assertThat(busy.getCode()).isEqualTo("TRANSFER_BUSY");
        assertThat(busy.isRetryable()).isTrue();
        verify(journalEntryMapper, times(4)).insert(any(JournalEntryEntity.class));
        assertThat(bookFen(payer.accountId())).isEqualTo(30000L);
        assertThat(bookFen(payee.accountId())).isEqualTo(20000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", busyNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TRANSFER' AND biz_no = ?", busyNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM audit_log WHERE biz_no = ?", busyNo)).isZero();

        // 故障解除后以原业务号重试成功（此前每次尝试均已完整回滚）
        Mockito.reset(journalEntryMapper);
        doAnswer(invocation -> realEntryMapper.insert(invocation.getArgument(0)))
                .when(journalEntryMapper).insert(any(JournalEntryEntity.class));
        TransferResponse recovered = transferService.transfer(busyRequest, CLIENT, "trace-" + TestFixtures.uid());
        assertThat(recovered.replayed()).isFalse();
        assertThat(bookFen(payer.accountId())).isEqualTo(28000L);
        assertThat(bookFen(payee.accountId())).isEqualTo(22000L);
        assertThat(count("SELECT COUNT(*) FROM journal WHERE journal_type = 'TRANSFER' AND biz_no = ?", busyNo)).isEqualTo(1);
    }

    private long bookFen(String accountId) {
        return accountService.getBalance(accountId).bookFen();
    }

    private long version(String accountId) {
        return accountService.getAccount(accountId).version();
    }

    private int count(String sql, Object... args) {
        Integer value = jdbcTemplate.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }
}
