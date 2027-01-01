package com.example.bank.ledger.posting;

import com.example.bank.ledger.domain.AmountLimits;
import com.example.bank.ledger.domain.EntrySide;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.repository.AccountMapper;
import com.example.bank.ledger.repository.JournalEntryMapper;
import com.example.bank.ledger.repository.JournalMapper;
import com.example.bank.ledger.repository.LedgerCommandMapper;
import com.example.bank.ledger.repository.entity.AccountEntity;
import com.example.bank.ledger.repository.entity.JournalEntity;
import com.example.bank.ledger.repository.entity.JournalEntryEntity;
import com.example.bank.ledger.repository.entity.LedgerCommandEntity;
import com.example.bank.ledger.service.AuditService;
import com.example.bank.ledger.support.Digests;
import com.example.bank.ledger.support.JdbcErrors;
import com.example.bank.ledger.support.RequestIds;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 内部复式记账内核（仅服务内调用，不经 HTTP 暴露）。
 *
 * <p>一次记账在一个本地事务内完成：幂等指令占位 → 按 account_id 升序锁定账户 → 校验币种/状态/余额
 * → 更新账面余额与版本 → 写凭证头、分录（line_no 递增）→ 回填幂等结果引用 → 写审计。
 * 任一步失败整个事务回滚，不留半张凭证。借贷平衡按币种汇总，金额恒正，合计用 Math.addExact 防溢出。</p>
 */
@Service
public class InternalPostingService {

    public static final String ACTION_INTERNAL_POST = "INTERNAL_POST";
    private static final String CURRENCY_CNY = "CNY";
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final int MAX_ATTEMPTS = 3;

    private final AccountMapper accountMapper;
    private final JournalMapper journalMapper;
    private final JournalEntryMapper journalEntryMapper;
    private final LedgerCommandMapper commandMapper;
    private final AuditService auditService;
    private final TransactionTemplate txTemplate;
    private final Clock clock;

