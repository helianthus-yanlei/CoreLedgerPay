package com.example.bank.ledger.service;

import com.example.bank.ledger.api.dto.CashDtos.CashSlipRequest;
import com.example.bank.ledger.api.dto.CashDtos.CashSlipResponse;
import com.example.bank.ledger.api.dto.CashDtos.DeliveryConfirmRequest;
import com.example.bank.ledger.domain.AmountLimits;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.posting.InternalPostingCommand;
import com.example.bank.ledger.posting.InternalPostingLine;
import com.example.bank.ledger.posting.InternalPostingResult;
import com.example.bank.ledger.posting.InternalPostingService;
import com.example.bank.ledger.repository.AccountMapper;
import com.example.bank.ledger.repository.CashDeliveryEventMapper;
import com.example.bank.ledger.repository.CashSlipMapper;
import com.example.bank.ledger.repository.LedgerCommandMapper;
import com.example.bank.ledger.repository.TellerTillMapper;
import com.example.bank.ledger.repository.TillDiscrepancyMapper;
import com.example.bank.ledger.repository.TillSessionMapper;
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
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * A02 柜面现金存取与交付确认。
 *
 * <p>存入：借 钱箱现金（1001）/ 贷 客户存款；支取：借 客户存款 / 贷 钱箱现金。资金变动复用
 * {@link InternalPostingService}，并与柜面单据、幂等指令、冻结/余额约束、审计在同一本地事务提交。
 * 锁顺序：till → session → account（升序）。止付账户允许存入、拒绝支取；全部限制/待销户/已销户拒绝。</p>
 */
@Service
public class CashService {

    public static final String ACTION_DEPOSIT = "CASH_DEPOSIT";
    public static final String ACTION_WITHDRAWAL = "CASH_WITHDRAWAL";
    public static final String ACTION_DELIVERY_CONFIRM = "CASH_DELIVERY_CONFIRM";

    private static final String SLIP_DEPOSIT = "DEPOSIT";
    private static final String SLIP_WITHDRAWAL = "WITHDRAWAL";
    private static final String CURRENCY_CNY = "CNY";
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String STATUS_OPEN = "OPEN";
    private static final int MAX_ATTEMPTS = 3;

    private final CashSlipMapper slipMapper;
    private final CashDeliveryEventMapper deliveryEventMapper;
    private final TillSessionMapper sessionMapper;
    private final TellerTillMapper tillMapper;
    private final AccountMapper accountMapper;
    private final LedgerCommandMapper commandMapper;
    private final TillDiscrepancyMapper discrepancyMapper;
    private final InternalPostingService postingService;
    private final AuditService auditService;
    private final TransactionTemplate txTemplate;
    private final Clock clock;

