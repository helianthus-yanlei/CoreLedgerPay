package com.example.bank.ledger.service;

import com.example.bank.ledger.api.dto.TellerDtos.CloseSessionRequest;
import com.example.bank.ledger.api.dto.TellerDtos.CloseSessionResponse;
import com.example.bank.ledger.api.dto.TellerDtos.CreateTillRequest;
import com.example.bank.ledger.api.dto.TellerDtos.OpenSessionRequest;
import com.example.bank.ledger.api.dto.TellerDtos.SessionResponse;
import com.example.bank.ledger.api.dto.TellerDtos.TillResponse;
import com.example.bank.ledger.domain.AmountLimits;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.repository.AccountEventMapper;
import com.example.bank.ledger.repository.AccountMapper;
import com.example.bank.ledger.repository.CashSlipMapper;
import com.example.bank.ledger.repository.LedgerCommandMapper;
import com.example.bank.ledger.repository.SubjectMapper;
import com.example.bank.ledger.repository.TellerTillMapper;
import com.example.bank.ledger.repository.TillCountMapper;
import com.example.bank.ledger.repository.TillDiscrepancyMapper;
import com.example.bank.ledger.repository.TillSessionMapper;
import com.example.bank.ledger.repository.entity.AccountEntity;
import com.example.bank.ledger.repository.entity.AccountEventEntity;
import com.example.bank.ledger.repository.entity.LedgerCommandEntity;
import com.example.bank.ledger.repository.entity.SubjectEntity;
import com.example.bank.ledger.support.AccountNumbers;
import com.example.bank.ledger.support.Digests;
import com.example.bank.ledger.support.JdbcErrors;
import com.example.bank.ledger.support.JdbcValues;
import com.example.bank.ledger.support.RequestIds;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A02 柜员钱箱与班次：开箱（同时开立 1001 库存现金下的钱箱明细科目账户）、开班、关班盘点与差额待处理记录。
 * 锁顺序固定为 till → session → account（所有涉及钱箱的写路径一致）。
 */
@Service
public class TellerService {

    public static final String ACTION_TILL_OPEN = "TILL_OPEN";
    public static final String ACTION_SESSION_OPEN = "SESSION_OPEN";
    public static final String ACTION_TILL_CLOSE = "TILL_CLOSE";

    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String STATUS_OPEN = "OPEN";
    private static final String CURRENCY_CNY = "CNY";
    private static final String SUBJECT_CASH = "1001";
    private static final int MAX_ATTEMPTS = 4;
    private static final SecureRandom ACCOUNT_NO_RANDOM = new SecureRandom();

    private final TellerTillMapper tillMapper;
    private final TillSessionMapper sessionMapper;
    private final TillCountMapper countMapper;
    private final TillDiscrepancyMapper discrepancyMapper;
    private final CashSlipMapper cashSlipMapper;
    private final AccountMapper accountMapper;
    private final AccountEventMapper accountEventMapper;
    private final SubjectMapper subjectMapper;
    private final LedgerCommandMapper commandMapper;
    private final AuditService auditService;
    private final TransactionTemplate txTemplate;
    private final Clock clock;

