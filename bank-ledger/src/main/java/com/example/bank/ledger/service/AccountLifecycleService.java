package com.example.bank.ledger.service;

import com.example.bank.ledger.api.dto.LifecycleDtos.ClosureRequest;
import com.example.bank.ledger.api.dto.LifecycleDtos.ClosureResponse;
import com.example.bank.ledger.api.dto.LifecycleDtos.DependencyView;
import com.example.bank.ledger.api.dto.LifecycleDtos.RestrictionRequest;
import com.example.bank.ledger.api.dto.LifecycleDtos.RestrictionResponse;
import com.example.bank.ledger.closure.ClosureDependencyPolicy;
import com.example.bank.ledger.closure.ClosureDependencyResult;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.repository.AccountEventMapper;
import com.example.bank.ledger.repository.AccountMapper;
import com.example.bank.ledger.repository.CashSlipMapper;
import com.example.bank.ledger.repository.FundHoldMapper;
import com.example.bank.ledger.repository.LedgerCommandMapper;
import com.example.bank.ledger.repository.TillDiscrepancyMapper;
import com.example.bank.ledger.repository.entity.AccountEntity;
import com.example.bank.ledger.repository.entity.AccountEventEntity;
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
import java.util.stream.Collectors;

/**
 * A02 账户限制（止付/全部限制/解除）与销户。
 *
 * <p>销户两段式：事务一在锁内复查零余额、零冻结并关闭新业务入口（CLOSING）；随后在事务外调用在途依赖检查
 * （{@link ClosureDependencyPolicy}，默认未配置支付/差错检查器即 UNAVAILABLE）；只有全部 CLEAR 才在事务二
 * 再次锁定账户复查并置为 CLOSED。任何未决或不可查均保持 CLOSING（待销户/待核实），禁止默认放行。</p>
 */
@Service
public class AccountLifecycleService {

    public static final String ACTION_RESTRICTION = "ACCOUNT_RESTRICTION";
    public static final String ACTION_ACCOUNT_CLOSE = "ACCOUNT_CLOSE";
    private static final int MAX_ATTEMPTS = 3;

    private final AccountMapper accountMapper;
    private final AccountEventMapper accountEventMapper;
    private final LedgerCommandMapper commandMapper;
    private final FundHoldMapper holdMapper;
    private final CashSlipMapper cashSlipMapper;
    private final TillDiscrepancyMapper discrepancyMapper;
    private final ClosureDependencyPolicy dependencyPolicy;
    private final AuditService auditService;
    private final TransactionTemplate txTemplate;
    private final Clock clock;

    public AccountLifecycleService(AccountMapper accountMapper, AccountEventMapper accountEventMapper,
                                   LedgerCommandMapper commandMapper, FundHoldMapper holdMapper,
                                   CashSlipMapper cashSlipMapper, TillDiscrepancyMapper discrepancyMapper,
                                   ClosureDependencyPolicy dependencyPolicy, AuditService auditService,
                                   PlatformTransactionManager transactionManager, Clock clock) {
        this.accountMapper = accountMapper;
        this.accountEventMapper = accountEventMapper;
        this.commandMapper = commandMapper;
        this.holdMapper = holdMapper;
        this.cashSlipMapper = cashSlipMapper;
        this.discrepancyMapper = discrepancyMapper;
        this.dependencyPolicy = dependencyPolicy;
        this.auditService = auditService;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /** 账户限制/解除（个人与企业客户账户均适用）。action：DEBIT_BLOCK（止付）、BLOCK_ALL（全部限制）、RELEASE（解除）。 */
    public RestrictionResponse applyRestriction(String accountId, RestrictionRequest req, String clientId, String traceId) {
        if (req == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String requestNo = RequestIds.requireBizNo(req.requestNo());
        String accId = RequestIds.requireAccountId(accountId, requestNo);
        String client = RequestIds.requireClientId(clientId, requestNo);
        String trace = RequestIds.requireTraceId(traceId);
        String action = req.action();
        if (action == null || (!"DEBIT_BLOCK".equals(action) && !"BLOCK_ALL".equals(action) && !"RELEASE".equals(action))) {
            throw LedgerException.invalid("action 仅支持 DEBIT_BLOCK、BLOCK_ALL、RELEASE", requestNo);
        }
        String reason = RequestIds.requireField(req.reason(), 128, "reason", requestNo);
        String approvalNo = RequestIds.requireApprovalRef(req.approvalNo(), requestNo);
        String digest = Digests.sha256Hex(ACTION_RESTRICTION + "\n" + accId + "\n" + action + "\n" + reason + "\n" + approvalNo);
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                return txTemplate.execute(status -> doRestriction(accId, requestNo, action, reason, approvalNo,
                        client, trace, digest));
            } catch (DataIntegrityViolationException e) {
                if (JdbcErrors.isLedgerCommandDuplicate(e)) {
                    RestrictionResponse replay = resolveRestrictionReplay(client, requestNo, client, trace, digest,
                            accId, action, reason, approvalNo);
                    if (replay != null) {
                        return replay;
                    }
                    continue;
                }
                throw LedgerException.rejected("LEDGER_INTEGRITY_VIOLATION", "账户限制数据完整性约束拒绝，事务已回滚", requestNo);
            }
        }
        throw new LedgerException(409, "IDEMPOTENCY_CONTENTION", "并发请求冲突，请用原业务号重试", requestNo, true);
    }