    public CashService(CashSlipMapper slipMapper, CashDeliveryEventMapper deliveryEventMapper,
                       TillSessionMapper sessionMapper, TellerTillMapper tillMapper, AccountMapper accountMapper,
                       LedgerCommandMapper commandMapper, TillDiscrepancyMapper discrepancyMapper,
                       InternalPostingService postingService, AuditService auditService,
                       PlatformTransactionManager transactionManager, Clock clock) {
        this.slipMapper = slipMapper;
        this.deliveryEventMapper = deliveryEventMapper;
        this.sessionMapper = sessionMapper;
        this.tillMapper = tillMapper;
        this.accountMapper = accountMapper;
        this.commandMapper = commandMapper;
        this.discrepancyMapper = discrepancyMapper;
        this.postingService = postingService;
        this.auditService = auditService;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public CashSlipResponse deposit(CashSlipRequest req, String clientId, String traceId) {
        return postCashSlip(req, clientId, traceId, ACTION_DEPOSIT, SLIP_DEPOSIT);
    }

    public CashSlipResponse withdraw(CashSlipRequest req, String clientId, String traceId) {
        return postCashSlip(req, clientId, traceId, ACTION_WITHDRAWAL, SLIP_WITHDRAWAL);
    }

    private CashSlipResponse postCashSlip(CashSlipRequest req, String clientId, String traceId,
                                          String action, String slipType) {
        if (req == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String slipNo = RequestIds.requireBizNo(req.slipNo());
        String client = RequestIds.requireClientId(clientId, slipNo);
        String trace = RequestIds.requireTraceId(traceId);
        String accountId = RequestIds.requireAccountId(req.accountId(), slipNo);
        String sessionId = RequestIds.requireSessionId(req.sessionId(), slipNo);
        String authorizationRef = RequestIds.requireAuthorizationRef(req.authorizationRef(), slipNo);
        if (req.amountFen() == null) {
            throw LedgerException.invalid("amountFen 不能为空", slipNo);
        }
        long amountFen = req.amountFen();
        if (amountFen <= 0L || amountFen > AmountLimits.MAX_AMOUNT_FEN) {
            throw LedgerException.amountOutOfRange(
                    "金额必须大于 0 且不超过 " + AmountLimits.MAX_AMOUNT_FEN + " 分", slipNo);
        }
        String digest = Digests.sha256Hex(action + "\n" + Digests.canonicalKey(slipNo) + "\n" + accountId + "\n" + amountFen + "\n"
                + CURRENCY_CNY + "\n" + sessionId + "\n" + authorizationRef);
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                return txTemplate.execute(status -> doPostCashSlip(slipType, action, slipNo, accountId, amountFen,
                        sessionId, authorizationRef, client, trace, digest));
            } catch (DataIntegrityViolationException e) {
                if (JdbcErrors.isLedgerCommandDuplicate(e)) {
                    CashSlipResponse replay = resolveSlipReplay(client, action, slipNo, trace, digest);
                    if (replay != null) {
                        return replay;
                    }
                    continue;
                }
                throw LedgerException.rejected("LEDGER_INTEGRITY_VIOLATION", "柜面现金单据完整性约束拒绝，事务已回滚", slipNo);
            }
        }
        throw new LedgerException(409, "IDEMPOTENCY_CONTENTION", "并发请求冲突，请用原业务号重试", slipNo, true);
    }

