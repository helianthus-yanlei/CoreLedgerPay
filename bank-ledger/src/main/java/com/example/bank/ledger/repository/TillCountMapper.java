package com.example.bank.ledger.repository;

import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.Map;

/** till_count 表 Mapper（实盘盘点记录，只追加）。 */
public interface TillCountMapper {

    int insert(@Param("countId") String countId, @Param("sessionId") String sessionId,
               @Param("tillId") String tillId, @Param("countedFen") long countedFen,
               @Param("bookFen") long bookFen, @Param("differenceFen") long differenceFen,
               @Param("requestNo") String requestNo, @Param("createdAt") LocalDateTime createdAt);

    Map<String, Object> findById(@Param("countId") String countId);

    Map<String, Object> findBySessionId(@Param("sessionId") String sessionId);
}
