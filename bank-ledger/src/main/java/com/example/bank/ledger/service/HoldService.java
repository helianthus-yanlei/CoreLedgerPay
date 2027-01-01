package com.example.bank.ledger.service;

import com.example.bank.ledger.api.dto.HoldDtos.CreateHoldRequest;
import com.example.bank.ledger.api.dto.HoldDtos.HoldResponse;
import com.example.bank.ledger.api.dto.HoldDtos.ReleaseHoldRequest;
import com.example.bank.ledger.domain.AmountLimits;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.repository.AccountMapper;
import com.example.bank.ledger.repository.FundHoldMapper;
import com.example.bank.ledger.repository.HoldEventMapper;
import com.example.bank.ledger.repository.LedgerCommandMapper;
import com.example.bank.ledger.repository.entity.AccountEntity;
import com.example.bank.ledger.repository.entity.LedgerCommandEntity;
import com.example.bank.ledger.support.Digests;
import com.example.bank.ledger.support.JdbcErrors;
import com.example.bank.ledger.support.JdbcValues;
import com.example.bank.ledger.support.RequestIds;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * A02 人工冻结与解冻。冻结只限制可用额度（账面不变、不产生凭证），账户 frozen_fen 与有效冻结明细保持一致；
 * 解冻归还可用额度。冻结/解冻事件与审计只追加。锁顺序：hold（解冻时）→ account。
 */
@Service
public class HoldService {

    public static final String ACTION_HOLD_CREATE = "HOLD_CREATE";
    public static final String ACTION_HOLD_RELEASE = "HOLD_RELEASE";
    private static final String CURRENCY_CNY = "CNY";
    private static final String STATE_ACTIVE = "ACTIVE";
    private static final String STATE_RELEASED = "RELEASED";
    private static final int MAX_ATTEMPTS = 3;

    private final FundHoldMapper holdMapper;
    private final HoldEventMapper eventMapper;
    private final AccountMapper accountMapper;
    private final LedgerCommandMapper commandMapper;
    private final AuditService auditService;
    private final TransactionTemplate txTemplate;
    private final Clock clock;

    public HoldService(FundHoldMapper holdMapper, HoldEventMapper eventMapper, AccountMapper accountMapper,
                       LedgerCommandMapper commandMapper, AuditService auditService,
                       PlatformTransactionManager transactionManager, Clock clock) {
        this.holdMapper = holdMapper;
        this.eventMapper = eventMapper;
        this.accountMapper = accountMapper;
        this.commandMapper = commandMapper;
        this.auditService = auditService;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public HoldResponse createHold(CreateHoldRequest req, String clientId, String traceId) {
        if (req == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String holdNo = RequestIds.requireHoldNo(req.holdNo());
        String client = RequestIds.requireClientId(clientId, holdNo);
        String trace = RequestIds.requireTraceId(traceId);
        String accountId = RequestIds.requireAccountId(req.accountId(), holdNo);
        if (req.amountFen() == null) {
            throw LedgerException.invalid("amountFen 不能为空", holdNo);
        }
        long amountFen = req.amountFen();
        if (amountFen <= 0L || amountFen > AmountLimits.MAX_AMOUNT_FEN) {
            throw LedgerException.amountOutOfRange(
                    "金额必须大于 0 且不超过 " + AmountLimits.MAX_AMOUNT_FEN + " 分", holdNo);
        }
        if (!CURRENCY_CNY.equals(req.currency())) {
            throw LedgerException.invalid("currency 在 A02 仅支持 " + CURRENCY_CNY, holdNo);
        }
        String reason = RequestIds.requireField(req.reason(), 128, "reason", holdNo);
        String approvalRef = RequestIds.requireApprovalRef(req.approvalRef(), holdNo);
        String digest = Digests.sha256Hex(ACTION_HOLD_CREATE + "\n" + Digests.canonicalKey(holdNo) + "\n" + accountId + "\n" + amountFen
                + "\n" + CURRENCY_CNY + "\n" + reason + "\n" + approvalRef);
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                return txTemplate.execute(status -> doCreateHold(holdNo, accountId, amountFen, reason, approvalRef,
                        client, trace, digest));
            } catch (DataIntegrityViolationException e) {
                if (JdbcErrors.isLedgerCommandDuplicate(e)) {
                    HoldResponse replay = resolveReplay(client, ACTION_HOLD_CREATE, holdNo, trace, digest);
                    if (replay != null) {
                        return replay;
                    }
                    continue;
                }
                throw LedgerException.rejected("LEDGER_INTEGRITY_VIOLATION", "冻结数据完整性约束拒绝，事务已回滚", holdNo);
            }
        }
        throw new LedgerException(409, "IDEMPOTENCY_CONTENTION", "并发请求冲突，请用原业务号重试", holdNo, true);
    }

