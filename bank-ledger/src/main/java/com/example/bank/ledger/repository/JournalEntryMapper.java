package com.example.bank.ledger.repository;

import com.example.bank.ledger.repository.entity.JournalEntryEntity;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** journal_entry 表 Mapper（SQL 见 resources/mapper/JournalEntryMapper.xml）。 */
public interface JournalEntryMapper {

    int insert(JournalEntryEntity entity);

    List<JournalEntryEntity> findByJournalNo(@Param("journalNo") String journalNo);

    /**
     * 账户流水分页（A02）：按 (biz_date, journal_no, line_no) 升序，游标为上一页最后一条的三元组；
     * 调用方传 limit+1 判断 hasMore。
     */
    List<Map<String, Object>> findPageByAccount(@Param("accountId") String accountId,
                                                @Param("fromDate") LocalDate fromDate,
                                                @Param("toDate") LocalDate toDate,
                                                @Param("cursorBizDate") LocalDate cursorBizDate,
                                                @Param("cursorJournalNo") String cursorJournalNo,
                                                @Param("cursorLineNo") Integer cursorLineNo,
                                                @Param("limit") int limit);
}