    public TellerService(TellerTillMapper tillMapper, TillSessionMapper sessionMapper, TillCountMapper countMapper,
                         TillDiscrepancyMapper discrepancyMapper, AccountMapper accountMapper,
                         CashSlipMapper cashSlipMapper, AccountEventMapper accountEventMapper, SubjectMapper subjectMapper,
                         LedgerCommandMapper commandMapper, AuditService auditService,
                         PlatformTransactionManager transactionManager, Clock clock) {
        this.tillMapper = tillMapper;
        this.sessionMapper = sessionMapper;
        this.countMapper = countMapper;
        this.discrepancyMapper = discrepancyMapper;
        this.cashSlipMapper = cashSlipMapper;
        this.accountMapper = accountMapper;
        this.accountEventMapper = accountEventMapper;
        this.subjectMapper = subjectMapper;
        this.commandMapper = commandMapper;
        this.auditService = auditService;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /** 开立零余额钱箱及其 1001 库存现金明细科目账户。tellerId 为本地合成身份，仅校验格式与归属。 */
    public TillResponse createTill(CreateTillRequest req, String clientId, String traceId) {
        if (req == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String bizNo = RequestIds.requireBizNo(req.requestNo());
        String client = RequestIds.requireClientId(clientId, bizNo);
        String trace = RequestIds.requireTraceId(traceId);
        String teller = RequestIds.requireTellerId(req.tellerId());
        if (!CURRENCY_CNY.equals(req.currency())) {
            throw LedgerException.invalid("currency 在 A02 仅支持 " + CURRENCY_CNY, bizNo);
        }
        String digest = Digests.sha256Hex(ACTION_TILL_OPEN + "\n" + teller + "\n" + CURRENCY_CNY);
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                return txTemplate.execute(status -> doCreateTill(client, bizNo, trace, teller, digest));
            } catch (DataIntegrityViolationException e) {
                if (JdbcErrors.isDuplicateOn(e, "uk_till_cash_account") || JdbcErrors.isDuplicateOn(e, "uk_account_no")) {
                    continue;
                }
                if (JdbcErrors.isLedgerCommandDuplicate(e)) {
                    TillResponse replay = resolveTillReplay(client, bizNo, trace, digest);
                    if (replay != null) {
                        return replay;
                    }
                    continue;
                }
                throw LedgerException.rejected("LEDGER_INTEGRITY_VIOLATION", "钱箱数据完整性约束拒绝，事务已回滚", bizNo);
            }
        }
        throw new LedgerException(409, "IDEMPOTENCY_CONTENTION", "并发请求冲突，请用原业务号重试", bizNo, true);
    }

    public TillResponse getTill(String tillId) {
        String id = RequestIds.requireTillId(tillId, null);
        return toTillResponse(id, false);
    }

    private TillResponse doCreateTill(String clientId, String bizNo, String traceId, String teller, String digest) {
        LocalDateTime now = nowUtc();
        commandMapper.insert(commandRow(clientId, ACTION_TILL_OPEN, bizNo, digest, now));
        SubjectEntity subject = subjectMapper.findById(SUBJECT_CASH);
        if (subject == null || !STATUS_ACTIVE.equals(subject.getStatus())) {
            throw LedgerException.rejected("SUBJECT_NOT_AVAILABLE", "钱箱现金科目不可用: " + SUBJECT_CASH, bizNo);
        }
        String cashAccountId = "ACC-" + UUID.randomUUID();
        AccountEntity cash = new AccountEntity();
        cash.setAccountId(cashAccountId);
        cash.setAccountNo(generateAccountNo());
        cash.setOwnerType("BANK");
        cash.setCustomerId(null);
        cash.setProductCode("TELLER_CASH");
        cash.setCurrency(CURRENCY_CNY);
        cash.setSubjectCode(subject.getSubjectCode());
        cash.setNormalSide(subject.getNormalSide());
        cash.setBookFen(0L);
        cash.setFrozenFen(0L);
        cash.setStatus(STATUS_ACTIVE);
        cash.setVersion(0L);
        cash.setCreatedAt(now);
        cash.setUpdatedAt(now);
        accountMapper.insert(cash);

        AccountEventEntity event = new AccountEventEntity();
        event.setAccountId(cashAccountId);
        event.setEventType("OPENED");
        event.setBeforeStatus(null);
        event.setAfterStatus(STATUS_ACTIVE);
        event.setOperatorRef(clientId);
        event.setReason("TILL_CASH_ACCOUNT");
        event.setOccurredAt(now);
        accountEventMapper.insert(event);

        String tillId = "TILL-" + UUID.randomUUID();
        tillMapper.insert(tillId, teller, CURRENCY_CNY, cashAccountId, STATUS_ACTIVE, now, now);
        commandMapper.updateResultRef(clientId, ACTION_TILL_OPEN, bizNo, tillId, now);
        auditService.record("TILL", tillId, "TILL_CREATED", clientId, traceId, bizNo,
                "cashAccount=" + cashAccountId + ";subject=" + SUBJECT_CASH);
        return toTillResponse(tillId, false);
    }

