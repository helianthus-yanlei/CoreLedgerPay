package com.example.bank.ledger.repository.entity;

import java.time.LocalDateTime;

/** customer 表行（credentialRef 为合成证件引用，仅存模拟标识）。 */
public class CustomerEntity {

    private String customerId;
    private String customerType;
    private String credentialRef;
    private String credentialLookup;
    private String status;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public String getCustomerId() {
        return customerId;
    }

    public void setCustomerId(String customerId) {
        this.customerId = customerId;
    }

    public String getCustomerType() {
        return customerType;
    }

    public void setCustomerType(String customerType) {
        this.customerType = customerType;
    }

    public String getCredentialRef() {
        return credentialRef;
    }

    public void setCredentialRef(String credentialRef) {
        this.credentialRef = credentialRef;
    }

    public String getCredentialLookup() {
        return credentialLookup;
    }

    public void setCredentialLookup(String credentialLookup) {
        this.credentialLookup = credentialLookup;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
