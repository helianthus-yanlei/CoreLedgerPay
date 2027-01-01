package com.example.bank.ledger.service;

import com.example.bank.ledger.api.dto.CustomerResponse;
import com.example.bank.ledger.domain.CustomerType;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.repository.CustomerMapper;
import com.example.bank.ledger.repository.LedgerCommandMapper;
import com.example.bank.ledger.repository.entity.CustomerEntity;
import com.example.bank.ledger.repository.entity.LedgerCommandEntity;
import com.example.bank.ledger.service.command.OpenCustomerCommand;
import com.example.bank.ledger.support.Digests;
import com.example.bank.ledger.support.JdbcErrors;
import com.example.bank.ledger.support.RequestIds;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * 客户建档与查询。
 *
 * <p>幂等：ledger_command 以 (clientId, CUSTOMER_OPEN, requestNo) 唯一，保存规范化请求指纹。
 * 相同内容重放返回原客户（replayed=true），不同内容返回 409 并写审计留痕。
 * 同类型同证件（凭证检索值）只建一份档案：不同 requestNo 复用已有客户。</p>
 */
@Service
public class CustomerService {

    public static final String ACTION_CUSTOMER_OPEN = "CUSTOMER_OPEN";
    private static final String ENTITY_CUSTOMER = "CUSTOMER";
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final int MAX_ATTEMPTS = 3;

    private final CustomerMapper customerMapper;
    private final LedgerCommandMapper commandMapper;
    private final AuditService auditService;
    private final SensitiveFieldService sensitiveFields;
    private final TransactionTemplate txTemplate;
    private final Clock clock;

