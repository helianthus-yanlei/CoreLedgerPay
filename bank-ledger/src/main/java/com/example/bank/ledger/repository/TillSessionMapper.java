package com.example.bank.ledger.repository;

import org.apache.ibatis.annotations.Param;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Map;

/** till_session 表 Mapper（A02 钱箱班次）。 */
public interface TillSessionMapper {

    int insert(@Param("sessionId") String sessionId, @Param("tillId") String tillId,
               @Param("tellerRef") String tellerRef, @Param("bizDate") LocalDate bizDate,
               @Param("status") String status, @Param("openedAt") LocalDateTime openedAt);

    Map<String, Object> findById(@Param("sessionId") String sessionId);

    Map<String, Object> lockById(@Param("sessionId") String sessionId);

    Map<String, Object> findOpenByTillId(@Param("tillId") String tillId);

    int close(@Param("sessionId") String sessionId, @Param("closedAt") LocalDateTime closedAt,
              @Param("countedFen") long countedFen, @Param("bookFen") long bookFen,
              @Param("differenceFen") long differenceFen);
}