    private RestrictionResponse doRestriction(String accountId, String requestNo, String action, String reason,
                                              String approvalNo, String clientId, String traceId, String digest) {
        LocalDateTime now = nowUtc();
        commandMapper.insert(commandRow(clientId, ACTION_RESTRICTION, requestNo, digest, now));
        List<AccountEntity> locked = accountMapper.lockByIds(List.of(accountId));
        if (locked.isEmpty()) {
            throw LedgerException.notFound("ACCOUNT_NOT_FOUND", "账户不存在: " + accountId);
        }
        AccountEntity account = locked.get(0);
        if (!"CUSTOMER".equals(account.getOwnerType())) {
            throw LedgerException.rejected("ACCOUNT_NOT_ALLOWED", "仅客户存款账户可设置限制", requestNo);
        }
        String current = account.getStatus();
        String next = nextStatus(current, action, requestNo);
        int updated = accountMapper.updateStatus(accountId, next, account.getVersion(), now);
        if (updated != 1) {
            throw new IllegalStateException("账户状态乐观锁更新失败: " + accountId);
        }
        AccountEventEntity event = new AccountEventEntity();
        event.setAccountId(accountId);
        event.setEventType(action);
        event.setBeforeStatus(current);
        event.setAfterStatus(next);
        event.setOperatorRef(clientId);
        event.setReason(reason);
        event.setOccurredAt(now);
        accountEventMapper.insert(event);
        long eventId = event.getEventId() == null ? 0L : event.getEventId();
        commandMapper.updateResultRef(clientId, ACTION_RESTRICTION, requestNo, String.valueOf(eventId), now);
        auditService.record("ACCOUNT", accountId, "ACCOUNT_RESTRICTED", clientId, traceId, requestNo,
                "action=" + action + ";eventId=" + eventId + ";before=" + current + ";after=" + next);
        return new RestrictionResponse(eventId, accountId, action, current, next, next, reason, approvalNo, false,
                now.atOffset(ZoneOffset.UTC));
    }

    private String nextStatus(String current, String action, String requestNo) {
        if ("DEBIT_BLOCK".equals(action)) {
            if ("ACTIVE".equals(current)) {
                return "DEBIT_BLOCKED";
            }
            throw new LedgerException(409, "ACCOUNT_STATE_CONFLICT", "当前状态 " + current + " 不允许止付", requestNo, false);
        }
        if ("BLOCK_ALL".equals(action)) {
            if ("ACTIVE".equals(current) || "DEBIT_BLOCKED".equals(current)) {
                return "BLOCKED";
            }
            throw new LedgerException(409, "ACCOUNT_STATE_CONFLICT", "当前状态 " + current + " 不允许全部限制", requestNo, false);
        }
        // RELEASE
        if ("DEBIT_BLOCKED".equals(current) || "BLOCKED".equals(current)) {
            return "ACTIVE";
        }
        throw new LedgerException(409, "ACCOUNT_STATE_CONFLICT", "当前状态 " + current + " 无需解除限制", requestNo, false);
    }

