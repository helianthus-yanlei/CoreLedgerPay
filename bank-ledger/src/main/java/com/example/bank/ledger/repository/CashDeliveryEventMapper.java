package com.example.bank.ledger.repository;

import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;

/** cash_delivery_event 表 Mapper（只追加）。 */
public interface CashDeliveryEventMapper {

    int insert(@Param("slipNo") String slipNo, @Param("seq") int seq, @Param("outcome") String outcome,
               @Param("confirmationRef") String confirmationRef, @Param("requestNo") String requestNo,
               @Param("actor") String actor, @Param("traceId") String traceId,
               @Param("occurredAt") LocalDateTime occurredAt);

    int nextSeq(@Param("slipNo") String slipNo);
}