    private TillResponse resolveTillReplay(String clientId, String bizNo, String traceId, String digest) {
        LedgerCommandEntity command = commandMapper.find(clientId, ACTION_TILL_OPEN, bizNo);
        if (command == null) {
            return null;
        }
        if (!digest.equals(command.getRequestDigest())) {
            auditService.recordInNewTransaction("LEDGER_COMMAND", ACTION_TILL_OPEN + ":" + bizNo,
                    "IDEMPOTENCY_CONFLICT", clientId, traceId, bizNo, "request digest mismatch");
            throw LedgerException.conflict("同一业务号 " + bizNo + " 已受理不同内容的请求", bizNo);
        }
        if (command.getResultRef() == null) {
            return null;
        }
        auditService.recordInNewTransaction("TILL", command.getResultRef(), "IDEMPOTENT_REPLAY",
                clientId, traceId, bizNo, null);
        return toTillResponse(command.getResultRef(), true);
    }

    private TillResponse toTillResponse(String tillId, boolean replayed) {
        Map<String, Object> till = tillMapper.findById(tillId);
        if (till == null) {
            throw LedgerException.notFound("TILL_NOT_FOUND", "钱箱不存在: " + tillId);
        }
        String cashAccountId = (String) till.get("cashAccountId");
        AccountEntity cash = accountMapper.findById(cashAccountId);
        if (cash == null) {
            throw new IllegalStateException("钱箱现金账户不存在: " + cashAccountId);
        }
        Map<String, Object> open = sessionMapper.findOpenByTillId(tillId);
        return new TillResponse(
                tillId,
                (String) till.get("tellerRef"),
                (String) till.get("currency"),
                cashAccountId,
                AccountNumbers.mask(cash.getAccountNo()),
                (String) till.get("status"),
                cash.getBookFen(),
                cash.getFrozenFen(),
                Math.subtractExact(cash.getBookFen(), cash.getFrozenFen()),
                open == null ? null : (String) open.get("sessionId"),
                replayed,
                JdbcValues.dateTime(till.get("createdAt")).atOffset(ZoneOffset.UTC));
    }

