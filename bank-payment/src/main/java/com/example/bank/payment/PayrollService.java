package com.example.bank.payment;

import com.example.bank.contracts.PayrollProtocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Set;

/**
 * A06 acceptance/query service. It accepts only approved+unpaid instructions, verifies payer account scope,
 * persists through the RocketMQ local transaction, and reports item-derived progress without ever claiming PAID.
 */
@Service
public class PayrollService {
    private static final Logger log = LoggerFactory.getLogger(PayrollService.class);
    private static final Set<String> ITEM_STATUS_FILTERS = Set.of("ACCEPTED", "PENDING_PAYMENT");
    private final PayrollRepository repo;
    private final UpstreamPayrollAdapter adapter;
    private final PayrollTransport transport;
    private final LedgerAccountClient ledger;
    private final PayrollProperties props;
    private final Clock clock;

    @Autowired
    public PayrollService(PayrollRepository repo, UpstreamPayrollAdapter adapter, PayrollTransport transport,
                          LedgerAccountClient ledger, PayrollProperties props) {
        this(repo, adapter, transport, ledger, props, Clock.systemUTC());
    }

    PayrollService(PayrollRepository repo, UpstreamPayrollAdapter adapter, PayrollTransport transport,
                   LedgerAccountClient ledger, PayrollProperties props, Clock clock) {
        this.repo = repo;
        this.adapter = adapter;
        this.transport = transport;
        this.ledger = ledger;
        this.props = props;
        this.clock = clock;
    }

