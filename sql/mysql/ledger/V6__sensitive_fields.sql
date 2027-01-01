-- A05：敏感字段保护表（账务库）。仅保存密文、IV、认证标签（随密文）、保护版本、密钥版本 keyId、掩码与独立 HMAC-SM3 盲索引；
-- 不保存明文证件/卡号，密钥不在数据库中。字段由 SM4-GCM 加密，AAD 绑定 版本|实体类型|记录标识|字段名|keyId。
CREATE TABLE sensitive_field (
    entity_type        VARCHAR(16)  NOT NULL COMMENT 'CUSTOMER 等受保护实体',
    record_id          VARCHAR(64)  NOT NULL COMMENT '记录标识（如 customer_id）',
    field_name         VARCHAR(32)  NOT NULL COMMENT '字段名（如 credentialRef / pan / idNo）',
    protection_version VARCHAR(24)  NOT NULL COMMENT 'A05-FIELD-1',
    key_id             VARCHAR(48)  NOT NULL COMMENT 'SM4 数据密钥版本（轮换后旧值保留用于历史读取）',
    iv                 VARCHAR(32)  NOT NULL COMMENT 'Base64 12 字节 IV',
    ciphertext         TEXT         NOT NULL COMMENT 'Base64 SM4-GCM 密文+标签',
    mask               VARCHAR(96)  NOT NULL COMMENT '掩码后展示值',
    blind_index        CHAR(64)     NOT NULL COMMENT '独立 HMAC-SM3 等值检索索引（十六进制）',
    created_at         DATETIME(3)  NOT NULL COMMENT 'UTC',
    updated_at         DATETIME(3)  NOT NULL COMMENT 'UTC',
    PRIMARY KEY (entity_type, record_id, field_name),
    KEY idx_sensitive_field_blind (entity_type, field_name, blind_index)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'A05 敏感字段密文（无明文）';
