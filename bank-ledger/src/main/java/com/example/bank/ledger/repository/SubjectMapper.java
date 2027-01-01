package com.example.bank.ledger.repository;

import com.example.bank.ledger.repository.entity.SubjectEntity;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/** subject 表 Mapper（SQL 见 resources/mapper/SubjectMapper.xml）。 */
public interface SubjectMapper {

    SubjectEntity findById(@Param("subjectCode") String subjectCode);

    List<SubjectEntity> findAll();
}
