package com.example.bank.ledger.repository;

import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.Map;

/** teller_till 表 Mapper（A02 柜员钱箱）。 */
public interface TellerTillMapper {

    int insert(@Param("tillId") String tillId, @Param("tellerRef") String tellerRef,
               @Param("currency") String currency, @Param("cashAccountId") String cashAccountId,
               @Param("status") String status, @Param("createdAt") LocalDateTime createdAt,
               @Param("updatedAt") LocalDateTime updatedAt);

    Map<String, Object> findById(@Param("tillId") String tillId);

    Map<String, Object> lockById(@Param("tillId") String tillId);
}
