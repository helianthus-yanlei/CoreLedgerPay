package com.example.bank.ledger.repository;

import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.Map;

/** fund_hold 表 Mapper（A02 人工冻结当前态）。 */
public interface FundHoldMapper {

    int insert(@Param("holdNo") String holdNo, @Param("accountId") String accountId,
               @Param("amountFen") long amountFen, @Param("currency") String currency,
               @Param("holdType") String holdType, @Param("reason") String reason,
               @Param("approvalRef") String approvalRef, @Param("state") String state,
               @Param("createdAt") LocalDateTime createdAt, @Param("updatedAt") LocalDateTime updatedAt);

    Map<String, Object> findByHoldNo(@Param("holdNo") String holdNo);

    Map<String, Object> lockByHoldNo(@Param("holdNo") String holdNo);

    int updateState(@Param("holdNo") String holdNo, @Param("state") String state,
                    @Param("expectedVersion") long expectedVersion, @Param("updatedAt") LocalDateTime updatedAt);

    int countActiveByAccount(@Param("accountId") String accountId);
}
