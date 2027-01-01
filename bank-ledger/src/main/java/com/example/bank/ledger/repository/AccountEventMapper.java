package com.example.bank.ledger.repository;

import com.example.bank.ledger.repository.entity.AccountEventEntity;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;

import java.util.Map;

/** account_event 表 Mapper（只追加，SQL 见 resources/mapper/AccountEventMapper.xml）。 */
public interface AccountEventMapper {

    /** 插入后把自增 event_id 回填到 entity.eventId（限制/销户事件号对外返回）。 */
    @Options(useGeneratedKeys = true, keyProperty = "eventId")
    int insert(AccountEventEntity entity);

    Map<String, Object> findById(@Param("eventId") long eventId);
}