    public PayrollDtos.PayrollBatchResponse accept(byte[] body, PayrollIdentity identity, String bearerToken, String traceId) {
        requireIdentity(identity);
        UpstreamPayrollAdapter.UpstreamBatch batch = adapter.parse(body);
        switch (batch.classification()) {
            case NOT_APPROVED -> throw new PaymentException(422, "UPSTREAM_NOT_APPROVED",
                    "仅受理已审批的上游付款指令，未写入批次", false);
            case ALREADY_PAID -> throw new PaymentException(409, "UPSTREAM_ALREADY_PAID",
                    "上游已付款记录仅供核对，不生成代发批次或待付款任务", false);
            case PAYMENT_STATUS_UNCONFIRMED -> throw new PaymentException(409, "UPSTREAM_PAYMENT_STATUS_UNCONFIRMED",
                    "上游付款状态未确认，不能按未付款受理", false);
            case PAYABLE -> { }
        }
        if (!identity.hasAccount(batch.payerAccountId())) {
            throw new PaymentException(403, "PAYER_ACCOUNT_NOT_AUTHORIZED", "付款账户不在可信身份的账户授权范围内", false);
        }
        String fingerprint = PayrollFingerprint.of(batch);
        String batchNo = PayrollProtocol.batchNo(identity.tenantId(), batch.clientBatchNo());
        var existing = repo.findByClient(identity.tenantId(), batch.clientBatchNo());
        if (existing.isPresent()) {
            PayrollRepository.BatchRecord old = existing.get();
            if (old.fingerprint().equals(fingerprint) && old.batchNo().equals(batchNo)) {
                return toResponse(old, true);
            }
            throw new PaymentException(409, "IDEMPOTENCY_CONFLICT",
                    "同一 clientBatchNo 的业务内容与已受理记录不一致", false);
        }
        Set<String> used = repo.findExistingItemNos(identity.tenantId(),
                batch.items().stream().map(UpstreamPayrollAdapter.Item::clientItemNo).toList());
        if (!used.isEmpty()) {
            throw new PaymentException(409, "ITEM_ALREADY_USED",
                    "明细号在该企业范围内已使用；换批次重提也必须复用原批次", false);
        }
        LedgerAccountClient.AccountSnapshot account = ledger.getAccount(bearerToken, batch.payerAccountId());
        if (!account.accountId().equals(batch.payerAccountId()) || !batch.currency().equals(account.currency())) {
            throw new PaymentException(422, "PAYER_ACCOUNT_CURRENCY_MISMATCH", "付款账户币种与批次币种不一致", false);
        }
        if (account.status() != null && !"ACTIVE".equals(account.status())) {
            throw new PaymentException(422, "PAYER_ACCOUNT_NOT_ACTIVE", "付款账户状态不能受理新代发批次", false);
        }
        Instant now = clock.instant();
        PayrollAcceptanceContext ctx = new PayrollAcceptanceContext(batch, identity.tenantId(), fingerprint, traceId, now);
        int delay = props.getTest().getDelayBeforeSendMs();
        if (delay > 0) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new PaymentException(503, "ACCEPTANCE_INTERRUPTED", "代发受理被中断，结果未知", true);
            }
        }
        PayrollTxOutcome outcome = transport.sendInTransaction(ctx);
        if (outcome == PayrollTxOutcome.REJECTED) {
            String code = ctx.rejectCode() == null ? "IDEMPOTENCY_CONFLICT" : ctx.rejectCode();
            String message = ctx.rejectMessage() == null ? "代发批次事务明确回滚" : ctx.rejectMessage();
            throw new PaymentException(409, code, message, false);
        }
        if (outcome == PayrollTxOutcome.UNKNOWN || outcome == null) {
            log.warn("payroll acceptance result unknown tenant={} clientBatchNo={} traceId={}",
                    identity.tenantId(), batch.clientBatchNo(), traceId);
            throw new PaymentException(503, "ACCEPTANCE_RESULT_UNKNOWN",
                    "受理结果暂未确定；请保留原 clientBatchNo、更换 Idempotency-Key 后按原请求重试或查询", true);
        }
        PayrollRepository.BatchRecord row = repo.findByNo(identity.tenantId(), batchNo)
                .orElseThrow(() -> new PaymentException(503, "ACCEPTANCE_RESULT_UNKNOWN",
                        "本地事务结果暂不可读取，请按原业务号重试", true));
        return toResponse(row, outcome == PayrollTxOutcome.REPLAYED);
    }

    public PayrollDtos.PayrollBatchResponse getBatch(String tenantId, String batchNo) {
        if (tenantId == null || tenantId.isBlank() || batchNo == null || batchNo.isBlank()) {
            throw new PaymentException(400, "INVALID_REQUEST", "租户或批次号非法", false);
        }
        PayrollRepository.BatchRecord row = repo.findByNo(tenantId, batchNo)
                .orElseThrow(() -> new PaymentException(404, "PAYROLL_BATCH_NOT_FOUND", "批次不存在或无权访问", false));
        return toResponse(row, false);
    }

    public PayrollDtos.PayrollItemsResponse getItems(String tenantId, String batchNo, String cursor, Integer limit,
                                                      String status) {
        PayrollRepository.BatchRecord row = repo.findByNo(tenantId, batchNo)
                .orElseThrow(() -> new PaymentException(404, "PAYROLL_BATCH_NOT_FOUND", "批次不存在或无权访问", false));
        int pageSize = limit == null ? 50 : limit;
        if (pageSize < 1 || pageSize > 200) {
            throw new PaymentException(400, "INVALID_REQUEST", "limit 必须在 1..200 之间", false);
        }
        String state = status == null || status.isBlank() ? null : status;
        if (state != null && !ITEM_STATUS_FILTERS.contains(state)) {
            throw new PaymentException(400, "INVALID_REQUEST", "status 仅支持 ACCEPTED 或 PENDING_PAYMENT", false);
        }
        Long after = decodeCursor(cursor);
        List<PayrollRepository.ItemPageRow> rows = repo.findItemsPage(row.id(), tenantId, after, pageSize, state);
        boolean hasMore = rows.size() > pageSize;
        List<PayrollRepository.ItemPageRow> page = hasMore ? rows.subList(0, pageSize) : rows;
        List<PayrollDtos.PayrollItemView> views = page.stream().map(PayrollRepository.ItemPageRow::view).toList();
        String next = hasMore ? encodeCursor(page.get(page.size() - 1).id()) : null;
        return new PayrollDtos.PayrollItemsResponse(row.batchNo(), views, next, hasMore, pageSize, state);
    }

    private void requireIdentity(PayrollIdentity identity) {
        if (identity == null || identity.principalId() == null || identity.tenantId() == null) {
            throw new PaymentException(401, "UNAUTHENTICATED", "缺少可信身份", false);
        }
        if (!identity.hasRole("ENTERPRISE_OPERATOR")) {
            throw new PaymentException(403, "ACCESS_DENIED", "仅企业操作员可提交或查询代发批次", false);
        }
    }

    private PayrollDtos.PayrollBatchResponse toResponse(PayrollRepository.BatchRecord row, boolean replayed) {
        PayrollRepository.ItemCounts counts = repo.itemCounts(row.id());
        int tasks = repo.countTasks(row.id());
        int pendingDistribution = counts.acceptedCount();
        int pendingPayment = counts.pendingPaymentCount();
        int accepted = counts.totalCount();
        return new PayrollDtos.PayrollBatchResponse(row.batchNo(), row.clientBatchNo(), row.status(),
                row.distributionStatus(), counts.totalCount(), counts.totalFen(), row.currency(),
                accepted, tasks, pendingDistribution, pendingPayment, 0, 0, 0, replayed,
                "/v1/payroll-batches/" + row.batchNo(), "/v1/payroll-batches/" + row.batchNo() + "/items",
                OffsetDateTime.ofInstant(row.createdAt(), ZoneOffset.UTC),
                OffsetDateTime.ofInstant(row.updatedAt(), ZoneOffset.UTC));
    }

    private static String encodeCursor(long id) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(("v1:" + id).getBytes(StandardCharsets.UTF_8));
    }

    private static Long decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) return null;
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (!decoded.startsWith("v1:")) throw new IllegalArgumentException();
            long id = Long.parseLong(decoded.substring(3));
            if (id < 0) throw new IllegalArgumentException();
            return id;
        } catch (Exception e) {
            throw new PaymentException(400, "INVALID_REQUEST", "cursor 非法", false);
        }
    }
}