    public InternalPostingService(AccountMapper accountMapper, JournalMapper journalMapper,
                                  JournalEntryMapper journalEntryMapper, LedgerCommandMapper commandMapper,
                                  AuditService auditService, PlatformTransactionManager transactionManager,
                                  Clock clock) {
        this.accountMapper = accountMapper;
        this.journalMapper = journalMapper;
        this.journalEntryMapper = journalEntryMapper;
        this.commandMapper = commandMapper;
        this.auditService = auditService;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public InternalPostingResult postInternal(InternalPostingCommand command) {
        if (command == null) {
            throw LedgerException.invalid("内部记账命令不能为空", null);
        }
        // A01-R1：入口只取一次不可变快照；校验、指纹、锁、余额、凭证、审计与重试都只使用这一份，
        // 不再读取调用方持有的可变集合。
        List<InternalPostingLine> lines = snapshotLines(command.lines());
        Validated validated = validate(command, lines);
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                return txTemplate.execute(status -> doPost(lines, validated));
            } catch (DataIntegrityViolationException e) {
                if (JdbcErrors.isLedgerCommandDuplicate(e)) {
                    InternalPostingResult replay = resolveReplayOrConflict(validated);
                    if (replay != null) {
                        return replay;
                    }
                } else {
                    // 余额/金额等完整性约束错误不是幂等竞争：不得重试，也不得误报 IDEMPOTENCY_CONFLICT/CONTENTION。
                    throw LedgerException.rejected("LEDGER_INTEGRITY_VIOLATION", "账务数据完整性约束拒绝，事务已回滚",
                            validated.bizNo());
                }
            }
        }
        throw new LedgerException(409, "IDEMPOTENCY_CONTENTION", "并发请求冲突，请用原业务号重试",
                validated.bizNo(), true);
    }

    /** 对调用方分录集合做一次不可变快照；null 保留给入口校验按业务拒绝处理。 */
    private List<InternalPostingLine> snapshotLines(List<InternalPostingLine> lines) {
        if (lines == null) {
            return null;
        }
        return Collections.unmodifiableList(new ArrayList<>(lines));
    }

    /**
     * 入口校验：任何字段问题都在开启事务前拒绝；借贷不平衡在事务前拒绝。
     */
    private Validated validate(InternalPostingCommand command, List<InternalPostingLine> lines) {
        String bizNo = RequestIds.requireBizNo(command.bizNo());
        String clientId = RequestIds.requireClientId(command.clientId(), bizNo);
        String traceId = RequestIds.requireTraceId(command.traceId());
        String journalType = RequestIds.requireJournalType(command.journalType(), bizNo);
        if (command.bizDate() == null) {
            throw LedgerException.invalid("bizDate 不能为空", bizNo);
        }
        if (lines == null || lines.size() < 2) {
            throw LedgerException.invalid("凭证至少需要两条分录", bizNo);
        }

        long debitTotal = 0L;
        long creditTotal = 0L;
        List<String> canonicalLines = new ArrayList<>(lines.size());
        for (InternalPostingLine line : lines) {
            if (line == null) {
                throw LedgerException.invalid("分录不能为空", bizNo);
            }
            String accountId = RequestIds.requireAccountId(line.accountId(), bizNo);
            EntrySide side = parseSide(line.side(), bizNo);
            if (line.amountFen() <= 0 || line.amountFen() > AmountLimits.MAX_AMOUNT_FEN) {
                throw LedgerException.amountOutOfRange(
                        "分录金额必须大于 0 且不超过 " + AmountLimits.MAX_AMOUNT_FEN + " 分", bizNo);
            }
            if (!CURRENCY_CNY.equals(line.currency())) {
                throw LedgerException.invalid("A01 内部记账仅支持 " + CURRENCY_CNY, bizNo);
            }
            try {
                if (side == EntrySide.DEBIT) {
                    debitTotal = Math.addExact(debitTotal, line.amountFen());
                } else {
                    creditTotal = Math.addExact(creditTotal, line.amountFen());
                }
            } catch (ArithmeticException e) {
                throw LedgerException.amountOutOfRange("借方或贷方金额合计越界", bizNo);
            }
            canonicalLines.add(accountId + ":" + side.name() + ":" + line.amountFen() + ":" + line.currency());
        }
        if (debitTotal != creditTotal || debitTotal == 0L) {
            throw LedgerException.rejected("JOURNAL_UNBALANCED",
                    "借贷不平衡：借方合计 " + debitTotal + " 分，贷方合计 " + creditTotal + " 分", bizNo);
        }
        Collections.sort(canonicalLines);
        String digest = Digests.sha256Hex(ACTION_INTERNAL_POST + "\n" + command.bizDate() + "\n"
                + journalType + "\n" + String.join(";", canonicalLines));
        return new Validated(clientId, bizNo, traceId, journalType, command.bizDate(), digest);
    }

    private EntrySide parseSide(String value, String bizNo) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("分录方向 side 不能为空", bizNo);
        }
        try {
            return EntrySide.valueOf(value);
        } catch (IllegalArgumentException e) {
            throw LedgerException.invalid("分录方向 side 仅支持 DEBIT 或 CREDIT", bizNo);
        }
    }

    private InternalPostingResult doPost(List<InternalPostingLine> lines, Validated v) {
        LocalDateTime now = nowUtc();
        commandMapper.insert(commandRow(v.clientId(), v.bizNo(), v.digest(), now));

        List<String> accountIds = lines.stream()
                .map(InternalPostingLine::accountId)
                .distinct()
                .sorted()
                .toList();
        List<AccountEntity> locked = accountMapper.lockByIds(accountIds);
        Map<String, AccountEntity> byId = new HashMap<>();
        for (AccountEntity account : locked) {
            byId.put(account.getAccountId(), account);
        }
        for (String accountId : accountIds) {
            if (!byId.containsKey(accountId)) {
                throw LedgerException.notFound("ACCOUNT_NOT_FOUND", "账户不存在: " + accountId);
            }
        }

        // 校验账户状态/币种并汇总每个账户的账面变动（同方向相加用 addExact 防溢出）
        Map<String, Long> deltas = new HashMap<>();
        Set<String> reducingAccounts = new HashSet<>();
        for (InternalPostingLine line : lines) {
            AccountEntity account = byId.get(line.accountId());
            if (!account.getCurrency().equals(line.currency())) {
                throw LedgerException.invalid("分录币种与账户币种不一致: " + account.getAccountId(), v.bizNo());
            }
            long delta = signedDelta(account.getNormalSide(), line.side(), line.amountFen());
            if (delta < 0L) {
                reducingAccounts.add(account.getAccountId());
            }
            try {
                deltas.merge(account.getAccountId(), delta, Math::addExact);
            } catch (ArithmeticException e) {
                throw LedgerException.rejected("BALANCE_OUT_OF_RANGE", "账户余额变动越界: " + account.getAccountId(), v.bizNo());
            }
        }

        // 按 account_id 升序更新余额；锁定读已保证没有并发写同一行
        for (String accountId : accountIds) {
            long delta = deltas.getOrDefault(accountId, 0L);
            AccountEntity account = byId.get(accountId);
            if (!STATUS_ACTIVE.equals(account.getStatus())) {
                // A02：止付（DEBIT_BLOCKED）仅允许不减少其余额的记账（如现金存入/收款）；
                // 其他非 ACTIVE 状态（BLOCKED/CLOSING/CLOSED）以及任何减少余额的分录一律拒绝。
                boolean allowed = "DEBIT_BLOCKED".equals(account.getStatus()) && !reducingAccounts.contains(accountId);
                if (!allowed) {
                    throw LedgerException.rejected("ACCOUNT_NOT_ACTIVE",
                            "账户状态不允许记账: " + accountId + " status=" + account.getStatus(), v.bizNo());
                }
            }
            if (delta == 0L) {
                continue;
            }
            long newBook;
            try {
                newBook = Math.addExact(account.getBookFen(), delta);
            } catch (ArithmeticException e) {
                throw LedgerException.rejected("BALANCE_OUT_OF_RANGE", "账户余额越界: " + accountId, v.bizNo());
            }
            if (newBook < 0L) {
                throw LedgerException.rejected("INSUFFICIENT_FUNDS", "账户可用余额不足: " + accountId, v.bizNo());
            }
            if (newBook < account.getFrozenFen()) {
                // 显式校验可用余额 = 账面 − 冻结：扣账不得侵占冻结金额（不依赖数据库 CHECK 兜底）。
                throw LedgerException.rejected("INSUFFICIENT_FUNDS",
                        "账户可用余额不足（不得侵占冻结金额）: " + accountId, v.bizNo());
            }
            int updated = accountMapper.updateBalance(accountId, newBook, account.getVersion(), now);
            if (updated != 1) {
                throw new IllegalStateException("账户余额乐观锁更新失败: " + accountId);
            }
        }

        String journalNo = "JRN-" + UUID.randomUUID();
        JournalEntity journal = new JournalEntity();
        journal.setJournalNo(journalNo);
        journal.setBizDate(v.bizDate());
        journal.setJournalType(v.journalType());
        journal.setBizNo(v.bizNo());
        journal.setClientId(v.clientId());
        journal.setTraceId(v.traceId());
        journal.setRecordedAt(now);
        journalMapper.insert(journal);

        List<PostedEntry> posted = new ArrayList<>(lines.size());
        int lineNo = 1;
        for (InternalPostingLine line : lines) {
            JournalEntryEntity entry = new JournalEntryEntity();
            entry.setJournalNo(journalNo);
            entry.setLineNo(lineNo);
            entry.setAccountId(line.accountId());
            entry.setSide(line.side());
            entry.setAmountFen(line.amountFen());
            entry.setSign(1);
            entry.setCurrency(line.currency());
            entry.setBizDate(v.bizDate());
            journalEntryMapper.insert(entry);
            posted.add(new PostedEntry(lineNo, line.accountId(), line.side(), line.amountFen(), 1, line.currency()));
            lineNo++;
        }

        commandMapper.updateResultRef(v.clientId(), ACTION_INTERNAL_POST, v.bizNo(), journalNo, now);
        auditService.record("JOURNAL", journalNo, "JOURNAL_POSTED", v.clientId(), v.traceId(), v.bizNo(),
                "type=" + v.journalType() + ";entries=" + lines.size());
        return new InternalPostingResult(journalNo, v.bizNo(), v.journalType(), v.bizDate(), v.traceId(),
                now.atOffset(ZoneOffset.UTC), false, posted);
    }

    /** 账面变动：分录方向与科目余额方向一致则增加，否则减少。 */
    private long signedDelta(String normalSide, String entrySide, long amountFen) {
        return normalSide.equals(entrySide) ? amountFen : -amountFen;
    }

    private InternalPostingResult resolveReplayOrConflict(Validated v) {
        LedgerCommandEntity command = commandMapper.find(v.clientId(), ACTION_INTERNAL_POST, v.bizNo());
        if (command == null) {
            return null;
        }
        if (!v.digest().equals(command.getRequestDigest())) {
            auditService.recordInNewTransaction("LEDGER_COMMAND", ACTION_INTERNAL_POST + ":" + v.bizNo(),
                    "IDEMPOTENCY_CONFLICT", v.clientId(), v.traceId(), v.bizNo(), "request digest mismatch");
            throw LedgerException.conflict("同一业务号 " + v.bizNo() + " 已受理不同内容的请求", v.bizNo());
        }
        if (command.getResultRef() == null) {
            return null;
        }
        JournalEntity journal = journalMapper.findByNo(command.getResultRef());
        if (journal == null) {
            throw new IllegalStateException("ledger_command result_ref 指向的凭证不存在: " + command.getResultRef());
        }
        List<PostedEntry> entries = journalEntryMapper.findByJournalNo(journal.getJournalNo()).stream()
                .map(e -> new PostedEntry(e.getLineNo(), e.getAccountId(), e.getSide(), e.getAmountFen(),
                        e.getSign(), e.getCurrency()))
                .toList();
        auditService.recordInNewTransaction("JOURNAL", journal.getJournalNo(), "IDEMPOTENT_REPLAY",
                v.clientId(), v.traceId(), v.bizNo(), null);
        return new InternalPostingResult(journal.getJournalNo(), journal.getBizNo(), journal.getJournalType(),
                journal.getBizDate(), journal.getTraceId(), journal.getRecordedAt().atOffset(ZoneOffset.UTC),
                true, entries);
    }

    private LedgerCommandEntity commandRow(String clientId, String bizNo, String digest, LocalDateTime now) {
        LedgerCommandEntity row = new LedgerCommandEntity();
        row.setClientId(clientId);
        row.setAction(ACTION_INTERNAL_POST);
        row.setBizNo(bizNo);
        row.setRequestDigest(digest);
        row.setResultRef(null);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        return row;
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
    }

    /** 校验后的规范化命令要素（含请求指纹）。 */
    private record Validated(String clientId, String bizNo, String traceId, String journalType,
                             LocalDate bizDate, String digest) {
    }
}
