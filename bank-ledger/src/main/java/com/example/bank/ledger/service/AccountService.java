package com.example.bank.ledger.service;

import com.example.bank.ledger.api.dto.AccountResponse;
import com.example.bank.ledger.api.dto.BalanceResponse;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.repository.AccountEventMapper;
import com.example.bank.ledger.repository.AccountMapper;
import com.example.bank.ledger.repository.CustomerMapper;
import com.example.bank.ledger.repository.LedgerCommandMapper;
import com.example.bank.ledger.repository.SubjectMapper;
import com.example.bank.ledger.repository.entity.AccountEntity;
import com.example.bank.ledger.repository.entity.AccountEventEntity;
import com.example.bank.ledger.repository.entity.CustomerEntity;
import com.example.bank.ledger.repository.entity.LedgerCommandEntity;
import com.example.bank.ledger.repository.entity.SubjectEntity;
import com.example.bank.ledger.service.command.OpenAccountCommand;
import com.example.bank.ledger.service.command.OpenInternalAccountCommand;
import com.example.bank.ledger.support.AccountNumbers;
import com.example.bank.ledger.support.Digests;
import com.example.bank.ledger.support.JdbcErrors;
import com.example.bank.ledger.support.RequestIds;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * 零余额开户、查户与银行内部科目账户开立。
 *
 * <p>客户账户：个人 -> 2001 个人活期存款，企业 -> 2002 企业活期存款（负债类，贷增借减），
 * 开户不产生资金（book_fen = frozen_fen = 0），同时写 account_event 与 audit_log。
 * 内部科目账户（owner_type=BANK）只通过服务方法开立，不经 HTTP 暴露。</p>
 */
@Service
public class AccountService {

    public static final String ACTION_ACCOUNT_OPEN = "ACCOUNT_OPEN";
    public static final String ACTION_INTERNAL_ACCOUNT_OPEN = "INTERNAL_ACCOUNT_OPEN";
    public static final String PRODUCT_DEMAND_CNY = "DEMAND_CNY";
    public static final String PRODUCT_BANK_INTERNAL = "BANK_INTERNAL";

    private static final String CURRENCY_CNY = "CNY";
    private static final String OWNER_CUSTOMER = "CUSTOMER";
    private static final String OWNER_BANK = "BANK";
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String SUBJECT_PERSONAL_DEPOSIT = "2001";
    private static final String SUBJECT_CORPORATE_DEPOSIT = "2002";
    private static final int MAX_ATTEMPTS = 4;
    private static final SecureRandom ACCOUNT_NO_RANDOM = new SecureRandom();

    private final CustomerMapper customerMapper;
    private final AccountMapper accountMapper;
    private final AccountEventMapper accountEventMapper;
    private final SubjectMapper subjectMapper;
    private final LedgerCommandMapper commandMapper;
    private final AuditService auditService;
    private final TransactionTemplate txTemplate;
    private final Clock clock;