    private HoldResponse doCreateHold(String holdNo, String accountId, long amountFen, String reason,
                                      String approvalRef, String clientId, String traceId, String digest) {
        LocalDateTime now = nowUtc();
        commandMapper.insert(commandRow(clientId, ACTION_HOLD_CREATE, holdNo, digest, now));
        List<AccountEntity> locked = accountMapper.lockByIds(List.of(accountId));
        if (locked.isEmpty()) {
            throw LedgerException.notFound("ACCOUNT_NOT_FOUND", "账户不存在: " + accountId);
        }
        AccountEntity account = locked.get(0);
        if (!"CUSTOMER".equals(account.getOwnerType())) {
            throw LedgerException.rejected("HOLD_NOT_ALLOWED", "仅客户存款账户允许人工冻结", holdNo);
        }
        if (!"ACTIVE".equals(account.getStatus())) {
            // 止付/全部限制/待销户/已销户均拒绝新冻结
            throw LedgerException.rejected("HOLD_NOT_ALLOWED",
                    "账户状态不允许新冻结: " + account.getStatus(), holdNo);
        }
        long newFrozen;
        try {
            newFrozen = Math.addExact(account.getFrozenFen(), amountFen);
        } catch (ArithmeticException e) {
            throw LedgerException.rejected("BALANCE_OUT_OF_RANGE", "冻结余额越界: " + accountId, holdNo);
        }
        if (newFrozen > account.getBookFen()) {
            throw LedgerException.rejected("HOLD_EXCEEDS_BOOK",
                    "冻结超额：冻结 " + newFrozen + " 分超过账面 " + account.getBookFen() + " 分", holdNo);
        }
        holdMapper.insert(holdNo, accountId, amountFen, CURRENCY_CNY, "MANUAL", reason, approvalRef, STATE_ACTIVE, now, now);
        eventMapper.insert(holdNo, 1, "CREATED", null, STATE_ACTIVE, clientId, traceId, "manual hold created", now);
        int updated = accountMapper.updateFrozen(accountId, newFrozen, account.getVersion(), now);
        if (updated != 1) {
            throw new IllegalStateException("账户冻结余额乐观锁更新失败: " + accountId);
        }
        commandMapper.updateResultRef(clientId, ACTION_HOLD_CREATE, holdNo, holdNo, now);
        auditService.record("FUND_HOLD", holdNo, "HOLD_CREATED", clientId, traceId, holdNo,
                "account=" + accountId + ";amountFen=" + amountFen);
        return toResponse(holdMapper.findByHoldNo(holdNo), false);
    }