    private RestrictionResponse resolveRestrictionReplay(String clientId, String bizNo, String client, String traceId,
                                                         String digest, String accountId, String action, String reason,
                                                         String approvalNo) {
        LedgerCommandEntity command = commandMapper.find(client, ACTION_RESTRICTION, bizNo);
        if (command == null) {
            return null;
        }
        if (!digest.equals(command.getRequestDigest())) {
            auditService.recordInNewTransaction("LEDGER_COMMAND", ACTION_RESTRICTION + ":" + bizNo,
                    "IDEMPOTENCY_CONFLICT", client, traceId, bizNo, "request digest mismatch");
            throw LedgerException.conflict("同一业务号 " + bizNo + " 已受理不同内容的请求", bizNo);
        }
        if (command.getResultRef() == null) {
            return null;
        }
        long eventId;
        try {
            eventId = Long.parseLong(command.getResultRef());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("ledger_command result_ref 不是事件号: " + command.getResultRef());
        }
        Map<String, Object> event = accountEventMapper.findById(eventId);
        if (event == null) {
            throw new IllegalStateException("ledger_command result_ref 指向的账户事件不存在: " + eventId);
        }
        auditService.recordInNewTransaction("ACCOUNT", accountId, "IDEMPOTENT_REPLAY", client, traceId, bizNo, null);
        return new RestrictionResponse(
                ((Number) event.get("eventId")).longValue(),
                (String) event.get("accountId"),
                (String) event.get("eventType"),
                (String) event.get("beforeStatus"),
                (String) event.get("afterStatus"),
                (String) event.get("afterStatus"),
                reason,
                approvalNo,
                true,
                JdbcValues.dateTime(event.get("occurredAt")).atOffset(ZoneOffset.UTC));
    }

