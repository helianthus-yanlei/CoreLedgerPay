package com.example.bank.ledger.api.dto;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/** A02 账户流水查询 HTTP 契约。 */
public final class EntriesDtos {

    private EntriesDtos() {
    }

    public record EntriesResponse(String accountId, List<EntryItem> entries, String nextCursor, boolean hasMore) {
    }

    /** effectFen 为分录对本账户账面余额的有符号影响（方向与科目余额方向一致为 +，否则为 −，再乘 sign）。 */
    public record EntryItem(String journalNo, int lineNo, LocalDate bizDate, String journalType, String bizNo,
                            String summary, String side, long amountFen, int sign, String currency,
                            long effectFen, OffsetDateTime recordedAt) {
    }
}