    public HoldResponse releaseHold(String holdNo, ReleaseHoldRequest req, String clientId, String traceId) {
        if (req == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String hold = RequestIds.requireHoldNo(holdNo);
        String requestNo = RequestIds.requireBizNo(req.requestNo());
        String client = RequestIds.requireClientId(clientId, requestNo);
        String trace = RequestIds.requireTraceId(traceId);
        String reason = RequestIds.requireField(req.reason(), 128, "reason", requestNo);
        String approvalRef = RequestIds.requireApprovalRef(req.approvalRef(), requestNo);
        String digest = Digests.sha256Hex(ACTION_HOLD_RELEASE + "\n" + Digests.canonicalKey(hold) + "\n" + reason + "\n" + approvalRef);
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                return txTemplate.execute(status -> doReleaseHold(hold, requestNo, reason, approvalRef,
                        client, trace, digest));
            } catch (DataIntegrityViolationException e) {
                if (JdbcErrors.isLedgerCommandDuplicate(e)) {
                    HoldResponse replay = resolveReplay(client, ACTION_HOLD_RELEASE, requestNo, trace, digest);
                    if (replay != null) {
                        return replay;
                    }
                    continue;
                }
                throw LedgerException.rejected("LEDGER_INTEGRITY_VIOLATION", "解冻数据完整性约束拒绝，事务已回滚", requestNo);
            }
        }
        throw new LedgerException(409, "IDEMPOTENCY_CONTENTION", "并发请求冲突，请用原业务号重试", requestNo, true);
    }

    private HoldResponse doReleaseHold(String holdNo, String requestNo, String reason, String approvalRef,
                                       String clientId, String traceId, String digest) {
        LocalDateTime now = nowUtc();
        commandMapper.insert(commandRow(clientId, ACTION_HOLD_RELEASE, requestNo, digest, now));
        Map<String, Object> hold = holdMapper.lockByHoldNo(holdNo);
        if (hold == null) {
            throw LedgerException.notFound("HOLD_NOT_FOUND", "冻结不存在: " + holdNo);
        }
        String state = (String) hold.get("state");
        if (STATE_RELEASED.equals(state)) {
            throw new LedgerException(409, "HOLD_ALREADY_RELEASED", "冻结已解冻，禁止重复解冻", requestNo, false);
        }
        if (!STATE_ACTIVE.equals(state)) {
            throw new LedgerException(409, "HOLD_NOT_ACTIVE", "冻结状态不允许解冻: " + state, requestNo, false);
        }
        String accountId = (String) hold.get("accountId");
        long amountFen = ((Number) hold.get("amountFen")).longValue();
        List<AccountEntity> locked = accountMapper.lockByIds(List.of(accountId));
        if (locked.isEmpty()) {
            throw new IllegalStateException("冻结关联账户不存在: " + accountId);
        }
        AccountEntity account = locked.get(0);
        String status = account.getStatus();
        if (!"ACTIVE".equals(status) && !"DEBIT_BLOCKED".equals(status)) {
            throw LedgerException.rejected("HOLD_NOT_ALLOWED", "账户状态不允许解冻: " + status, requestNo);
        }
        long newFrozen = account.getFrozenFen() - amountFen;
        if (newFrozen < 0L) {
            throw new IllegalStateException("账户冻结余额小于冻结金额: " + accountId + "/" + holdNo);
        }
        int updated = accountMapper.updateFrozen(accountId, newFrozen, account.getVersion(), now);
        if (updated != 1) {
            throw new IllegalStateException("账户冻结余额乐观锁更新失败: " + accountId);
        }
        long holdVersion = ((Number) hold.get("version")).longValue();
        int holdUpdated = holdMapper.updateState(holdNo, STATE_RELEASED, holdVersion, now);
        if (holdUpdated != 1) {
            throw new IllegalStateException("冻结状态乐观锁更新失败: " + holdNo);
        }
        int seq = eventMapper.nextSeq(holdNo);
        eventMapper.insert(holdNo, seq, "RELEASED", STATE_ACTIVE, STATE_RELEASED, clientId, traceId,
                "manual hold released: " + reason, now);
        commandMapper.updateResultRef(clientId, ACTION_HOLD_RELEASE, requestNo, holdNo, now);
        auditService.record("FUND_HOLD", holdNo, "HOLD_RELEASED", clientId, traceId, requestNo,
                "account=" + accountId + ";amountFen=" + amountFen + ";approvalRef=" + approvalRef);
        return toResponse(holdMapper.findByHoldNo(holdNo), false);
    }

    public HoldResponse getHold(String holdNo) {
        String hold = RequestIds.requireHoldNo(holdNo);
        Map<String, Object> row = holdMapper.findByHoldNo(hold);
        if (row == null) {
            throw LedgerException.notFound("HOLD_NOT_FOUND", "冻结不存在: " + hold);
        }
        return toResponse(row, false);
    }

    private HoldResponse resolveReplay(String clientId, String action, String bizNo, String traceId, String digest) {
        LedgerCommandEntity command = commandMapper.find(clientId, action, bizNo);
        if (command == null) {
            return null;
        }
        if (!digest.equals(command.getRequestDigest())) {
            auditService.recordInNewTransaction("LEDGER_COMMAND", action + ":" + bizNo,
                    "IDEMPOTENCY_CONFLICT", clientId, traceId, bizNo, "request digest mismatch");
            throw LedgerException.conflict("同一业务号 " + bizNo + " 已受理不同内容的请求", bizNo);
        }
        if (command.getResultRef() == null) {
            return null;
        }
        Map<String, Object> hold = holdMapper.findByHoldNo(command.getResultRef());
        if (hold == null) {
            throw new IllegalStateException("ledger_command result_ref 指向的冻结不存在: " + command.getResultRef());
        }
        auditService.recordInNewTransaction("FUND_HOLD", (String) hold.get("holdNo"), "IDEMPOTENT_REPLAY",
                clientId, traceId, bizNo, null);
        return toResponse(hold, true);
    }

    private HoldResponse toResponse(Map<String, Object> hold, boolean replayed) {
        return new HoldResponse(
                (String) hold.get("holdNo"),
                (String) hold.get("accountId"),
                ((Number) hold.get("amountFen")).longValue(),
                (String) hold.get("currency"),
                (String) hold.get("holdType"),
                (String) hold.get("state"),
                (String) hold.get("reason"),
                (String) hold.get("approvalRef"),
                replayed,
                JdbcValues.dateTime(hold.get("createdAt")).atOffset(ZoneOffset.UTC),
                JdbcValues.dateTime(hold.get("updatedAt")).atOffset(ZoneOffset.UTC));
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

    private LocalDateTime nowUtc() {
        return LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
    }
}