    public AccountService(CustomerMapper customerMapper, AccountMapper accountMapper,
                          AccountEventMapper accountEventMapper, SubjectMapper subjectMapper,
                          LedgerCommandMapper commandMapper, AuditService auditService,
                          PlatformTransactionManager transactionManager, Clock clock) {
        this.customerMapper = customerMapper;
        this.accountMapper = accountMapper;
        this.accountEventMapper = accountEventMapper;
        this.subjectMapper = subjectMapper;
        this.commandMapper = commandMapper;
        this.auditService = auditService;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /** 客户零余额开户（HTTP：POST /v1/accounts）。 */
    public AccountResponse openAccount(OpenAccountCommand cmd) {
        if (cmd == null) {
            throw LedgerException.invalid("开户命令不能为空", null);
        }
        String bizNo = RequestIds.requireBizNo(cmd.requestNo());
        String clientId = RequestIds.requireClientId(cmd.clientId(), bizNo);
        String traceId = RequestIds.requireTraceId(cmd.traceId());
        String customerId = RequestIds.requireAccountId(cmd.customerId(), bizNo);
        if (!PRODUCT_DEMAND_CNY.equals(cmd.productCode())) {
            throw LedgerException.invalid("productCode 在 A01 仅支持 " + PRODUCT_DEMAND_CNY, bizNo);
        }
        if (!CURRENCY_CNY.equals(cmd.currency())) {
            throw LedgerException.invalid("currency 在 A01 仅支持 " + CURRENCY_CNY, bizNo);
        }
        String digest = Digests.sha256Hex(ACTION_ACCOUNT_OPEN + "\n" + customerId + "\n"
                + PRODUCT_DEMAND_CNY + "\n" + CURRENCY_CNY);

        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                return txTemplate.execute(status ->
                        doOpenCustomerAccount(clientId, bizNo, traceId, customerId, digest));
            } catch (DataIntegrityViolationException e) {
                if (JdbcErrors.isDuplicateOn(e, "uk_account_no")) {
                    // 合成账号随机碰撞：换号重试整个事务。
                    continue;
                }
                if (JdbcErrors.isLedgerCommandDuplicate(e)) {
                    AccountResponse replay = resolveReplayOrConflict(clientId, ACTION_ACCOUNT_OPEN, bizNo, traceId, digest);
                    if (replay != null) {
                        return replay;
                    }
                    continue;
                }
                throw LedgerException.rejected("LEDGER_INTEGRITY_VIOLATION", "账户数据完整性约束拒绝，事务已回滚", bizNo);
            }
        }
        throw new LedgerException(409, "IDEMPOTENCY_CONTENTION", "并发请求冲突，请用原业务号重试", bizNo, true);
    }

    /**
     * 开立银行内部科目账户（仅服务内调用，不经 HTTP 暴露）。
     * 用于内部记账的对应方，例如 1002 清算资金。开户同样零余额。
     */
    public AccountResponse openInternalAccount(OpenInternalAccountCommand cmd) {
        if (cmd == null) {
            throw LedgerException.invalid("内部账户开户命令不能为空", null);
        }
        String bizNo = RequestIds.requireBizNo(cmd.requestNo());
        String clientId = RequestIds.requireClientId(cmd.clientId(), bizNo);
        String traceId = RequestIds.requireTraceId(cmd.traceId());
        String subjectCode = RequestIds.requireSubjectCode(cmd.subjectCode(), bizNo);
        if (!CURRENCY_CNY.equals(cmd.currency())) {
            throw LedgerException.invalid("currency 在 A01 仅支持 " + CURRENCY_CNY, bizNo);
        }
        String digest = Digests.sha256Hex(ACTION_INTERNAL_ACCOUNT_OPEN + "\n" + subjectCode + "\n" + CURRENCY_CNY);

        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                return txTemplate.execute(status ->
                        doOpenInternalAccount(clientId, bizNo, traceId, subjectCode, digest));
            } catch (DataIntegrityViolationException e) {
                if (JdbcErrors.isDuplicateOn(e, "uk_account_no")) {
                    continue;
                }
                if (JdbcErrors.isLedgerCommandDuplicate(e)) {
                    AccountResponse replay = resolveReplayOrConflict(
                            clientId, ACTION_INTERNAL_ACCOUNT_OPEN, bizNo, traceId, digest);
                    if (replay != null) {
                        return replay;
                    }
                    continue;
                }
                throw LedgerException.rejected("LEDGER_INTEGRITY_VIOLATION", "账户数据完整性约束拒绝，事务已回滚", bizNo);
            }
        }
        throw new LedgerException(409, "IDEMPOTENCY_CONTENTION", "并发请求冲突，请用原业务号重试", bizNo, true);
    }

    /** 查户：返回账户当前态。 */
    public AccountResponse getAccount(String accountId) {
        return toResponse(requireAccount(accountId), false);
    }

    /** 查余额：availableFen = bookFen - frozenFen；queriedAt 携带时区偏移。 */
    public BalanceResponse getBalance(String accountId) {
        AccountEntity account = requireAccount(accountId);
        long available = Math.subtractExact(account.getBookFen(), account.getFrozenFen());
        return new BalanceResponse(
                account.getAccountId(),
                account.getCurrency(),
                account.getBookFen(),
                account.getFrozenFen(),
                available,
                OffsetDateTime.now(clock));
    }

    private AccountEntity requireAccount(String accountId) {
        if (accountId == null || accountId.isBlank()) {
            throw LedgerException.invalid("accountId 不能为空", null);
        }
        AccountEntity account = accountMapper.findById(accountId);
        if (account == null) {
            throw LedgerException.notFound("ACCOUNT_NOT_FOUND", "账户不存在: " + accountId);
        }
        return account;
    }

    private AccountResponse doOpenCustomerAccount(String clientId, String bizNo, String traceId,
                                                  String customerId, String digest) {
        LocalDateTime now = nowUtc();
        commandMapper.insert(commandRow(clientId, ACTION_ACCOUNT_OPEN, bizNo, digest, null, now));

        CustomerEntity customer = customerMapper.findById(customerId);
        if (customer == null) {
            throw LedgerException.notFound("CUSTOMER_NOT_FOUND", "客户不存在: " + customerId);
        }
        if (!STATUS_ACTIVE.equals(customer.getStatus())) {
            throw LedgerException.rejected("CUSTOMER_NOT_ACTIVE", "客户状态不允许开户: " + customerId, bizNo);
        }
        String subjectCode = "CORPORATE".equals(customer.getCustomerType())
                ? SUBJECT_CORPORATE_DEPOSIT : SUBJECT_PERSONAL_DEPOSIT;
        SubjectEntity subject = requireActiveSubject(subjectCode, bizNo);

        AccountEntity account = newAccount(OWNER_CUSTOMER, customerId, PRODUCT_DEMAND_CNY, subject, now);
        accountMapper.insert(account);
        accountEventMapper.insert(accountEvent(account.getAccountId(), "OPENED", null, STATUS_ACTIVE,
                clientId, "ACCOUNT_OPENED", now));
        commandMapper.updateResultRef(clientId, ACTION_ACCOUNT_OPEN, bizNo, account.getAccountId(), now);
        auditService.record("ACCOUNT", account.getAccountId(), "ACCOUNT_OPENED", clientId, traceId, bizNo,
                "subject=" + subjectCode);
        return toResponse(account, false);
    }

    private AccountResponse doOpenInternalAccount(String clientId, String bizNo, String traceId,
                                                  String subjectCode, String digest) {
        LocalDateTime now = nowUtc();
        commandMapper.insert(commandRow(clientId, ACTION_INTERNAL_ACCOUNT_OPEN, bizNo, digest, null, now));

        SubjectEntity subject = requireActiveSubject(subjectCode, bizNo);
        AccountEntity account = newAccount(OWNER_BANK, null, PRODUCT_BANK_INTERNAL, subject, now);
        accountMapper.insert(account);
        accountEventMapper.insert(accountEvent(account.getAccountId(), "OPENED", null, STATUS_ACTIVE,
                clientId, "INTERNAL_ACCOUNT_OPENED", now));
        commandMapper.updateResultRef(clientId, ACTION_INTERNAL_ACCOUNT_OPEN, bizNo, account.getAccountId(), now);
        auditService.record("ACCOUNT", account.getAccountId(), "INTERNAL_ACCOUNT_OPENED", clientId, traceId, bizNo,
                "subject=" + subjectCode);
        return toResponse(account, false);
    }

    private SubjectEntity requireActiveSubject(String subjectCode, String bizNo) {
        SubjectEntity subject = subjectMapper.findById(subjectCode);
        if (subject == null || !STATUS_ACTIVE.equals(subject.getStatus())) {
            throw LedgerException.rejected("SUBJECT_NOT_AVAILABLE", "科目不存在或不可用: " + subjectCode, bizNo);
        }
        return subject;
    }

    private AccountEntity newAccount(String ownerType, String customerId, String productCode,
                                     SubjectEntity subject, LocalDateTime now) {
        AccountEntity account = new AccountEntity();
        account.setAccountId("ACC-" + UUID.randomUUID());
        account.setAccountNo(generateAccountNo());
        account.setOwnerType(ownerType);
        account.setCustomerId(customerId);
        account.setProductCode(productCode);
        account.setCurrency(CURRENCY_CNY);
        account.setSubjectCode(subject.getSubjectCode());
        account.setNormalSide(subject.getNormalSide());
        account.setBookFen(0L);
        account.setFrozenFen(0L);
        account.setStatus(STATUS_ACTIVE);
        account.setVersion(0L);
        account.setCreatedAt(now);
        account.setUpdatedAt(now);
        return account;
    }

    /** 合成账号：62 + 16 位随机数字（唯一约束兜底，碰撞时重试）。 */
    private String generateAccountNo() {
        StringBuilder sb = new StringBuilder("62");
        for (int i = 0; i < 16; i++) {
            sb.append(ACCOUNT_NO_RANDOM.nextInt(10));
        }
        return sb.toString();
    }

    private AccountResponse resolveReplayOrConflict(String clientId, String action, String bizNo,
                                                    String traceId, String digest) {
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
        AccountEntity account = accountMapper.findById(command.getResultRef());
        if (account == null) {
            throw new IllegalStateException("ledger_command result_ref 指向的账户不存在: " + command.getResultRef());
        }
        auditService.recordInNewTransaction("ACCOUNT", account.getAccountId(), "IDEMPOTENT_REPLAY",
                clientId, traceId, bizNo, null);
        return toResponse(account, true);
    }

    private LedgerCommandEntity commandRow(String clientId, String action, String bizNo, String digest,
                                           String resultRef, LocalDateTime now) {
        LedgerCommandEntity row = new LedgerCommandEntity();
        row.setClientId(clientId);
        row.setAction(action);
        row.setBizNo(bizNo);
        row.setRequestDigest(digest);
        row.setResultRef(resultRef);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        return row;
    }

    private AccountEventEntity accountEvent(String accountId, String eventType, String beforeStatus,
                                            String afterStatus, String operatorRef, String reason,
                                            LocalDateTime now) {
        AccountEventEntity event = new AccountEventEntity();
        event.setAccountId(accountId);
        event.setEventType(eventType);
        event.setBeforeStatus(beforeStatus);
        event.setAfterStatus(afterStatus);
        event.setOperatorRef(operatorRef);
        event.setReason(reason);
        event.setOccurredAt(now);
        return event;
    }

    private AccountResponse toResponse(AccountEntity account, boolean replayed) {
        long available = Math.subtractExact(account.getBookFen(), account.getFrozenFen());
        return new AccountResponse(
                account.getAccountId(),
                // 对外一律掩码展示（前 2 位 + 后 4 位）；完整合成账号只保留在 account 表内部，用 accountId 关联操作
                AccountNumbers.mask(account.getAccountNo()),
                account.getOwnerType(),
                account.getCustomerId(),
                account.getProductCode(),
                account.getCurrency(),
                account.getSubjectCode(),
                account.getNormalSide(),
                account.getBookFen(),
                account.getFrozenFen(),
                available,
                account.getStatus(),
                account.getVersion(),
                replayed,
                account.getCreatedAt().atOffset(ZoneOffset.UTC));
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
    }
}