    private CashSlipResponse doPostCashSlip(String slipType, String action, String slipNo, String accountId,
                                            long amountFen, String sessionId, String authorizationRef,
                                            String clientId, String traceId, String digest) {
        LocalDateTime now = nowUtc();
        commandMapper.insert(commandRow(clientId, action, slipNo, digest, now));

        // 锁序：till → session → account(升序)。先非锁定读取班次以取得钱箱。
        Map<String, Object> sessionSnapshot = sessionMapper.findById(sessionId);
        if (sessionSnapshot == null) {
            throw LedgerException.notFound("SESSION_NOT_FOUND", "班次不存在: " + sessionId);
        }
        String tillId = (String) sessionSnapshot.get("tillId");
        Map<String, Object> till = tillMapper.lockById(tillId);
        if (till == null) {
            throw LedgerException.notFound("TILL_NOT_FOUND", "钱箱不存在: " + tillId);
        }
        if (!STATUS_ACTIVE.equals(till.get("status"))) {
            throw LedgerException.rejected("TILL_NOT_ACTIVE", "钱箱状态不允许办理现金业务: " + till.get("status"), slipNo);
        }
        Map<String, Object> session = sessionMapper.lockById(sessionId);
        if (session == null) {
            throw LedgerException.notFound("SESSION_NOT_FOUND", "班次不存在: " + sessionId);
        }
        if (!tillId.equals(session.get("tillId"))) {
            throw LedgerException.rejected("SESSION_TILL_MISMATCH", "班次不属于该钱箱", slipNo);
        }
        if (!STATUS_OPEN.equals(session.get("status"))) {
            throw LedgerException.rejected("SESSION_CLOSED", "班次已关闭，不能办理现金业务", slipNo);
        }
        if (!till.get("tellerRef").equals(session.get("tellerRef"))) {
            throw LedgerException.forbidden("TELLER_MISMATCH", "班次柜员与钱箱归属不一致", slipNo);
        }
        LocalDate bizDate = JdbcValues.date(session.get("bizDate"));
        String cashAccountId = (String) till.get("cashAccountId");

        List<String> accountIds = Stream.of(accountId, cashAccountId).distinct().sorted().toList();
        List<AccountEntity> lockedAccounts = accountMapper.lockByIds(accountIds);
        AccountEntity customerAccount = null;
        AccountEntity cashAccount = null;
        for (AccountEntity a : lockedAccounts) {
            if (a.getAccountId().equals(accountId)) {
                customerAccount = a;
            }
            if (a.getAccountId().equals(cashAccountId)) {
                cashAccount = a;
            }
        }
        if (customerAccount == null) {
            throw LedgerException.notFound("ACCOUNT_NOT_FOUND", "账户不存在: " + accountId);
        }
        if (cashAccount == null) {
            throw new IllegalStateException("钱箱现金账户不存在: " + cashAccountId);
        }
        if (!"CUSTOMER".equals(customerAccount.getOwnerType())) {
            throw LedgerException.rejected("ACCOUNT_NOT_ALLOWED", "现金存取仅适用于客户存款账户", slipNo);
        }
        String accountStatus = customerAccount.getStatus();
        if (SLIP_DEPOSIT.equals(slipType)) {
            // 存入/收款：ACTIVE 与 DEBIT_BLOCKED 允许；BLOCKED/CLOSING/CLOSED 拒绝。
            if ("BLOCKED".equals(accountStatus)) {
                throw LedgerException.rejected("ACCOUNT_BLOCKED", "账户全部限制，拒绝存入", slipNo);
            }
            if ("CLOSING".equals(accountStatus)) {
                throw LedgerException.rejected("ACCOUNT_CLOSING", "账户待销户，拒绝新业务", slipNo);
            }
            if ("CLOSED".equals(accountStatus)) {
                throw LedgerException.rejected("ACCOUNT_CLOSED", "账户已销户，拒绝动账", slipNo);
            }
            if (!STATUS_ACTIVE.equals(accountStatus) && !"DEBIT_BLOCKED".equals(accountStatus)) {
                throw LedgerException.rejected("ACCOUNT_NOT_ALLOWED", "账户状态不允许存入: " + accountStatus, slipNo);
            }
        } else {
            // 支取：仅 ACTIVE 允许；DEBIT_BLOCKED/BLOCKED 拒绝；CLOSING/CLOSED 拒绝。
            if ("DEBIT_BLOCKED".equals(accountStatus) || "BLOCKED".equals(accountStatus)) {
                throw LedgerException.rejected("ACCOUNT_RESTRICTED", "账户受限（" + accountStatus + "），拒绝支取", slipNo);
            }
            if ("CLOSING".equals(accountStatus)) {
                throw LedgerException.rejected("ACCOUNT_CLOSING", "账户待销户，拒绝新业务", slipNo);
            }
            if ("CLOSED".equals(accountStatus)) {
                throw LedgerException.rejected("ACCOUNT_CLOSED", "账户已销户，拒绝动账", slipNo);
            }
            if (!STATUS_ACTIVE.equals(accountStatus)) {
                throw LedgerException.rejected("ACCOUNT_NOT_ALLOWED", "账户状态不允许支取: " + accountStatus, slipNo);
            }
        }

        String journalType = SLIP_DEPOSIT.equals(slipType) ? ACTION_DEPOSIT : ACTION_WITHDRAWAL;
        List<InternalPostingLine> lines = new ArrayList<>(2);
        if (SLIP_DEPOSIT.equals(slipType)) {
            lines.add(new InternalPostingLine(cashAccountId, "DEBIT", amountFen, CURRENCY_CNY));
            lines.add(new InternalPostingLine(accountId, "CREDIT", amountFen, CURRENCY_CNY));
        } else {
            lines.add(new InternalPostingLine(accountId, "DEBIT", amountFen, CURRENCY_CNY));
            lines.add(new InternalPostingLine(cashAccountId, "CREDIT", amountFen, CURRENCY_CNY));
        }
        InternalPostingResult posted = postingService.postInternal(new InternalPostingCommand(
                clientId, slipNo, bizDate, journalType, traceId, lines));

        String deliveryState = SLIP_DEPOSIT.equals(slipType) ? "RECEIVED" : "PENDING";
        String deliveryConfirmedRef = SLIP_DEPOSIT.equals(slipType) ? authorizationRef : null;
        slipMapper.insert(slipNo, slipType, sessionId, tillId, accountId, amountFen, CURRENCY_CNY, bizDate,
                authorizationRef, "POSTED", deliveryState, deliveryConfirmedRef, posted.journalNo(), clientId, now, now);
        commandMapper.updateResultRef(clientId, action, slipNo, slipNo, now);
        auditService.record("CASH_SLIP", slipNo, "CASH_" + slipType + "_POSTED", clientId, traceId, slipNo,
                "journalNo=" + posted.journalNo() + ";amountFen=" + amountFen + ";slipType=" + slipType);
        return toSlipResponse(slipMapper.findBySlipNo(slipNo), false);
    }

