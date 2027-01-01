package com.example.bank.ledger.repository;

import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * transfer_order 表 Mapper（A03-R1：同一付款账户 + 转账业务号的持久化唯一占位）。
 * 迁移见 sql/mysql/ledger/V5__transfer_order_guard.sql；运行账号仅有 SELECT、INSERT、UPDATE。
 */
public interface TransferOrderMapper {

    /** 本地事务内占位：主键 (payer_account_id, transfer_no) 冲突由 InnoDB 唯一键在并发下串行化。 */
    int insert(@Param("payerAccountId") String payerAccountId, @Param("transferNo") String transferNo,
               @Param("journalNo") String journalNo, @Param("clientId") String clientId,
               @Param("requestDigest") String requestDigest, @Param("createdAt") LocalDateTime createdAt,
               @Param("updatedAt") LocalDateTime updatedAt);

    /** 同事务回填成功入账的 TRANSFER 凭证号。 */
    int updateJournal(@Param("payerAccountId") String payerAccountId, @Param("transferNo") String transferNo,
                      @Param("journalNo") String journalNo, @Param("updatedAt") LocalDateTime updatedAt);

    /** 占位冲突后读取已提交占位（按数据库 CI 排序规则匹配付款账户与业务号）。 */
    Map<String, Object> findByPayerAndTransferNo(@Param("payerAccountId") String payerAccountId,
                                                 @Param("transferNo") String transferNo);
}
