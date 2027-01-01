package com.example.bank.ledger.service;

import com.example.bank.ledger.api.dto.CashDtos.TransactionResponse;
import com.example.bank.ledger.api.dto.EntriesDtos.EntriesResponse;
import com.example.bank.ledger.api.dto.EntriesDtos.EntryItem;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.repository.AccountMapper;
import com.example.bank.ledger.repository.CashSlipMapper;
import com.example.bank.ledger.repository.JournalEntryMapper;
import com.example.bank.ledger.repository.JournalMapper;
import com.example.bank.ledger.repository.LedgerCommandMapper;
import com.example.bank.ledger.repository.entity.JournalEntity;
import com.example.bank.ledger.repository.entity.LedgerCommandEntity;
import com.example.bank.ledger.support.JdbcValues;
import com.example.bank.ledger.support.RequestIds;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 账务查询：账户流水分页（按 biz_date、journal_no、line_no 升序 + 稳定键集游标）与交易查单。
 *
 * <p>A03：交易查单以 {@code ledger_command(client_id, action=业务类型, biz_no)} 为唯一入口按调用方与业务类型精确匹配：
 * 仅返回属于该调用方、该业务类型的指令结果；不同调用方或不同业务类型的同号业务一律 404 TRANSACTION_NOT_FOUND，
 * 不误查、不串单、不泄露存在性。业务类型（type）必填：CASH_DEPOSIT、CASH_WITHDRAWAL、TRANSFER。</p>
 */
@Service
public class LedgerQueryService {

    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;
    private static final Set<String> SUPPORTED_TRANSACTION_TYPES = Set.of("CASH_DEPOSIT", "CASH_WITHDRAWAL", "TRANSFER");

    private final AccountMapper accountMapper;
    private final CashSlipMapper cashSlipMapper;
    private final JournalMapper journalMapper;
    private final JournalEntryMapper journalEntryMapper;
    private final LedgerCommandMapper commandMapper;

    public LedgerQueryService(AccountMapper accountMapper, CashSlipMapper cashSlipMapper,
                              JournalMapper journalMapper, JournalEntryMapper journalEntryMapper,
                              LedgerCommandMapper commandMapper) {
        this.accountMapper = accountMapper;
        this.cashSlipMapper = cashSlipMapper;
        this.journalMapper = journalMapper;
        this.journalEntryMapper = journalEntryMapper;
        this.commandMapper = commandMapper;
    }

    public EntriesResponse getEntries(String accountId, String fromDateRaw, String toDateRaw, String cursor, String limitRaw) {
        String accId = RequestIds.requireAccountId(accountId, null);
        if (accountMapper.findById(accId) == null) {
            throw LedgerException.notFound("ACCOUNT_NOT_FOUND", "账户不存在: " + accId);
        }
        LocalDate fromDate = parseDate(fromDateRaw, "fromDate");
        LocalDate toDate = parseDate(toDateRaw, "toDate");
        if (fromDate != null && toDate != null && fromDate.isAfter(toDate)) {
            throw LedgerException.invalid("fromDate 不能晚于 toDate", null);
        }
        int limit = parseLimit(limitRaw);
        Cursor parsed = parseCursor(cursor);

        // 稳定键集分页：严格按 (biz_date, journal_no, line_no) 升序，游标为上一页最后一条的三元组；
        // 新提交的分录只可能在游标之后出现（不会造成已读分录重复），同一游标的下一页结果确定。
        List<Map<String, Object>> rows = journalEntryMapper.findPageByAccount(accId, fromDate, toDate,
                parsed.bizDate, parsed.journalNo, parsed.lineNo, limit + 1);
        boolean hasMore = rows.size() > limit;
        List<Map<String, Object>> page = hasMore ? rows.subList(0, limit) : rows;

        List<EntryItem> entries = new ArrayList<>(page.size());
        for (Map<String, Object> row : page) {
            String side = (String) row.get("side");
            String normalSide = (String) row.get("normalSide");
            long amountFen = ((Number) row.get("amountFen")).longValue();
            int sign = ((Number) row.get("sign")).intValue();
            long effectFen = (side.equals(normalSide) ? amountFen : -amountFen) * sign;
            String journalType = (String) row.get("journalType");
            String bizNo = (String) row.get("bizNo");
            entries.add(new EntryItem(
                    (String) row.get("journalNo"),
                    ((Number) row.get("lineNo")).intValue(),
                    JdbcValues.date(row.get("bizDate")),
                    journalType,
                    bizNo,
                    journalType + ":" + bizNo,
                    side,
                    amountFen,
                    sign,
                    (String) row.get("currency"),
                    effectFen,
                    JdbcValues.dateTime(row.get("recordedAt")).atOffset(ZoneOffset.UTC)));
        }

        String nextCursor = null;
        if (hasMore && !page.isEmpty()) {
            Map<String, Object> last = page.get(page.size() - 1);
            String raw = JdbcValues.date(last.get("bizDate")) + "|" + last.get("journalNo") + "|" + last.get("lineNo");
            nextCursor = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        }
        return new EntriesResponse(accId, entries, nextCursor, hasMore);
    }

