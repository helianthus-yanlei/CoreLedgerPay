package com.example.bank.ledger.repository;

import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** till_discrepancy 表 Mapper（待处理差错记录，只追加）。 */
public interface TillDiscrepancyMapper {

    int insert(@Param("discrepancyId") String discrepancyId, @Param("kind") String kind,
               @Param("status") String status, @Param("tillId") String tillId,
               @Param("sessionId") String sessionId, @Param("slipNo") String slipNo,
               @Param("countId") String countId, @Param("amountFen") long amountFen,
               @Param("detail") String detail, @Param("createdAt") LocalDateTime createdAt);

    Map<String, Object> findById(@Param("discrepancyId") String discrepancyId);

    Map<String, Object> findBySlipNo(@Param("slipNo") String slipNo);

    Map<String, Object> findByCountId(@Param("countId") String countId);

    /**
     * 查询与某账户现金单据关联的待处理差错（销户时核对本地证据）。
     * till_discrepancy 为只追加表（运行账号仅 SELECT/INSERT，不授予 UPDATE/LOCK），因此不加 FOR UPDATE；
     * 调用方必须先锁定该账户的 cash_slip 行（交付不明差错的写入在同一事务内先锁 cash_slip），由此实现串行一致。
     */
    List<Map<String, Object>> findPendingByAccountId(@Param("accountId") String accountId);
}
