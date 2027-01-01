package com.example.bank.ledger.repository;

import com.example.bank.ledger.repository.entity.CustomerEntity;
import org.apache.ibatis.annotations.Param;

/** customer 表 Mapper（SQL 见 resources/mapper/CustomerMapper.xml）。 */
public interface CustomerMapper {

    int insert(CustomerEntity entity);

    CustomerEntity findById(@Param("customerId") String customerId);

    CustomerEntity findByCredential(@Param("customerType") String customerType,
                                    @Param("credentialLookup") String credentialLookup);
}
