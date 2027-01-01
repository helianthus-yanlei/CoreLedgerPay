package com.example.bank.ledger.service;

import com.example.bank.ledger.api.dto.TransferDtos.TransferRequest;
import com.example.bank.ledger.api.dto.TransferDtos.TransferResponse;
import com.example.bank.ledger.domain.AmountLimits;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.posting.InternalPostingCommand;
import com.example.bank.ledger.posting.InternalPostingLine;
import com.example.bank.ledger.posting.InternalPostingResult;
import com.example.bank.ledger.posting.InternalPostingService;
import com.example.bank.ledger.repository.AccountMapper;
import com.example.bank.ledger.repository.JournalEntryMapper;
import com.example.bank.ledger.repository.JournalMapper;
import com.example.bank.ledger.repository.LedgerCommandMapper;
import com.example.bank.ledger.repository.TransferOrderMapper;
import com.example.bank.ledger.repository.entity.AccountEntity;
import com.example.bank.ledger.repository.entity.JournalEntity;
import com.example.bank.ledger.repository.entity.JournalEntryEntity;
import com.example.bank.ledger.repository.entity.LedgerCommandEntity;
import com.example.bank.ledger.support.Digests;
import com.example.bank.ledger.support.JdbcErrors;
import com.example.bank.ledger.support.RequestIds;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * A03/A03-R1 行内转账：借 付款方存款 / 贷 收款方存款，复用内部复式记账。
 *
 * <ul>
 *   <li>同一本地事务：调用方幂等指令占位 → <b>(付款账户, 转账业务号) 持久化业务占位</b> → 按 account_id 升序锁定双方账户 →
 *       业务校验 → 内部记账（余额、冻结/可用、复式凭证、分录、内部幂等指令、审计）→ 回填业务占位凭证号与指令结果 → 审计。
 *       任一步失败全量回滚（业务占位随事务一起回滚，失败/被拒不占用业务号）。</li>
 *   <li><b>A03-R1 P0-01 防重复扣款</b>：{@code transfer_order} 主键 {@code (payer_account_id, transfer_no)} 由 InnoDB 唯一键在
 *       本地事务内串行化，不依赖调用方自报的 X-Client-Id 请求头、不使用进程锁、不做“先查后写”的事后检查。更换请求头、
 *       金额、收款人或业务号大小写都无法让同一付款账户的同一业务号再次入账；不同付款账户可合法复用同一业务号
 *       （不是全局唯一）。升级前历史成功单由 V5 迁移从历史 TRANSFER 凭证回填占位覆盖。</li>
 *   <li>响应语义：原调用方同参重放返回原凭证（replayed=true）；原调用方异参 409 IDEMPOTENCY_CONFLICT；
 *       <b>其他调用方</b>使用同一付款账户 + 业务号一律 409 TRANSFER_NUMBER_CONFLICT，不返回、不泄露原凭证与
 *       占位持有者信息。调用方 + 动作 + 业务号的 ledger_command 键仍保留，用于查单/重放隔离。</li>
 *   <li>死锁/锁等待失败（PessimisticLockingFailureException）：仅对完整事务做有限重试（总尝试 MAX_TX_ATTEMPTS 次）；
 *       耗尽返回 409 TRANSFER_BUSY（retryable=true）。其他完整性错误不重试、不误报幂等冲突。</li>
 *   <li>结果不明（网络超时/内部异常）：客户端不得更换业务号，使用原 transferNo 与同一 X-Client-Id 调用
 *       GET /v1/transactions/{transferNo}?type=TRANSFER 查单，或以原请求安全重试。未预期的内部异常由
 *       TransferController 转为 500 TRANSFER_OUTCOME_UNKNOWN（安全错误体，无底层细节）。</li>
 * </ul>
 */
@Service
public class TransferService {

    public static final String ACTION_TRANSFER = "TRANSFER";
    public static final String JOURNAL_TYPE_TRANSFER = "TRANSFER";
    private static final String CURRENCY_CNY = "CNY";
    /** 首次尝试 + 最多 3 次死锁/锁等待重试。 */
    private static final int MAX_TX_ATTEMPTS = 4;