    /**
     * GET /v1/transactions/{bizNo}?type=...（X-Client-Id 限定调用方）。type 必填：
     * CASH_DEPOSIT / CASH_WITHDRAWAL 返回现金单据状态与交付解释；TRANSFER 返回行内转账处理结果与原凭证。
     * 指令按 (client_id, action=type, biz_no) 精确匹配（数据库排序规则大小写不敏感，与唯一键一致）。
     */
    public TransactionResponse getTransaction(String bizNoRaw, String typeRaw, String clientId) {
        String bizNo = RequestIds.requireBizNo(bizNoRaw);
        String type = typeRaw == null ? "" : typeRaw.trim();
        if (type.isEmpty()) {
            throw LedgerException.invalid("type 不能为空（仅支持 CASH_DEPOSIT、CASH_WITHDRAWAL、TRANSFER）", bizNo);
        }
        if (!SUPPORTED_TRANSACTION_TYPES.contains(type)) {
            throw LedgerException.invalid("type 仅支持 CASH_DEPOSIT、CASH_WITHDRAWAL、TRANSFER", bizNo);
        }
        String client = RequestIds.requireClientId(clientId, bizNo);

        // 按调用方 + 业务类型精确命中原指令：不同调用方或不同业务类型返回 404，不泄露存在性
        LedgerCommandEntity command = commandMapper.find(client, type, bizNo);
        if (command == null || command.getResultRef() == null) {
            throw LedgerException.notFound("TRANSACTION_NOT_FOUND", "交易不存在（按调用方与业务类型限定）: " + bizNo);
        }
        if ("TRANSFER".equals(type)) {
            JournalEntity journal = journalMapper.findByNo(command.getResultRef());
            if (journal == null || !TransferService.JOURNAL_TYPE_TRANSFER.equals(journal.getJournalType())) {
                throw new IllegalStateException("转账指令指向的凭证不存在: " + command.getResultRef());
            }
            return new TransactionResponse(
                    command.getBizNo(),
                    "TRANSFER",
                    "POSTED",
                    journal.getJournalNo(),
                    journal.getBizDate(),
                    null,
                    null,
                    false,
                    null,
                    "行内转账已记账完成（原凭证见 journalNo；红字冲正引用留给后续任务）",
                    null,
                    null);
        }
        Map<String, Object> slip = cashSlipMapper.findBySlipNo(command.getResultRef());
        if (slip == null) {
            throw new IllegalStateException("现金单据不存在: " + command.getResultRef());
        }
        String expectedSlipType = "CASH_DEPOSIT".equals(type) ? "DEPOSIT" : "WITHDRAWAL";
        if (!expectedSlipType.equals(slip.get("slipType")) || !client.equalsIgnoreCase((String) slip.get("clientId"))) {
            throw LedgerException.notFound("TRANSACTION_NOT_FOUND", "交易不存在（按调用方与业务类型限定）: " + bizNo);
        }
        String deliveryState = (String) slip.get("deliveryState");
        return new TransactionResponse(
                command.getBizNo(),
                type,
                (String) slip.get("status"),
                (String) slip.get("journalNo"),
                JdbcValues.date(slip.get("bizDate")),
                deliveryState,
                (String) slip.get("deliveryConfirmedRef"),
                "UNKNOWN".equals(deliveryState),
                (String) slip.get("discrepancyId"),
                CashService.deliveryExplanation(deliveryState),
                null,
                null);
    }

    private LocalDate parseDate(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (RuntimeException e) {
            throw LedgerException.invalid(field + " 必须为 YYYY-MM-DD 格式", null);
        }
    }

    private int parseLimit(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_LIMIT;
        }
        int limit;
        try {
            limit = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw LedgerException.invalid("limit 必须为整数", null);
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            throw LedgerException.invalid("limit 必须在 1 到 " + MAX_LIMIT + " 之间", null);
        }
        return limit;
    }

    private Cursor parseCursor(String raw) {
        if (raw == null || raw.isBlank()) {
            return new Cursor(null, null, null);
        }
        String decoded;
        try {
            decoded = new String(Base64.getUrlDecoder().decode(raw.trim()), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new LedgerException(400, "INVALID_CURSOR", "分页游标非法", null, false);
        }
        String[] parts = decoded.split("\\|", -1);
        if (parts.length != 3 || parts[1].isBlank()) {
            throw new LedgerException(400, "INVALID_CURSOR", "分页游标非法", null, false);
        }
        try {
            LocalDate bizDate = LocalDate.parse(parts[0]);
            int lineNo = Integer.parseInt(parts[2]);
            if (lineNo < 1) {
                throw new IllegalArgumentException("lineNo");
            }
            return new Cursor(bizDate, parts[1], lineNo);
        } catch (RuntimeException e) {
            throw new LedgerException(400, "INVALID_CURSOR", "分页游标非法", null, false);
        }
    }

    private record Cursor(LocalDate bizDate, String journalNo, Integer lineNo) {
    }
}
