package com.example.bank.ledger.repository;

import org.apache.ibatis.annotations.Param;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** cash_slip 表 Mapper（A02 柜面现金存取单据）。 */
public interface CashSlipMapper {

    int insert(@Param("slipNo") String slipNo, @Param("slipType") String slipType,
               @Param("sessionId") String sessionId, @Param("tillId") String tillId,
               @Param("accountId") String accountId, @Param("amountFen") long amountFen,
               @Param("currency") String currency, @Param("bizDate") LocalDate bizDate,
               @Param("authorizationRef") String authorizationRef, @Param("status") String status,
               @Param("deliveryState") String deliveryState, @Param("deliveryConfirmedRef") String deliveryConfirmedRef,
               @Param("journalNo") String journalNo, @Param("clientId") String clientId,
               @Param("createdAt") LocalDateTime createdAt, @Param("updatedAt") LocalDateTime updatedAt);

    Map<String, Object> findBySlipNo(@Param("slipNo") String slipNo);

    Map<String, Object> lockBySlipNo(@Param("slipNo") String slipNo);

    int updateDelivery(@Param("slipNo") String slipNo, @Param("deliveryState") String deliveryState,
                       @Param("deliveryConfirmedRef") String deliveryConfirmedRef,
                       @Param("discrepancyId") String discrepancyId,
                       @Param("expectedVersion") long expectedVersion, @Param("updatedAt") LocalDateTime updatedAt);

    /** 锁定某班次的全部现金单据（关班时核对是否存在未完成交付的 PENDING 单据）。 */
    List<Map<String, Object>> lockBySessionId(@Param("sessionId") String sessionId);

    /** 锁定某账户的全部现金单据（销户时核对本地未完结取款/交付不明证据）。 */
    List<Map<String, Object>> lockByAccountId(@Param("accountId") String accountId);
}
