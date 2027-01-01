package com.example.bank.ledger.repository;

import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;

/** hold_event 表 Mapper（只追加）。 */
public interface HoldEventMapper {

    int insert(@Param("holdNo") String holdNo, @Param("seq") int seq, @Param("eventType") String eventType,
               @Param("beforeState") String beforeState, @Param("afterState") String afterState,
               @Param("actor") String actor, @Param("traceId") String traceId,
               @Param("detail") String detail, @Param("occurredAt") LocalDateTime occurredAt);

    int nextSeq(@Param("holdNo") String holdNo);
}