    /**
     * 销户申请：零余额/无冻结才可进入 CLOSING；依赖检查全部 CLEAR 才完成 CLOSED，否则保持 CLOSING 返回 202 语义。
     */
    public ClosureResponse requestClosure(String accountId, ClosureRequest req, String clientId, String traceId) {
        if (req == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String requestNo = RequestIds.requireBizNo(req.requestNo());
        String accId = RequestIds.requireAccountId(accountId, requestNo);
        String client = RequestIds.requireClientId(clientId, requestNo);
        String trace = RequestIds.requireTraceId(traceId);
        String approvalNo = RequestIds.requireApprovalRef(req.approvalNo(), requestNo);
        String digest = Digests.sha256Hex(ACTION_ACCOUNT_CLOSE + "\n" + accId + "\n" + approvalNo);

        boolean replay = false;
        LedgerCommandEntity existing = commandMapper.find(client, ACTION_ACCOUNT_CLOSE, requestNo);
        if (existing != null) {
            if (!digest.equals(existing.getRequestDigest())) {
                auditService.recordInNewTransaction("LEDGER_COMMAND", ACTION_ACCOUNT_CLOSE + ":" + requestNo,
                        "IDEMPOTENCY_CONFLICT", client, trace, requestNo, "request digest mismatch");
                throw LedgerException.conflict("同一业务号 " + requestNo + " 已受理不同内容的请求", requestNo);
            }
            replay = true;
        } else {
            try {
                txTemplate.executeWithoutResult(status -> doRequestClosure(accId, requestNo, client, trace, digest));
            } catch (DataIntegrityViolationException e) {
                if (JdbcErrors.isLedgerCommandDuplicate(e)) {
                    LedgerCommandEntity command = commandMapper.find(client, ACTION_ACCOUNT_CLOSE, requestNo);
                    if (command == null) {
                        throw LedgerException.rejected("LEDGER_INTEGRITY_VIOLATION", "销户数据完整性约束拒绝，事务已回滚", requestNo);
                    }
                    if (!digest.equals(command.getRequestDigest())) {
                        auditService.recordInNewTransaction("LEDGER_COMMAND", ACTION_ACCOUNT_CLOSE + ":" + requestNo,
                                "IDEMPOTENCY_CONFLICT", client, trace, requestNo, "request digest mismatch");
                        throw LedgerException.conflict("同一业务号 " + requestNo + " 已受理不同内容的请求", requestNo);
                    }
                    replay = true;
                } else {
                    throw LedgerException.rejected("LEDGER_INTEGRITY_VIOLATION", "销户数据完整性约束拒绝，事务已回滚", requestNo);
                }
            }
        }

        AccountEntity account = accountMapper.findById(accId);
        if (account == null) {
            throw LedgerException.notFound("ACCOUNT_NOT_FOUND", "账户不存在: " + accId);
        }
        if ("CLOSED".equals(account.getStatus())) {
            return new ClosureResponse(accId, requestNo, "CLOSED", "COMPLETED", true, account.getBookFen(),
                    account.getFrozenFen(), List.of(), "账户已销户（已完成）");
        }
        if (!"CLOSING".equals(account.getStatus())) {
            throw new IllegalStateException("销户申请后账户状态异常: " + account.getStatus());
        }

        // 事务外执行在途依赖检查（支付在途 / 清算差错；未接入或异常按 UNAVAILABLE 处理）
        List<ClosureDependencyResult> results = dependencyPolicy.checkAll(accId);
        boolean allClear = results.stream().allMatch(r -> r.state() == ClosureDependencyResult.State.CLEAR);
        List<DependencyView> views = results.stream()
                .map(r -> new DependencyView(r.name(), r.state().name(), r.detail()))
                .toList();
        if (!allClear) {
            boolean anyUnavailable = results.stream()
                    .anyMatch(r -> r.state() == ClosureDependencyResult.State.UNAVAILABLE);
            String closureStatus = anyUnavailable ? "PENDING_VERIFICATION" : "PENDING_DEPENDENCIES";
            String explanation = anyUnavailable
                    ? "存在不可查的销户依赖（支付在途/清算差错检查未接入或不可用），账户保持待销户（待核实），禁止默认放行"
                    : "存在未决依赖（在途指令或待处理差错），账户保持待销户";
            String summary = results.stream().map(r -> r.name() + "=" + r.state()).collect(Collectors.joining(";"));
            auditService.record("ACCOUNT", accId, "CLOSURE_PENDING", client, trace, requestNo,
                    "closureStatus=" + closureStatus + ";deps=" + summary);
            return new ClosureResponse(accId, requestNo, "CLOSING", closureStatus, replay, account.getBookFen(),
                    account.getFrozenFen(), views, explanation);
        }

        // 全部依赖 CLEAR：再次锁定账户复查并完成销户
        try {
            txTemplate.executeWithoutResult(status -> doCompleteClosure(accId, requestNo, client, trace));
        } catch (DataIntegrityViolationException e) {
            throw LedgerException.rejected("LEDGER_INTEGRITY_VIOLATION", "销户完成阶段数据完整性约束拒绝，事务已回滚", requestNo);
        }
        AccountEntity closed = accountMapper.findById(accId);
        return new ClosureResponse(accId, requestNo, closed.getStatus(), "COMPLETED", replay, closed.getBookFen(),
                closed.getFrozenFen(), views, "所有在途依赖检查通过，账户已销户");
    }

    private void doRequestClosure(String accountId, String requestNo, String clientId, String traceId, String digest) {
        LocalDateTime now = nowUtc();
        commandMapper.insert(commandRow(clientId, ACTION_ACCOUNT_CLOSE, requestNo, digest, now));
        List<AccountEntity> locked = accountMapper.lockByIds(List.of(accountId));
        if (locked.isEmpty()) {
            throw LedgerException.notFound("ACCOUNT_NOT_FOUND", "账户不存在: " + accountId);
        }
        AccountEntity account = locked.get(0);
        if (!"CUSTOMER".equals(account.getOwnerType())) {
            throw LedgerException.rejected("ACCOUNT_NOT_ALLOWED", "仅客户存款账户可销户", requestNo);
        }
        String current = account.getStatus();
        if ("CLOSED".equals(current)) {
            throw new LedgerException(409, "ACCOUNT_ALREADY_CLOSED", "账户已销户", requestNo, false);
        }
        if ("DEBIT_BLOCKED".equals(current) || "BLOCKED".equals(current)) {
            // A02-R1：账户受限（止付/全部限制）不得绕过解除限制直接销户，须先 RELEASE 回到 ACTIVE。
            throw new LedgerException(409, "ACCOUNT_STATE_CONFLICT",
                    "账户处于受限状态（" + current + "），须先解除限制后才能销户", requestNo, false);
        }
        if ("CLOSING".equals(current)) {
            // 已在待销户流程（例如此前依赖未决/不可查）：不重复写事件，回填指令后继续依赖检查
            commandMapper.updateResultRef(clientId, ACTION_ACCOUNT_CLOSE, requestNo, accountId, now);
            return;
        }
        // A02-R1：申请销户时在账户锁内锁定并核对本地未完结取款、交付不明及关联待处理差错
        assertNoLocalUnfinishedCashBusiness(accountId, requestNo);
        if (account.getFrozenFen() != 0L || holdMapper.countActiveByAccount(accountId) > 0) {
            throw LedgerException.rejected("ACCOUNT_HAS_FROZEN", "账户存在冻结金额或有效冻结，不能销户", requestNo);
        }
        if (account.getBookFen() != 0L) {
            throw LedgerException.rejected("ACCOUNT_NOT_EMPTY", "账户余额不为零，不能销户", requestNo);
        }
        int updated = accountMapper.updateStatus(accountId, "CLOSING", account.getVersion(), now);
        if (updated != 1) {
            throw new IllegalStateException("账户状态乐观锁更新失败: " + accountId);
        }
        AccountEventEntity event = new AccountEventEntity();
        event.setAccountId(accountId);
        event.setEventType("CLOSING_REQUESTED");
        event.setBeforeStatus(current);
        event.setAfterStatus("CLOSING");
        event.setOperatorRef(clientId);
        event.setReason("closure requested");
        event.setOccurredAt(now);
        accountEventMapper.insert(event);
        commandMapper.updateResultRef(clientId, ACTION_ACCOUNT_CLOSE, requestNo, accountId, now);
        auditService.record("ACCOUNT", accountId, "CLOSURE_REQUESTED", clientId, traceId, requestNo,
                "beforeStatus=" + current);
    }

    private void doCompleteClosure(String accountId, String requestNo, String clientId, String traceId) {
        LocalDateTime now = nowUtc();
        List<AccountEntity> locked = accountMapper.lockByIds(List.of(accountId));
        if (locked.isEmpty()) {
            throw LedgerException.notFound("ACCOUNT_NOT_FOUND", "账户不存在: " + accountId);
        }
        AccountEntity account = locked.get(0);
        if ("CLOSED".equals(account.getStatus())) {
            return; // 并发请求已完成销户
        }
        if (!"CLOSING".equals(account.getStatus())) {
            throw new IllegalStateException("账户不在待销户状态: " + account.getStatus());
        }
        // A02-R1：最终完成事务再次在锁内核对本地证据（外部依赖 CLEAR 不能替代本地核对）
        assertNoLocalUnfinishedCashBusiness(accountId, requestNo);
        if (account.getFrozenFen() != 0L || holdMapper.countActiveByAccount(accountId) > 0) {
            throw LedgerException.rejected("ACCOUNT_HAS_FROZEN", "账户存在冻结，不能销户", requestNo);
        }
        if (account.getBookFen() != 0L) {
            throw LedgerException.rejected("ACCOUNT_NOT_EMPTY", "账户余额不为零，不能销户", requestNo);
        }
        int updated = accountMapper.updateStatus(accountId, "CLOSED", account.getVersion(), now);
        if (updated != 1) {
            throw new IllegalStateException("账户状态乐观锁更新失败: " + accountId);
        }
        AccountEventEntity event = new AccountEventEntity();
        event.setAccountId(accountId);
        event.setEventType("CLOSED");
        event.setBeforeStatus("CLOSING");
        event.setAfterStatus("CLOSED");
        event.setOperatorRef(clientId);
        event.setReason("closure completed");
        event.setOccurredAt(now);
        accountEventMapper.insert(event);
        auditService.record("ACCOUNT", accountId, "CLOSURE_COMPLETED", clientId, traceId, requestNo,
                "dependencies=CLEAR");
    }

    /**
     * A02-R1：销户本地证据核对（调用方必须已持有账户锁）。锁定该账户全部现金单据与关联的待处理差错：
     * 存在未完成交付的 PENDING 取款 → 拒绝；存在交付不明 UNKNOWN 取款 → 拒绝；存在关联 PENDING 差错 → 拒绝。
     * 只有取款均已 DELIVERED（存款为 RECEIVED）、无关联待处理差错时才允许继续。
     */
    private void assertNoLocalUnfinishedCashBusiness(String accountId, String bizNo) {
        List<Map<String, Object>> slips = cashSlipMapper.lockByAccountId(accountId);
        boolean hasPendingWithdrawal = false;
        boolean hasUnknownDelivery = false;
        for (Map<String, Object> slip : slips) {
            if (!"WITHDRAWAL".equals(slip.get("slipType"))) {
                continue;
            }
            String deliveryState = (String) slip.get("deliveryState");
            if ("PENDING".equals(deliveryState)) {
                hasPendingWithdrawal = true;
            } else if ("UNKNOWN".equals(deliveryState)) {
                hasUnknownDelivery = true;
            }
        }
        if (hasPendingWithdrawal) {
            throw LedgerException.rejected("ACCOUNT_HAS_PENDING_WITHDRAWAL",
                    "账户存在未完成交付的现金支取单据，不能销户", bizNo);
        }
        if (hasUnknownDelivery) {
            throw LedgerException.rejected("ACCOUNT_HAS_UNKNOWN_DELIVERY",
                    "账户存在交付不明的现金支取单据，已转人工处理，不能销户", bizNo);
        }
        // 已持有该账户全部 cash_slip 行锁：交付不明差错只能由交付确认在锁住对应 cash_slip 后写入，
        // 因此此处的普通一致性读取即可看到已提交的关联待处理差错（只追加表不授予 UPDATE/LOCK 权限）。
        List<Map<String, Object>> pendingDiscrepancies = discrepancyMapper.findPendingByAccountId(accountId);
        if (!pendingDiscrepancies.isEmpty()) {
            throw LedgerException.rejected("ACCOUNT_HAS_PENDING_DISCREPANCY",
                    "账户存在与现金单据关联的待处理差错，不能销户", bizNo);
        }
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
