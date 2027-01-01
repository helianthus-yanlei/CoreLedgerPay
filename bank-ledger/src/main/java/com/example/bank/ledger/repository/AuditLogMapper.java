package com.example.bank.ledger.repository;

import com.example.bank.ledger.repository.entity.AuditLogEntity;

/** audit_log 表 Mapper（只追加，SQL 见 resources/mapper/AuditLogMapper.xml）。 */
public interface AuditLogMapper {

    int insert(AuditLogEntity entity);
}