    /** 开班：核对钱箱归属柜员；同一钱箱只允许一个 OPEN 班次（唯一索引兜底）。 */
    public SessionResponse openSession(String tillId, OpenSessionRequest req, String clientId, String traceId) {
        if (req == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String bizNo = RequestIds.requireBizNo(req.requestNo());
        String id = RequestIds.requireTillId(tillId, bizNo);
        String client = RequestIds.requireClientId(clientId, bizNo);
        String trace = RequestIds.requireTraceId(traceId);
        String teller = RequestIds.requireTellerId(req.tellerId());
        if (req.bizDate() == null) {
            throw LedgerException.invalid("bizDate 不能为空", bizNo);
        }
        LocalDate bizDate = req.bizDate();
        String digest = Digests.sha256Hex(ACTION_SESSION_OPEN + "\n" + id + "\n" + teller + "\n" + bizDate);
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return txTemplate.execute(status -> doOpenSession(id, client, bizNo, trace, teller, bizDate, digest));
            } catch (DataIntegrityViolationException e) {
                if (JdbcErrors.isDuplicateOn(e, "uk_session_active_till")) {
                    throw new LedgerException(409, "SESSION_ALREADY_OPEN", "同一钱箱已有活动班次", bizNo, false);
                }
                if (JdbcErrors.isLedgerCommandDuplicate(e)) {
                    SessionResponse replay = resolveSessionReplay(client, bizNo, trace, digest);
                    if (replay != null) {
                        return replay;
                    }
                    continue;
                }
                throw LedgerException.rejected("LEDGER_INTEGRITY_VIOLATION", "班次数据完整性约束拒绝，事务已回滚", bizNo);
            }
        }
        throw new LedgerException(409, "IDEMPOTENCY_CONTENTION", "并发请求冲突，请用原业务号重试", bizNo, true);
    }

    private SessionResponse doOpenSession(String tillId, String clientId, String bizNo, String traceId,
                                          String teller, LocalDate bizDate, String digest) {
        LocalDateTime now = nowUtc();
        commandMapper.insert(commandRow(clientId, ACTION_SESSION_OPEN, bizNo, digest, now));
        Map<String, Object> till = tillMapper.lockById(tillId);
        if (till == null) {
            throw LedgerException.notFound("TILL_NOT_FOUND", "钱箱不存在: " + tillId);
        }
        if (!STATUS_ACTIVE.equals(till.get("status"))) {
            throw LedgerException.rejected("TILL_NOT_ACTIVE", "钱箱状态不允许开班: " + till.get("status"), bizNo);
        }
        if (!teller.equals(till.get("tellerRef"))) {
            // A02 无鉴权：仅以本地合成柜员引用与钱箱归属核对，A04 接入认证主体后替换。
            throw LedgerException.forbidden("TELLER_MISMATCH", "柜员与钱箱归属不一致", bizNo);
        }
        Map<String, Object> open = sessionMapper.findOpenByTillId(tillId);
        if (open != null) {
            throw new LedgerException(409, "SESSION_ALREADY_OPEN", "同一钱箱已有活动班次", bizNo, false);
        }
        String sessionId = "SES-" + UUID.randomUUID();
        sessionMapper.insert(sessionId, tillId, teller, bizDate, STATUS_OPEN, now);
        commandMapper.updateResultRef(clientId, ACTION_SESSION_OPEN, bizNo, sessionId, now);
        auditService.record("TILL_SESSION", sessionId, "SESSION_OPENED", clientId, traceId, bizNo,
                "till=" + tillId + ";bizDate=" + bizDate);
        return new SessionResponse(sessionId, tillId, teller, bizDate, STATUS_OPEN, now.atOffset(ZoneOffset.UTC), false);
    }

    private SessionResponse resolveSessionReplay(String clientId, String bizNo, String traceId, String digest) {
        LedgerCommandEntity command = commandMapper.find(clientId, ACTION_SESSION_OPEN, bizNo);
        if (command == null) {
            return null;
        }
        if (!digest.equals(command.getRequestDigest())) {
            auditService.recordInNewTransaction("LEDGER_COMMAND", ACTION_SESSION_OPEN + ":" + bizNo,
                    "IDEMPOTENCY_CONFLICT", clientId, traceId, bizNo, "request digest mismatch");
            throw LedgerException.conflict("同一业务号 " + bizNo + " 已受理不同内容的请求", bizNo);
        }
        if (command.getResultRef() == null) {
            return null;
        }
        Map<String, Object> session = sessionMapper.findById(command.getResultRef());
        if (session == null) {
            throw new IllegalStateException("ledger_command result_ref 指向的班次不存在: " + command.getResultRef());
        }
        auditService.recordInNewTransaction("TILL_SESSION", (String) session.get("sessionId"), "IDEMPOTENT_REPLAY",
                clientId, traceId, bizNo, null);
        return new SessionResponse(
                (String) session.get("sessionId"),
                (String) session.get("tillId"),
                (String) session.get("tellerRef"),
                JdbcValues.date(session.get("bizDate")),
                (String) session.get("status"),
                JdbcValues.dateTime(session.get("openedAt")).atOffset(ZoneOffset.UTC),
                true);
    }

    /** 关班盘点（POST /tills/{id}/closures）：核对实盘并按差额生成待处理记录；禁止直接改余额。 */
    public CloseSessionResponse closeSession(String tillId, CloseSessionRequest req, String clientId, String traceId) {
        if (req == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String bizNo = RequestIds.requireBizNo(req.requestNo());
        String id = RequestIds.requireTillId(tillId, bizNo);
        String client = RequestIds.requireClientId(clientId, bizNo);
        String trace = RequestIds.requireTraceId(traceId);
        String sessionId = RequestIds.requireSessionId(req.sessionId(), bizNo);
        if (req.countedFen() == null) {
            throw LedgerException.invalid("countedFen 不能为空", bizNo);
        }
        long counted = req.countedFen();
        if (counted < 0L) {
            throw LedgerException.invalid("countedFen 不能为负", bizNo);
        }
        if (counted > AmountLimits.MAX_AMOUNT_FEN) {
            throw LedgerException.amountOutOfRange("countedFen 超过上限 " + AmountLimits.MAX_AMOUNT_FEN + " 分", bizNo);
        }
        String digest = Digests.sha256Hex(ACTION_TILL_CLOSE + "\n" + id + "\n" + sessionId + "\n" + counted);
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return txTemplate.execute(status -> doCloseSession(id, sessionId, counted, client, bizNo, trace, digest));
            } catch (DataIntegrityViolationException e) {
                if (JdbcErrors.isDuplicateOn(e, "uk_till_count_session")) {
                    throw new LedgerException(409, "SESSION_ALREADY_CLOSED", "班次已关闭", bizNo, false);
                }
                if (JdbcErrors.isLedgerCommandDuplicate(e)) {
                    CloseSessionResponse replay = resolveCloseReplay(client, bizNo, trace, digest);
                    if (replay != null) {
                        return replay;
                    }
                    continue;
                }
                throw LedgerException.rejected("LEDGER_INTEGRITY_VIOLATION", "盘点数据完整性约束拒绝，事务已回滚", bizNo);
            }
        }
        throw new LedgerException(409, "IDEMPOTENCY_CONTENTION", "并发请求冲突，请用原业务号重试", bizNo, true);
    }

    private CloseSessionResponse doCloseSession(String tillId, String sessionId, long countedFen, String clientId,
                                                String bizNo, String traceId, String digest) {
        LocalDateTime now = nowUtc();
        commandMapper.insert(commandRow(clientId, ACTION_TILL_CLOSE, bizNo, digest, now));
        Map<String, Object> till = tillMapper.lockById(tillId);
        if (till == null) {
            throw LedgerException.notFound("TILL_NOT_FOUND", "钱箱不存在: " + tillId);
        }
        Map<String, Object> session = sessionMapper.lockById(sessionId);
        if (session == null) {
            throw LedgerException.notFound("SESSION_NOT_FOUND", "班次不存在: " + sessionId);
        }
        if (!tillId.equals(session.get("tillId"))) {
            throw LedgerException.rejected("SESSION_TILL_MISMATCH", "班次不属于该钱箱", bizNo);
        }
        if (!STATUS_OPEN.equals(session.get("status"))) {
            throw new LedgerException(409, "SESSION_ALREADY_CLOSED", "班次已关闭", bizNo, false);
        }
        // A02-R1：关班与交付确认按统一锁序（till → session → slip → account）串行。
        // 存在未完成交付（PENDING）的现金支取单据时阻断关班；UNKNOWN 已移交人工（待处理差错保留追溯），不阻断关班。
        List<Map<String, Object>> sessionSlips = cashSlipMapper.lockBySessionId(sessionId);
        for (Map<String, Object> sessionSlip : sessionSlips) {
            if ("PENDING".equals(sessionSlip.get("deliveryState"))) {
                throw LedgerException.rejected("SESSION_HAS_PENDING_DELIVERY",
                        "班次存在待交付的现金支取单据，不能关班", bizNo);
            }
        }
        String cashAccountId = (String) till.get("cashAccountId");
        List<AccountEntity> locked = accountMapper.lockByIds(List.of(cashAccountId));
        if (locked.isEmpty()) {
            throw new IllegalStateException("钱箱现金账户不存在: " + cashAccountId);
        }
        long bookFen = locked.get(0).getBookFen();
        long differenceFen;
        try {
            differenceFen = Math.subtractExact(countedFen, bookFen);
        } catch (ArithmeticException e) {
            throw LedgerException.amountOutOfRange("盘点差额越界", bizNo);
        }
        String countId = "CNT-" + UUID.randomUUID();
        countMapper.insert(countId, sessionId, tillId, countedFen, bookFen, differenceFen, bizNo, now);
        String discrepancyId = null;
        if (differenceFen != 0L) {
            discrepancyId = "DSP-" + UUID.randomUUID();
            discrepancyMapper.insert(discrepancyId, "COUNT_DIFF", "PENDING", tillId, sessionId, null, countId,
                    differenceFen, "till count difference: countedFen=" + countedFen + ";bookFen=" + bookFen, now);
        }
        int closed = sessionMapper.close(sessionId, now, countedFen, bookFen, differenceFen);
        if (closed != 1) {
            throw new IllegalStateException("班次关闭更新失败: " + sessionId);
        }
        commandMapper.updateResultRef(clientId, ACTION_TILL_CLOSE, bizNo, countId, now);
        auditService.record("TILL_SESSION", sessionId, "TILL_COUNT_CLOSED", clientId, traceId, bizNo,
                "till=" + tillId + ";countedFen=" + countedFen + ";bookFen=" + bookFen + ";differenceFen=" + differenceFen
                        + (discrepancyId == null ? "" : ";discrepancy=" + discrepancyId));
        if (discrepancyId != null) {
            auditService.record("TILL_DISCREPANCY", discrepancyId, "DISCREPANCY_CREATED", clientId, traceId, bizNo,
                    "kind=COUNT_DIFF;amountFen=" + differenceFen);
        }
        return new CloseSessionResponse(countId, tillId, sessionId, countedFen, bookFen, differenceFen, discrepancyId,
                "CLOSED", now.atOffset(ZoneOffset.UTC), false);
    }

    private CloseSessionResponse resolveCloseReplay(String clientId, String bizNo, String traceId, String digest) {
        LedgerCommandEntity command = commandMapper.find(clientId, ACTION_TILL_CLOSE, bizNo);
        if (command == null) {
            return null;
        }
        if (!digest.equals(command.getRequestDigest())) {
            auditService.recordInNewTransaction("LEDGER_COMMAND", ACTION_TILL_CLOSE + ":" + bizNo,
                    "IDEMPOTENCY_CONFLICT", clientId, traceId, bizNo, "request digest mismatch");
            throw LedgerException.conflict("同一业务号 " + bizNo + " 已受理不同内容的请求", bizNo);
        }
        if (command.getResultRef() == null) {
            return null;
        }
        Map<String, Object> count = countMapper.findById(command.getResultRef());
        if (count == null) {
            throw new IllegalStateException("ledger_command result_ref 指向的盘点记录不存在: " + command.getResultRef());
        }
        Map<String, Object> discrepancy = discrepancyMapper.findByCountId((String) count.get("countId"));
        auditService.recordInNewTransaction("TILL_SESSION", (String) count.get("sessionId"), "IDEMPOTENT_REPLAY",
                clientId, traceId, bizNo, null);
        return new CloseSessionResponse(
                (String) count.get("countId"),
                (String) count.get("tillId"),
                (String) count.get("sessionId"),
                ((Number) count.get("countedFen")).longValue(),
                ((Number) count.get("bookFen")).longValue(),
                ((Number) count.get("differenceFen")).longValue(),
                discrepancy == null ? null : (String) discrepancy.get("discrepancyId"),
                "CLOSED",
                JdbcValues.dateTime(count.get("createdAt")).atOffset(ZoneOffset.UTC),
                true);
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

    private String generateAccountNo() {
        StringBuilder sb = new StringBuilder("62");
        for (int i = 0; i < 16; i++) {
            sb.append(ACCOUNT_NO_RANDOM.nextInt(10));
        }
        return sb.toString();
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
    }
}
