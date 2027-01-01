package com.example.bank.ledger.repository.entity;

import java.time.LocalDateTime;

/** account 表行（当前余额与状态；余额单位分）。 */
public class AccountEntity {

    private String accountId;
    private String accountNo;
    private String ownerType;
    private String customerId;
    private String productCode;
    private String currency;
    private String subjectCode;
    private String normalSide;
    private long bookFen;
    private long frozenFen;
    private String status;
    private long version;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public String getAccountId() {
        return accountId;
    }

    public void setAccountId(String accountId) {
        this.accountId = accountId;
    }

    public String getAccountNo() {
        return accountNo;
    }

    public void setAccountNo(String accountNo) {
        this.accountNo = accountNo;
    }

    public String getOwnerType() {
        return ownerType;
    }

    public void setOwnerType(String ownerType) {
        this.ownerType = ownerType;
    }

    public String getCustomerId() {
        return customerId;
    }

    public void setCustomerId(String customerId) {
        this.customerId = customerId;
    }

    public String getProductCode() {
        return productCode;
    }

    public void setProductCode(String productCode) {
        this.productCode = productCode;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public String getSubjectCode() {
        return subjectCode;
    }

    public void setSubjectCode(String subjectCode) {
        this.subjectCode = subjectCode;
    }

    public String getNormalSide() {
        return normalSide;
    }

    public void setNormalSide(String normalSide) {
        this.normalSide = normalSide;
    }

    public long getBookFen() {
        return bookFen;
    }

    public void setBookFen(long bookFen) {
        this.bookFen = bookFen;
    }

    public long getFrozenFen() {
        return frozenFen;
    }

    public void setFrozenFen(long frozenFen) {
        this.frozenFen = frozenFen;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public long getVersion() {
        return version;
    }

    public void setVersion(long version) {
        this.version = version;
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
