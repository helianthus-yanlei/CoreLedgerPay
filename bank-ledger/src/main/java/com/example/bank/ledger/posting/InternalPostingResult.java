package com.example.bank.ledger.posting;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/** 内部记账结果：凭证号、业务号、凭证类型、业务日、traceId、入账时间（UTC 偏移）、是否幂等重放、分录。 */
public record InternalPostingResult(
        String journalNo,
        String bizNo,
        String journalType,
        LocalDate bizDate,
        String traceId,
        OffsetDateTime recordedAt,
        boolean replayed,
        List<PostedEntry> entries) {
}
