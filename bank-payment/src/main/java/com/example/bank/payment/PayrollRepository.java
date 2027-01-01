package com.example.bank.payment;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.HashSet;
import java.util.Map;

/** Payment-owned JDBC persistence. All batch progress is derived from unique item/task rows. */
@Repository
public class PayrollRepository {

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;

    public PayrollRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
    }

    private static LocalDateTime ts(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant instant(LocalDateTime t) {
        return t == null ? null : t.toInstant(ZoneOffset.UTC);
    }

    private static final RowMapper<BatchRecord> BATCH = (rs, rowNum) -> new BatchRecord(
            rs.getLong("id"), rs.getString("batch_no"), rs.getString("tenant_id"), rs.getString("client_batch_no"),
            rs.getString("payer_account_id"), rs.getString("currency"), rs.getInt("total_count"), rs.getLong("total_fen"),
            rs.getString("request_fingerprint"), rs.getString("business_key"), rs.getString("status"),
            rs.getString("distribution_status"), rs.getInt("distributed_count"), rs.getInt("redelivery_count"),
            instant(rs.getObject("last_redelivery_at", LocalDateTime.class)),
            instant(rs.getObject("created_at", LocalDateTime.class)),
            instant(rs.getObject("updated_at", LocalDateTime.class)), rs.getLong("version"));

    private static final RowMapper<ItemRecord> ITEM = (rs, rowNum) -> new ItemRecord(
            rs.getLong("id"), rs.getLong("batch_id"), rs.getString("tenant_id"), rs.getString("client_item_no"),
            rs.getString("payee_ref"), rs.getString("payee_ref_mask"), rs.getLong("amount_fen"), rs.getString("currency"),
            rs.getString("status"));

    public Optional<BatchRecord> findByClient(String tenantId, String clientBatchNo) {
        return jdbc.query("SELECT * FROM payroll_batch WHERE tenant_id=? AND client_batch_no=?",
                BATCH, tenantId, clientBatchNo).stream().findFirst();
    }

    public Optional<BatchRecord> lockByClient(String tenantId, String clientBatchNo) {
        return jdbc.query("SELECT * FROM payroll_batch WHERE tenant_id=? AND client_batch_no=? FOR UPDATE",
                BATCH, tenantId, clientBatchNo).stream().findFirst();
    }

    public Optional<BatchRecord> findByNo(String tenantId, String batchNo) {
        return jdbc.query("SELECT * FROM payroll_batch WHERE tenant_id=? AND batch_no=?",
                BATCH, tenantId, batchNo).stream().findFirst();
    }

    public Optional<BatchRecord> findById(long id) {
        return jdbc.query("SELECT * FROM payroll_batch WHERE id=?", BATCH, id).stream().findFirst();
    }

    public Optional<BatchRecord> findByBusinessKey(String businessKey) {
        return jdbc.query("SELECT * FROM payroll_batch WHERE business_key=?", BATCH, businessKey).stream().findFirst();
    }

    public Optional<BatchRecord> lockByBusinessKey(String businessKey) {
        return jdbc.query("SELECT * FROM payroll_batch WHERE business_key=? FOR UPDATE", BATCH, businessKey)
                .stream().findFirst();
    }

    public boolean existsBatchByBusinessKey(String businessKey) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM payroll_batch WHERE business_key=?", Integer.class, businessKey);
        return n != null && n > 0;
    }

    public Set<String> findExistingItemNos(String tenantId, Collection<String> itemNos) {
        if (itemNos == null || itemNos.isEmpty()) return Set.of();
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("tenant", tenantId).addValue("nos", itemNos);
        return new HashSet<>(named.queryForList(
                "SELECT client_item_no FROM payroll_item WHERE tenant_id=:tenant AND client_item_no IN (:nos)",
                p, String.class));
    }

    public long insertBatch(PayrollAcceptanceContext context, Instant now) {
        UpstreamPayrollAdapter.UpstreamBatch b = context.getBatch();
        String sql = "INSERT INTO payroll_batch (batch_no, tenant_id, client_batch_no, payer_account_id, currency, " +
                "total_count, total_fen, request_fingerprint, business_key, status, distribution_status, distributed_count, " +
                "redelivery_count, created_at, updated_at, version) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0)";
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            int i = 1;
            ps.setString(i++, context.getBatchNo());
            ps.setString(i++, context.getTenantId());
            ps.setString(i++, b.clientBatchNo());
            ps.setString(i++, b.payerAccountId());
            ps.setString(i++, b.currency());
            ps.setInt(i++, b.totalCount());
            ps.setLong(i++, b.totalFen());
            ps.setString(i++, context.getFingerprint());
            ps.setString(i++, context.getBusinessKey());
            ps.setString(i++, "ACCEPTED");
            ps.setString(i++, "PENDING");
            ps.setInt(i++, 0);
            ps.setInt(i++, 0);
            ps.setObject(i++, ts(now));
            ps.setObject(i, ts(now));
            return ps;
        }, keys);
        Number key = keys.getKey();
        if (key == null) throw new IllegalStateException("payroll batch generated key missing");
        return key.longValue();
    }

    public void insertItems(long batchId, String tenantId, UpstreamPayrollAdapter.UpstreamBatch batch, Instant now) {
        String sql = "INSERT INTO payroll_item (batch_id, tenant_id, client_item_no, payee_ref, payee_ref_mask, amount_fen, " +
                "currency, status, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?)";
        LocalDateTime t = ts(now);
        List<Object[]> args = new ArrayList<>(batch.items().size());
        for (UpstreamPayrollAdapter.Item item : batch.items()) {
            args.add(new Object[]{batchId, tenantId, item.clientItemNo(), item.payeeRef(), item.payeeRefMask(),
                    item.amountFen(), batch.currency(), "ACCEPTED", t, t});
        }
        jdbc.batchUpdate(sql, args);
    }

    public void insertDecision(String transactionId, String producerGroup, String businessKey, String state,
                               String batchNo, String fingerprint, Instant now) {
        LocalDateTime t = ts(now);
        jdbc.update("INSERT INTO payroll_tx_decision (transaction_id, producer_group, business_key, state, batch_no, " +
                        "request_fingerprint, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?)",
                transactionId, producerGroup, businessKey, state, batchNo, fingerprint, t, t);
    }

    public Optional<DecisionRecord> findDecision(String transactionId, String producerGroup) {
        return jdbc.query("SELECT * FROM payroll_tx_decision WHERE transaction_id=? AND producer_group=?",
                (rs, n) -> new DecisionRecord(rs.getLong("id"), rs.getString("transaction_id"),
                        rs.getString("producer_group"), rs.getString("business_key"), rs.getString("state"),
                        rs.getString("batch_no"), rs.getString("request_fingerprint")),
                transactionId, producerGroup).stream().findFirst();
    }

    public void insertCheckLog(String transactionId, String producerGroup, String businessKey, String observed,
                               String result, String reason, Instant now) {
        jdbc.update("INSERT INTO payroll_tx_check_log (transaction_id, producer_group, business_key, observed_state, " +
                        "result_state, reason, checked_at) VALUES (?,?,?,?,?,?,?)",
                transactionId, producerGroup, businessKey, observed, result, reason, ts(now));
    }

    public List<Long> findItemIds(long batchId) {
        return jdbc.queryForList("SELECT id FROM payroll_item WHERE batch_id=? ORDER BY id", Long.class, batchId);
    }

    public Optional<ItemRecord> lockItem(long itemId) {
        return jdbc.query("SELECT * FROM payroll_item WHERE id=? FOR UPDATE", ITEM, itemId).stream().findFirst();
    }

    public int insertTaskIfAbsent(ItemRecord item, String taskNo, Instant now) {
        LocalDateTime t = ts(now);
        return jdbc.update("INSERT IGNORE INTO payroll_payment_task (task_no, tenant_id, batch_id, item_id, amount_fen, " +
                        "currency, payee_ref_mask, status, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
                taskNo, item.tenantId(), item.batchId(), item.id(), item.amountFen(), item.currency(),
                item.payeeRefMask(), "PENDING_PAYMENT", t, t);
    }

    public int markItemPendingPayment(long itemId, Instant now) {
        return jdbc.update("UPDATE payroll_item SET status='PENDING_PAYMENT', updated_at=? WHERE id=? AND status='ACCEPTED'",
                ts(now), itemId);
    }

    public int countItems(long batchId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM payroll_item WHERE batch_id=?", Integer.class, batchId);
        return n == null ? 0 : n;
    }

    public int countTasks(long batchId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM payroll_payment_task WHERE batch_id=?", Integer.class, batchId);
        return n == null ? 0 : n;
    }

    public void refreshProgress(long batchId, Instant now) {
        int items = countItems(batchId);
        int tasks = countTasks(batchId);
        boolean complete = items > 0 && tasks == items;
        jdbc.update("UPDATE payroll_batch SET distributed_count=?, distribution_status=?, status=?, updated_at=?, " +
                        "version=version+1 WHERE id=?",
                tasks, complete ? "DISTRIBUTED" : "DISTRIBUTING", complete ? "PENDING_PAYMENT" : "DISTRIBUTING",
                ts(now), batchId);
    }

    public boolean inboxExists(String consumerGroup, String businessKey) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM payroll_inbox WHERE consumer_group=? AND business_key=?",
                Integer.class, consumerGroup, businessKey);
        return n != null && n > 0;
    }

    public int insertInboxIfAbsent(String consumerGroup, String businessKey, String batchNo, String eventType,
                                   String messageId, Instant now) {
        LocalDateTime t = ts(now);
        return jdbc.update("INSERT IGNORE INTO payroll_inbox (consumer_group, business_key, batch_no, event_type, " +
                        "message_id, outcome, attempts, first_consumed_at, last_consumed_at) VALUES (?,?,?,?,?,?,1,?,?)",
                consumerGroup, businessKey, batchNo, eventType, messageId, "DISTRIBUTED", t, t);
    }

    public void recordDuplicateInboxAttempt(String consumerGroup, String businessKey, Instant now) {
        jdbc.update("UPDATE payroll_inbox SET attempts=attempts+1, last_consumed_at=? WHERE consumer_group=? AND business_key=?",
                ts(now), consumerGroup, businessKey);
    }

    public List<Long> lockStaleIds(Instant cutoff, int limit) {
        return jdbc.queryForList("SELECT id FROM payroll_batch WHERE distribution_status<>'DISTRIBUTED' " +
                        "AND updated_at<=? AND (last_redelivery_at IS NULL OR last_redelivery_at<=?) " +
                        "ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED",
                Long.class, ts(cutoff), ts(cutoff), limit);
    }

    public int claimRedelivery(long batchId, Instant now) {
        return jdbc.update("UPDATE payroll_batch SET last_redelivery_at=?, redelivery_count=redelivery_count+1, " +
                        "version=version+1 WHERE id=? AND distribution_status<>'DISTRIBUTED'", ts(now), batchId);
    }

    public ItemCounts itemCounts(long batchId) {
        return jdbc.queryForObject("SELECT COUNT(*) AS c, COALESCE(SUM(amount_fen),0) AS s, " +
                        "COALESCE(SUM(status='ACCEPTED'),0) AS a, COALESCE(SUM(status='PENDING_PAYMENT'),0) AS p " +
                        "FROM payroll_item WHERE batch_id=?",
                (rs, n) -> new ItemCounts(rs.getInt("c"), rs.getLong("s"), rs.getInt("a"), rs.getInt("p")), batchId);
    }

    public List<ItemPageRow> findItemsPage(long batchId, String tenantId, Long afterId, int limit, String status) {
        StringBuilder sql = new StringBuilder("SELECT * FROM payroll_item WHERE batch_id=? AND tenant_id=?");
        List<Object> args = new ArrayList<>();
        args.add(batchId);
        args.add(tenantId);
        if (status != null) {
            sql.append(" AND status=?");
            args.add(status);
        }
        if (afterId != null) {
            sql.append(" AND id>?");
            args.add(afterId);
        }
        sql.append(" ORDER BY id ASC LIMIT ?");
        args.add(limit + 1);
        return jdbc.query(sql.toString(), (rs, n) -> new ItemPageRow(rs.getLong("id"),
                new PayrollDtos.PayrollItemView(rs.getString("client_item_no"), rs.getString("status"),
                        rs.getLong("amount_fen"), rs.getString("currency"), rs.getString("payee_ref_mask"), null, null)),
                args.toArray());
    }

    public record BatchRecord(long id, String batchNo, String tenantId, String clientBatchNo, String payerAccountId,
                              String currency, int totalCount, long totalFen, String fingerprint, String businessKey,
                              String status, String distributionStatus, int distributedCount, int redeliveryCount,
                              Instant lastRedeliveryAt, Instant createdAt, Instant updatedAt, long version) {
    }

    public record ItemRecord(long id, long batchId, String tenantId, String clientItemNo, String payeeRef,
                             String payeeRefMask, long amountFen, String currency, String status) {
    }

    public record DecisionRecord(long id, String transactionId, String producerGroup, String businessKey,
                                 String state, String batchNo, String fingerprint) {
    }

    public record ItemCounts(int totalCount, long totalFen, int acceptedCount, int pendingPaymentCount) {
    }

    public record ItemPageRow(long id, PayrollDtos.PayrollItemView view) {
    }
}
