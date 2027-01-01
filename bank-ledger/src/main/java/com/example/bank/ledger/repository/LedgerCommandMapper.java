package com.example.bank.ledger.repository;

import com.example.bank.ledger.repository.entity.LedgerCommandEntity;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;

/** ledger_command 表 Mapper（SQL 见 resources/mapper/LedgerCommandMapper.xml）。 */
public interface LedgerCommandMapper {

    int insert(LedgerCommandEntity entity);

    LedgerCommandEntity find(@Param("clientId") String clientId,
                             @Param("action") String action,
                             @Param("bizNo") String bizNo);

    int updateResultRef(@Param("clientId") String clientId,
                        @Param("action") String action,
                        @Param("bizNo") String bizNo,
                        @Param("resultRef") String resultRef,
                        @Param("updatedAt") LocalDateTime updatedAt);
}
