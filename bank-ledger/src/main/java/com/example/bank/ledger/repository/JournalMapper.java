package com.example.bank.ledger.repository;

import com.example.bank.ledger.repository.entity.JournalEntity;
import org.apache.ibatis.annotations.Param;

import java.util.Map;

/** journal 表 Mapper（SQL 见 resources/mapper/JournalMapper.xml）。 */
public interface JournalMapper {

    int insert(JournalEntity entity);

    JournalEntity findByNo(@Param("journalNo") String journalNo);

    /** 按业务号（可选凭证类型）查询最近一张凭证，用于交易查单。 */
    Map<String, Object> findLatestByBizNo(@Param("bizNo") String bizNo, @Param("journalType") String journalType);
}