    public CustomerService(CustomerMapper customerMapper, LedgerCommandMapper commandMapper, AuditService auditService,
                           SensitiveFieldService sensitiveFields,
                           PlatformTransactionManager transactionManager, Clock clock) {
        this.customerMapper = customerMapper;
        this.commandMapper = commandMapper;
        this.auditService = auditService;
        this.sensitiveFields = sensitiveFields;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public CustomerResponse openCustomer(OpenCustomerCommand cmd) {
        if (cmd == null) {
            throw LedgerException.invalid("客户建档命令不能为空", null);
        }
        String bizNo = RequestIds.requireBizNo(cmd.requestNo());
        String clientId = RequestIds.requireClientId(cmd.clientId(), bizNo);
        String traceId = RequestIds.requireTraceId(cmd.traceId());
        String type = parseCustomerType(cmd.customerType(), bizNo);
        String credentialRef = RequestIds.requireCredentialRef(cmd.credentialRef(), bizNo);

        // A05：敏感字段保护。启用时 customer 表只保存不可逆伪名（HMAC-SM3 派生），真实合成证件引用仅以 SM4-GCM 密文入库；
        // 历史客户（升级前 credential_ref 为原值）按旧查找值兼容复用并补写密文，不改写历史行。
        boolean crypto = sensitiveFields.cryptoEnabled();
        if (!crypto && sensitiveFields.cryptoRequired()) {
            throw new LedgerException(503, "CRYPTO_NOT_CONFIGURED", "敏感字段保护密钥未配置（需部署环境提供受保护密钥目录）", bizNo, false);
        }
        String legacyLookup = Digests.sha256Hex(type + "|" + credentialRef);
        String credentialForStorage = credentialRef;
        String credentialLookup = legacyLookup;
        if (crypto) {
            String blind = sensitiveFields.blindIndex(ENTITY_CUSTOMER, "credentialRef", credentialRef);
            credentialForStorage = "PRT-" + blind.substring(0, 40);
            credentialLookup = Digests.sha256Hex(type + "|" + credentialForStorage);
        }
        String digest = Digests.sha256Hex(ACTION_CUSTOMER_OPEN + "\n" + type + "\n" + credentialRef);
        final String storageRef = credentialForStorage;
        final String lookup = credentialLookup;
        final String legacy = legacyLookup;

        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                return txTemplate.execute(status ->
                        doOpenCustomer(clientId, bizNo, traceId, type, credentialRef, storageRef, lookup, legacy, crypto, digest));
            } catch (DataIntegrityViolationException e) {
                if (JdbcErrors.isDuplicateOn(e, "uk_customer_credential")) {
                    // 并发下另一事务已为同证件建立客户：重试本次事务，改为复用已有客户。
                    continue;
                }
                if (JdbcErrors.isLedgerCommandDuplicate(e)) {
                    CustomerResponse replay = resolveReplayOrConflict(clientId, bizNo, traceId, digest);
                    if (replay != null) {
                        return replay;
                    }
                    continue;
                }
                throw LedgerException.rejected("LEDGER_INTEGRITY_VIOLATION", "客户数据完整性约束拒绝，事务已回滚", bizNo);
            }
        }
        throw new LedgerException(409, "IDEMPOTENCY_CONTENTION", "并发请求冲突，请用原业务号重试", bizNo, true);
    }

    public CustomerResponse getCustomer(String customerId) {
        if (customerId == null || customerId.isBlank()) {
            throw LedgerException.invalid("customerId 不能为空", null);
        }
        CustomerEntity customer = customerMapper.findById(customerId);
        if (customer == null) {
            throw LedgerException.notFound("CUSTOMER_NOT_FOUND", "客户不存在: " + customerId);
        }
        return toResponse(customer, false);
    }

    private CustomerResponse doOpenCustomer(String clientId, String bizNo, String traceId, String type,
                                            String rawCredentialRef, String credentialForStorage, String credentialLookup,
                                            String legacyLookup, boolean crypto, String digest) {
        LocalDateTime now = nowUtc();
        commandMapper.insert(commandRow(clientId, ACTION_CUSTOMER_OPEN, bizNo, digest, null, now));

        CustomerEntity existing = customerMapper.findByCredential(type, credentialLookup);
        if (existing == null && crypto) {
            // 历史数据兼容：升级前客户以旧查找值（type|raw）存储
            existing = customerMapper.findByCredential(type, legacyLookup);
        }
        CustomerEntity customer;
        String auditAction;
        if (existing != null) {
            customer = existing;
            auditAction = "CUSTOMER_REUSED";
        } else {
            CustomerEntity entity = new CustomerEntity();
            entity.setCustomerId("CUS-" + UUID.randomUUID());
            entity.setCustomerType(type);
            entity.setCredentialRef(credentialForStorage);
            entity.setCredentialLookup(credentialLookup);
            entity.setStatus(STATUS_ACTIVE);
            entity.setCreatedAt(now);
            entity.setUpdatedAt(now);
            customerMapper.insert(entity);
            customer = entity;
            auditAction = "CUSTOMER_CREATED";
        }
        if (crypto) {
            // 同一事务：密文/掩码/盲索引与客户建档原子提交；重复提交按同记录字段 upsert
            sensitiveFields.protectAndStore(ENTITY_CUSTOMER, customer.getCustomerId(), "credentialRef", rawCredentialRef);
        }

        commandMapper.updateResultRef(clientId, ACTION_CUSTOMER_OPEN, bizNo, customer.getCustomerId(), now);
        auditService.record(ENTITY_CUSTOMER, customer.getCustomerId(), auditAction, clientId, traceId, bizNo, null);
        return toResponse(customer, false);
    }

    /**
     * 在事务回滚之后调用：读取已提交的幂等指令，按指纹判断重放或冲突；返回 null 表示让外层重试。
     */
    private CustomerResponse resolveReplayOrConflict(String clientId, String bizNo, String traceId, String digest) {
        LedgerCommandEntity command = commandMapper.find(clientId, ACTION_CUSTOMER_OPEN, bizNo);
        if (command == null) {
            return null;
        }
        if (!digest.equals(command.getRequestDigest())) {
            auditService.recordInNewTransaction("LEDGER_COMMAND", ACTION_CUSTOMER_OPEN + ":" + bizNo,
                    "IDEMPOTENCY_CONFLICT", clientId, traceId, bizNo, "request digest mismatch");
            throw LedgerException.conflict("同一业务号 " + bizNo + " 已受理不同内容的请求", bizNo);
        }
        if (command.getResultRef() == null) {
            return null;
        }
        CustomerEntity customer = customerMapper.findById(command.getResultRef());
        if (customer == null) {
            throw new IllegalStateException("ledger_command result_ref 指向的客户不存在: " + command.getResultRef());
        }
        auditService.recordInNewTransaction(ENTITY_CUSTOMER, customer.getCustomerId(), "IDEMPOTENT_REPLAY",
                clientId, traceId, bizNo, null);
        return toResponse(customer, true);
    }

    private String parseCustomerType(String value, String bizNo) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("customerType 不能为空", bizNo);
        }
        try {
            return CustomerType.valueOf(value).name();
        } catch (IllegalArgumentException e) {
            throw LedgerException.invalid("customerType 仅支持 PERSONAL 或 CORPORATE", bizNo);
        }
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

    private CustomerResponse toResponse(CustomerEntity entity, boolean replayed) {
        String mask = sensitiveFields.cryptoEnabled()
                ? sensitiveFields.maskFor(ENTITY_CUSTOMER, entity.getCustomerId(), "credentialRef") : null;
        return new CustomerResponse(
                entity.getCustomerId(),
                entity.getCustomerType(),
                entity.getStatus(),
                replayed,
                entity.getCreatedAt().atOffset(ZoneOffset.UTC),
                mask);
    }

    private LocalDateTime nowUtc() {
        return LocalDateTime.now(clock.withZone(ZoneOffset.UTC));
    }
}