    private final AccountMapper accountMapper;
    private final JournalMapper journalMapper;
    private final JournalEntryMapper journalEntryMapper;
    private final LedgerCommandMapper commandMapper;
    private final TransferOrderMapper transferOrderMapper;
    private final InternalPostingService postingService;
    private final AuditService auditService;
    private final TransactionTemplate txTemplate;
    private final Clock clock;

    public TransferService(AccountMapper accountMapper, JournalMapper journalMapper,
                           JournalEntryMapper journalEntryMapper, LedgerCommandMapper commandMapper,
                           TransferOrderMapper transferOrderMapper, InternalPostingService postingService,
                           AuditService auditService, PlatformTransactionManager transactionManager, Clock clock) {
        this.accountMapper = accountMapper;
        this.journalMapper = journalMapper;
        this.journalEntryMapper = journalEntryMapper;
        this.commandMapper = commandMapper;
        this.transferOrderMapper = transferOrderMapper;
        this.postingService = postingService;
        this.auditService = auditService;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public TransferResponse transfer(TransferRequest req, String clientId, String traceId) {
        if (req == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String transferNo = RequestIds.requireBizNo(req.transferNo());
        String client = RequestIds.requireClientId(clientId, transferNo);
        String trace = RequestIds.requireTraceId(traceId);
        String payer = RequestIds.requireAccountId(req.payerAccountId(), transferNo);
        String payee = RequestIds.requireAccountId(req.payeeRef(), transferNo);
        if (req.amountFen() == null) {
            throw LedgerException.invalid("amountFen 不能为空", transferNo);
        }
        long amountFen = req.amountFen();
        if (amountFen <= 0L || amountFen > AmountLimits.MAX_AMOUNT_FEN) {
            throw LedgerException.amountOutOfRange(
                    "金额必须大于 0 且不超过 " + AmountLimits.MAX_AMOUNT_FEN + " 分", transferNo);
        }
        if (!CURRENCY_CNY.equals(req.currency())) {
            throw LedgerException.invalid("currency 仅支持 " + CURRENCY_CNY, transferNo);
        }
        if (payer.equalsIgnoreCase(payee)) {
            throw LedgerException.rejected("TRANSFER_SAME_ACCOUNT", "付款账户与收款账户不能相同", transferNo);
        }
        String digest = Digests.sha256Hex(ACTION_TRANSFER + "\n" + Digests.canonicalKey(transferNo) + "\n"
                + Digests.canonicalKey(payer) + "\n" + Digests.canonicalKey(payee) + "\n" + amountFen + "\n" + CURRENCY_CNY);

        for (int attempt = 1; attempt <= MAX_TX_ATTEMPTS; attempt++) {
            try {
                return txTemplate.execute(status -> doTransfer(transferNo, payer, payee, amountFen, client, trace, digest));
            } catch (PessimisticLockingFailureException e) {
                // 死锁/锁等待失败：整个事务已回滚，仅对完整事务做有限重试
                if (attempt >= MAX_TX_ATTEMPTS) {
                    throw new LedgerException(409, "TRANSFER_BUSY",
                            "并发锁冲突且有限重试耗尽，事务已完整回滚；请用原业务号查询结果或安全重试", transferNo, true);
                }
                sleepQuietly(15L * attempt);
            } catch (DataIntegrityViolationException e) {
                if (JdbcErrors.isLedgerCommandDuplicate(e)) {
                    // 同一调用方 + 业务号的幂等键竞争（事务已回滚）
                    TransferResponse replay = resolveReplay(client, transferNo, trace, digest);
                    if (replay != null) {
                        return replay;
                    }
                    continue;
                }
                if (JdbcErrors.isDuplicateOn(e, "transfer_order.PRIMARY")) {
                    // A03-R1：同一付款账户 + 业务号已被占用（可能是其他调用方或历史成功单），事务已完整回滚
                    TransferResponse resolved = resolveTransferOrderConflict(payer, transferNo, client, trace, digest);
                    if (resolved != null) {
                        return resolved;
                    }
                    continue;
                }
                throw LedgerException.rejected("LEDGER_INTEGRITY_VIOLATION", "转账数据完整性约束拒绝，事务已回滚", transferNo);
            }
        }
        throw new LedgerException(409, "TRANSFER_BUSY",
                "并发冲突重试耗尽，事务已完整回滚；请用原业务号查询结果或安全重试", transferNo, true);
    }

    private TransferResponse doTransfer(String transferNo, String payer, String payee, long amountFen,
                                        String clientId, String traceId, String digest) {
        LocalDateTime now = nowUtc();
        commandMapper.insert(commandRow(clientId, ACTION_TRANSFER, transferNo, digest, now));
        // 账户存在性预检（非锁定读）：使未知账户稳定返回 404，而不是在占位阶段被外键拒绝；
        // 真正的状态/余额/归属校验仍在下方按 account_id 升序的行锁内完成。transfer_order 不设外键，
        // 避免占位 INSERT 对付款账户加 S 锁后与后续 UPDATE 的 X 锁形成 S→X 死锁。
        if (accountMapper.findById(payer) == null) {
            throw LedgerException.notFound("ACCOUNT_NOT_FOUND", "付款账户不存在: " + payer);
        }
        if (accountMapper.findById(payee) == null) {
            throw LedgerException.notFound("ACCOUNT_NOT_FOUND", "收款账户不存在: " + payee);
        }
        // A03-R1 P0-01：本地事务内持久化占位（主键 payer_account_id + transfer_no，DB 排序规则大小写不敏感）。
        // 并发/跨调用方在此由 InnoDB 唯一键串行化；失败回滚自动释放；成功后同事务回填凭证号。
        transferOrderMapper.insert(payer, transferNo, null, clientId, digest, now, now);

        // 固定锁序：按 account_id 升序锁定双方账户（与 InternalPostingService 的锁序一致；同事务内可重入）
        List<String> lockIds = Stream.of(payer, payee).distinct().sorted().toList();
        List<AccountEntity> locked = accountMapper.lockByIds(lockIds);
        AccountEntity payerAccount = findAccount(locked, payer);
        AccountEntity payeeAccount = findAccount(locked, payee);
        if (payerAccount == null) {
            throw LedgerException.notFound("ACCOUNT_NOT_FOUND", "付款账户不存在: " + payer);
        }
        if (payeeAccount == null) {
            throw LedgerException.notFound("ACCOUNT_NOT_FOUND", "收款账户不存在: " + payee);
        }
        if (!"CUSTOMER".equals(payerAccount.getOwnerType()) || !"CUSTOMER".equals(payeeAccount.getOwnerType())) {
            throw LedgerException.rejected("TRANSFER_ACCOUNT_NOT_ALLOWED", "行内转账仅支持客户存款账户", transferNo);
        }
        if (payerAccount.getCustomerId() == null || payeeAccount.getCustomerId() == null
                || payerAccount.getCustomerId().equalsIgnoreCase(payeeAccount.getCustomerId())) {
            throw LedgerException.rejected("TRANSFER_SAME_CUSTOMER", "不支持同一客户账户之间的行内转账", transferNo);
        }
        if (!payerAccount.getCurrency().equals(payeeAccount.getCurrency()) || !CURRENCY_CNY.equals(payerAccount.getCurrency())) {
            throw LedgerException.rejected("CURRENCY_MISMATCH", "付款方与收款方账户币种不一致或不受支持", transferNo);
        }
        assertPayerMayPay(payerAccount, transferNo);
        assertPayeeMayReceive(payeeAccount, transferNo);

        LocalDate bizDate = LocalDate.now(clock);
        InternalPostingResult posted = postingService.postInternal(new InternalPostingCommand(
                clientId, transferNo, bizDate, JOURNAL_TYPE_TRANSFER, traceId,
                List.of(new InternalPostingLine(payerAccount.getAccountId(), "DEBIT", amountFen, CURRENCY_CNY),
                        new InternalPostingLine(payeeAccount.getAccountId(), "CREDIT", amountFen, CURRENCY_CNY))));

        int claimUpdated = transferOrderMapper.updateJournal(payer, transferNo, posted.journalNo(), now);
        if (claimUpdated != 1) {
            // 占位在本事务内应唯一可见且 journal_no 为空；异常数据不自动修账，整事务回滚
            throw new IllegalStateException("转账业务占位回填失败（不自动修账）: " + transferNo);
        }
        commandMapper.updateResultRef(clientId, ACTION_TRANSFER, transferNo, posted.journalNo(), now);
        auditService.record("TRANSFER", transferNo, "TRANSFER_POSTED", clientId, traceId, transferNo,
                "journalNo=" + posted.journalNo() + ";amountFen=" + amountFen + ";payer=" + payerAccount.getAccountId()
                        + ";payee=" + payeeAccount.getAccountId());
        return new TransferResponse(transferNo, "POSTED", posted.journalNo(), posted.bizDate(),
                payerAccount.getAccountId(), payeeAccount.getAccountId(), amountFen, CURRENCY_CNY, false, posted.recordedAt());
    }

    private AccountEntity findAccount(List<AccountEntity> accounts, String accountId) {
        for (AccountEntity account : accounts) {
            if (account.getAccountId().equalsIgnoreCase(accountId)) {
                return account;
            }
        }
        return null;
    }

    private void assertPayerMayPay(AccountEntity payer, String bizNo) {
        String status = payer.getStatus();
        if ("ACTIVE".equals(status)) {
            return;
        }
        if ("DEBIT_BLOCKED".equals(status) || "BLOCKED".equals(status)) {
            throw LedgerException.rejected("ACCOUNT_RESTRICTED", "付款账户受限（" + status + "），拒绝转出", bizNo);
        }
        if ("CLOSING".equals(status)) {
            throw LedgerException.rejected("ACCOUNT_CLOSING", "付款账户待销户，拒绝新业务", bizNo);
        }
        if ("CLOSED".equals(status)) {
            throw LedgerException.rejected("ACCOUNT_CLOSED", "付款账户已销户，拒绝动账", bizNo);
        }
        throw LedgerException.rejected("ACCOUNT_NOT_ALLOWED", "付款账户状态不允许转出: " + status, bizNo);
    }

    private void assertPayeeMayReceive(AccountEntity payee, String bizNo) {
        String status = payee.getStatus();
        if ("ACTIVE".equals(status) || "DEBIT_BLOCKED".equals(status)) {
            // 收款（贷增）允许：止付仅限制付款方转出，不拒绝收款
            return;
        }
        if ("BLOCKED".equals(status)) {
            throw LedgerException.rejected("ACCOUNT_BLOCKED", "收款账户全部限制，拒绝收款", bizNo);
        }
        if ("CLOSING".equals(status)) {
            throw LedgerException.rejected("ACCOUNT_CLOSING", "收款账户待销户，拒绝新业务", bizNo);
        }
        if ("CLOSED".equals(status)) {
            throw LedgerException.rejected("ACCOUNT_CLOSED", "收款账户已销户，拒绝动账", bizNo);
        }
        throw LedgerException.rejected("ACCOUNT_NOT_ALLOWED", "收款账户状态不允许收款: " + status, bizNo);
    }

    /**
     * 调用方幂等键冲突（ledger_command.PRIMARY，事务已回滚）：仅“原调用方 + 同业务号”进入这里。
     * 同参返回原凭证（replayed=true）；异参 409 IDEMPOTENCY_CONFLICT 并留痕。
     */
    private TransferResponse resolveReplay(String clientId, String transferNo, String traceId, String digest) {
        LedgerCommandEntity command = commandMapper.find(clientId, ACTION_TRANSFER, transferNo);
        if (command == null) {
            return null;
        }
        if (!digest.equals(command.getRequestDigest())) {
            auditService.recordInNewTransaction("LEDGER_COMMAND", ACTION_TRANSFER + ":" + transferNo,
                    "IDEMPOTENCY_CONFLICT", clientId, traceId, transferNo, "request digest mismatch");
            throw LedgerException.conflict("同一业务号 " + transferNo + " 已受理不同内容的请求", transferNo);
        }
        if (command.getResultRef() == null) {
            return null;
        }
        return replayFromJournal(command.getBizNo(), command.getResultRef(), clientId, traceId);
    }

    /**
     * A03-R1 业务占位冲突（transfer_order.PRIMARY，事务已完整回滚）：同一付款账户 + 业务号已被成功入账。
     * 仅占位持有调用方且指纹相同才允许重放原凭证；其他调用方一律 409 TRANSFER_NUMBER_CONFLICT（不返回/不泄露原凭证）。
     */
    private TransferResponse resolveTransferOrderConflict(String payer, String transferNo, String clientId,
                                                          String traceId, String digest) {
        Map<String, Object> claim = transferOrderMapper.findByPayerAndTransferNo(payer, transferNo);
        if (claim == null) {
            // 极小概率：占用事务不可见或已回滚，作为并发竞争信号由外层有限重试
            return null;
        }
        String ownerClient = (String) claim.get("clientId");
        String ownerDigest = (String) claim.get("requestDigest");
        if (ownerClient == null || !ownerClient.equalsIgnoreCase(clientId)) {
            auditService.recordInNewTransaction("TRANSFER", transferNo, "TRANSFER_NUMBER_CONFLICT", clientId, traceId,
                    transferNo, "payer business number already used; original voucher is not disclosed");
            throw new LedgerException(409, "TRANSFER_NUMBER_CONFLICT",
                    "该付款账户的转账业务号已被使用，不能重复入账；请使用原调用方与原业务号查询结果", transferNo, false);
        }
        if (!digest.equals(ownerDigest)) {
            auditService.recordInNewTransaction("LEDGER_COMMAND", ACTION_TRANSFER + ":" + transferNo,
                    "IDEMPOTENCY_CONFLICT", clientId, traceId, transferNo, "request digest mismatch");
            throw LedgerException.conflict("同一业务号 " + transferNo + " 已受理不同内容的请求", transferNo);
        }
        String journalNo = (String) claim.get("journalNo");
        if (journalNo == null || journalNo.isBlank()) {
            // 占位存在但凭证引用缺失：属于不一致数据，不自动修账，由 controller 转为安全的 500 结果未知
            throw new IllegalStateException("转账业务占位缺少凭证引用（不自动修账）: " + transferNo);
        }
        return replayFromJournal((String) claim.get("transferNo"), journalNo, clientId, traceId);
    }

    /** 读取原转账凭证与分录，构造重放结果并记录幂等重放审计。 */
    private TransferResponse replayFromJournal(String transferNoForResponse, String journalNo, String clientId, String traceId) {
        JournalEntity journal = journalMapper.findByNo(journalNo);
        if (journal == null || !JOURNAL_TYPE_TRANSFER.equals(journal.getJournalType())) {
            throw new IllegalStateException("转账结果凭证不存在: " + journalNo);
        }
        List<JournalEntryEntity> entries = journalEntryMapper.findByJournalNo(journalNo);
        JournalEntryEntity debit = null;
        JournalEntryEntity credit = null;
        for (JournalEntryEntity entry : entries) {
            if ("DEBIT".equals(entry.getSide()) && debit == null) {
                debit = entry;
            } else if ("CREDIT".equals(entry.getSide()) && credit == null) {
                credit = entry;
            }
        }
        if (debit == null || credit == null) {
            throw new IllegalStateException("转账凭证分录不完整: " + journalNo);
        }
        auditService.recordInNewTransaction("TRANSFER", transferNoForResponse, "IDEMPOTENT_REPLAY", clientId, traceId,
                transferNoForResponse, null);
        return new TransferResponse(transferNoForResponse, "POSTED", journalNo, journal.getBizDate(),
                debit.getAccountId(), credit.getAccountId(), debit.getAmountFen(), debit.getCurrency(), true,
                journal.getRecordedAt().atOffset(ZoneOffset.UTC));
    }

    private LedgerCommandEntity commandRow(String clientId, String action, String bizNo, String digest, LocalDateTime now) {
        LedgerCommandEntity row = new LedgerCommandEntity();
        row.setClientId(clientId);
        row.setAction(action);
        row.setBizNo(bizNo);
        row.setRequestDigest(digest);
        row.setResultRef(null);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        return row;
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LedgerException(409, "TRANSFER_BUSY", "并发重试被中断，事务已回滚；请用原业务号查询", null, true);
        }
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
    }
}