    private CashSlipResponse resolveSlipReplay(String clientId, String action, String bizNo, String traceId, String digest) {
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
        Map<String, Object> slip = slipMapper.findBySlipNo(command.getResultRef());
        if (slip == null) {
            throw new IllegalStateException("ledger_command result_ref 指向的现金单据不存在: " + command.getResultRef());
        }
        auditService.recordInNewTransaction("CASH_SLIP", (String) slip.get("slipNo"), "IDEMPOTENT_REPLAY",
                clientId, traceId, bizNo, null);
        return toSlipResponse(slip, true);
    }

    /** 交付确认（POST /cash-withdrawals/{slipNo}/delivery）：DELIVERED 或 UNKNOWN；UNKNOWN 转人工且禁止自动再次交付。 */
    public CashSlipResponse confirmDelivery(String slipNo, DeliveryConfirmRequest req, String clientId, String traceId) {
        if (req == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String slip = RequestIds.requireBizNo(slipNo);
        String requestNo = RequestIds.requireBizNo(req.requestNo());
        String client = RequestIds.requireClientId(clientId, requestNo);
        String trace = RequestIds.requireTraceId(traceId);
        String outcome = req.outcome();
        if (outcome == null || (!"DELIVERED".equals(outcome) && !"UNKNOWN".equals(outcome))) {
            throw LedgerException.invalid("outcome 仅支持 DELIVERED 或 UNKNOWN", requestNo);
        }
        String confirmationRef = RequestIds.requireConfirmationRef(req.confirmationRef(), requestNo);
        String digest = Digests.sha256Hex(ACTION_DELIVERY_CONFIRM + "\n" + Digests.canonicalKey(slip) + "\n" + outcome + "\n" + confirmationRef);
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                return txTemplate.execute(status -> doConfirmDelivery(slip, requestNo, outcome, confirmationRef,
                        client, trace, digest));
            } catch (DataIntegrityViolationException e) {
                if (JdbcErrors.isLedgerCommandDuplicate(e)) {
                    CashSlipResponse replay = resolveDeliveryReplay(client, requestNo, trace, digest);
                    if (replay != null) {
                        return replay;
                    }
                    continue;
                }
                throw LedgerException.rejected("LEDGER_INTEGRITY_VIOLATION", "交付确认完整性约束拒绝，事务已回滚", requestNo);
            }
        }
        throw new LedgerException(409, "IDEMPOTENCY_CONTENTION", "并发请求冲突，请用原业务号重试", requestNo, true);
    }

    private CashSlipResponse doConfirmDelivery(String slipNo, String requestNo, String outcome, String confirmationRef,
                                               String clientId, String traceId, String digest) {
        LocalDateTime now = nowUtc();
        commandMapper.insert(commandRow(clientId, ACTION_DELIVERY_CONFIRM, requestNo, digest, now));
        Map<String, Object> snapshot = slipMapper.findBySlipNo(slipNo);
        if (snapshot == null) {
            throw LedgerException.notFound("SLIP_NOT_FOUND", "现金单据不存在: " + slipNo);
        }
        // A02-R1：统一锁序 till → session → slip（与关班、现金存取一致），交付确认与关班严格串行。
        Map<String, Object> till = tillMapper.lockById((String) snapshot.get("tillId"));
        if (till == null) {
            throw LedgerException.notFound("TILL_NOT_FOUND", "钱箱不存在: " + snapshot.get("tillId"));
        }
        String sessionId = (String) snapshot.get("sessionId");
        Map<String, Object> session = sessionMapper.lockById(sessionId);
        if (session == null) {
            throw LedgerException.notFound("SESSION_NOT_FOUND", "班次不存在: " + sessionId);
        }
        Map<String, Object> slip = slipMapper.lockBySlipNo(slipNo);
        if (slip == null) {
            throw LedgerException.notFound("SLIP_NOT_FOUND", "现金单据不存在: " + slipNo);
        }
        if (!SLIP_WITHDRAWAL.equals(slip.get("slipType"))) {
            throw LedgerException.rejected("DELIVERY_NOT_ALLOWED", "仅现金支取单据需要交付确认", requestNo);
        }
        String state = (String) slip.get("deliveryState");
        if ("UNKNOWN".equals(state)) {
            throw LedgerException.rejected("DELIVERY_UNKNOWN_MANUAL_REVIEW",
                    "交付结果不明，已转人工处理，禁止自动再次交付", requestNo);
        }
        if ("DELIVERED".equals(state)) {
            throw new LedgerException(409, "DELIVERY_ALREADY_CONFIRMED", "现金已确认交付，禁止重复交付", requestNo, false);
        }
        if (!STATUS_OPEN.equals(session.get("status"))) {
            // 已关班后不允许首次确认交付；已完成确认的原请求号幂等重放走 ledger_command 重放路径，不经过此处。
            throw LedgerException.rejected("SESSION_CLOSED", "班次已关闭，不能首次确认交付", requestNo);
        }
        String tillId = (String) slip.get("tillId");
        long amountFen = ((Number) slip.get("amountFen")).longValue();
        long expectedVersion = ((Number) slip.get("version")).longValue();
        int seq = deliveryEventMapper.nextSeq(slipNo);
        if ("DELIVERED".equals(outcome)) {
            int updated = slipMapper.updateDelivery(slipNo, "DELIVERED", confirmationRef, null, expectedVersion, now);
            if (updated != 1) {
                throw new IllegalStateException("现金单据交付状态更新失败: " + slipNo);
            }
            deliveryEventMapper.insert(slipNo, seq, "DELIVERED", confirmationRef, requestNo, clientId, traceId, now);
            commandMapper.updateResultRef(clientId, ACTION_DELIVERY_CONFIRM, requestNo, slipNo, now);
            auditService.record("CASH_SLIP", slipNo, "DELIVERY_CONFIRMED", clientId, traceId, requestNo,
                    "confirmationRef=" + confirmationRef + ";amountFen=" + amountFen);
        } else {
            String discrepancyId = "DSP-" + UUID.randomUUID();
            discrepancyMapper.insert(discrepancyId, "DELIVERY_UNKNOWN", "PENDING", tillId, sessionId, slipNo, null,
                    amountFen, "cash delivery outcome unknown; manual review required; slipNo=" + slipNo, now);
            int updated = slipMapper.updateDelivery(slipNo, "UNKNOWN", null, discrepancyId, expectedVersion, now);
            if (updated != 1) {
                throw new IllegalStateException("现金单据交付状态更新失败: " + slipNo);
            }
            deliveryEventMapper.insert(slipNo, seq, "UNKNOWN", confirmationRef, requestNo, clientId, traceId, now);
            commandMapper.updateResultRef(clientId, ACTION_DELIVERY_CONFIRM, requestNo, slipNo, now);
            auditService.record("CASH_SLIP", slipNo, "DELIVERY_UNKNOWN_ESCALATED", clientId, traceId, requestNo,
                    "amountFen=" + amountFen + ";discrepancy=" + discrepancyId);
            auditService.record("TILL_DISCREPANCY", discrepancyId, "DISCREPANCY_CREATED", clientId, traceId, requestNo,
                    "kind=DELIVERY_UNKNOWN;amountFen=" + amountFen);
        }
        return toSlipResponse(slipMapper.findBySlipNo(slipNo), false);
    }

    private CashSlipResponse resolveDeliveryReplay(String clientId, String requestNo, String traceId, String digest) {
        LedgerCommandEntity command = commandMapper.find(clientId, ACTION_DELIVERY_CONFIRM, requestNo);
        if (command == null) {
            return null;
        }
        if (!digest.equals(command.getRequestDigest())) {
            auditService.recordInNewTransaction("LEDGER_COMMAND", ACTION_DELIVERY_CONFIRM + ":" + requestNo,
                    "IDEMPOTENCY_CONFLICT", clientId, traceId, requestNo, "request digest mismatch");
            throw LedgerException.conflict("同一业务号 " + requestNo + " 已受理不同内容的请求", requestNo);
        }
        if (command.getResultRef() == null) {
            return null;
        }
        Map<String, Object> slip = slipMapper.findBySlipNo(command.getResultRef());
        if (slip == null) {
            throw new IllegalStateException("交付确认指向的现金单据不存在: " + command.getResultRef());
        }
        auditService.recordInNewTransaction("CASH_SLIP", (String) slip.get("slipNo"), "IDEMPOTENT_REPLAY",
                clientId, traceId, requestNo, null);
        return toSlipResponse(slip, true);
    }

    /** 按调用方范围查询现金支取单据：非本调用方（X-Client-Id）创建的支取单据一律 404，不泄露存在性。 */
    public CashSlipResponse getWithdrawalSlip(String slipNo, String clientId) {
        String slip = RequestIds.requireBizNo(slipNo);
        Map<String, Object> row = slipMapper.findBySlipNo(slip);
        if (row == null || !SLIP_WITHDRAWAL.equals(row.get("slipType")) || clientId == null
                || !clientId.equalsIgnoreCase((String) row.get("clientId"))) {
            throw LedgerException.notFound("SLIP_NOT_FOUND", "现金支取单据不存在: " + slip);
        }
        return toSlipResponse(row, false);
    }

    /** 交付状态解释：使查单可以解释“交付不明”。 */
    public static String deliveryExplanation(String deliveryState) {
        if ("RECEIVED".equals(deliveryState)) {
            return "现金已收妥并完成记账";
        }
        if ("PENDING".equals(deliveryState)) {
            return "已记账，现金尚未确认交付";
        }
        if ("DELIVERED".equals(deliveryState)) {
            return "现金交付已确认";
        }
        if ("UNKNOWN".equals(deliveryState)) {
            return "现金交付结果不明，已转人工盘点/处理（待处理记录 PENDING），禁止自动再次交付";
        }
        return "未知交付状态";
    }

    private CashSlipResponse toSlipResponse(Map<String, Object> slip, boolean replayed) {
        String deliveryState = (String) slip.get("deliveryState");
        return new CashSlipResponse(
                (String) slip.get("slipNo"),
                (String) slip.get("slipType"),
                (String) slip.get("journalNo"),
                JdbcValues.date(slip.get("bizDate")),
                (String) slip.get("status"),
                deliveryState,
                (String) slip.get("deliveryConfirmedRef"),
                "UNKNOWN".equals(deliveryState),
                (String) slip.get("discrepancyId"),
                deliveryExplanation(deliveryState),
                (String) slip.get("accountId"),
                (String) slip.get("sessionId"),
                (String) slip.get("tillId"),
                ((Number) slip.get("amountFen")).longValue(),
                (String) slip.get("currency"),
                replayed,
                JdbcValues.dateTime(slip.get("createdAt")).atOffset(ZoneOffset.UTC));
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
