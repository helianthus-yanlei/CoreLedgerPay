package com.example.bank.ledger.repository.entity;

import java.time.LocalDateTime;

/** subject 表行（会计科目）。 */
public class SubjectEntity {

    private String subjectCode;
    private String subjectName;
    private String category;
    private String normalSide;
    private String status;
    private LocalDateTime createdAt;

    public String getSubjectCode() {
        return subjectCode;
    }

    public void setSubjectCode(String subjectCode) {
        this.subjectCode = subjectCode;
    }

    public String getSubjectName() {
        return subjectName;
    }

    public void setSubjectName(String subjectName) {
        this.subjectName = subjectName;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public String getNormalSide() {
        return normalSide;
    }

    public void setNormalSide(String normalSide) {
        this.normalSide = normalSide;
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
}
