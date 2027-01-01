-- A04 IAM 独立 schema（与 ledger 分库）：主体、角色、授权、租户与只追加登录审计。
-- 不包含任何测试账号、口令散列或令牌密钥；身份由管理员经 /v1/admin 接口或受控运维流程建立。
CREATE TABLE iam_tenant (
    tenant_id    VARCHAR(64)  NOT NULL,
    tenant_type  VARCHAR(16)  NOT NULL,
    display_name VARCHAR(128) NOT NULL,
    status       VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    created_at   DATETIME(3)  NOT NULL COMMENT 'UTC',
    PRIMARY KEY (tenant_id),
    CONSTRAINT ck_iam_tenant_type CHECK (tenant_type IN ('ENTERPRISE', 'PERSONAL', 'BANK_OPS')),
    CONSTRAINT ck_iam_tenant_status CHECK (status IN ('ACTIVE', 'DISABLED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'IAM 租户';

CREATE TABLE iam_principal (
    principal_id  VARCHAR(64)  NOT NULL,
    login_name    VARCHAR(64)  NOT NULL,
    password_hash VARCHAR(100) NOT NULL COMMENT 'BCrypt 散列，绝不保存明文',
    tenant_id     VARCHAR(64)  NOT NULL,
    principal_type VARCHAR(16) NOT NULL DEFAULT 'USER',
    status        VARCHAR(16)  NOT NULL DEFAULT 'ACTIVE',
    authz_version BIGINT       NOT NULL DEFAULT 0 COMMENT '撤权/授权变更时递增；旧令牌 introspect 即失效',
    created_at    DATETIME(3)  NOT NULL COMMENT 'UTC',
    updated_at    DATETIME(3)  NOT NULL COMMENT 'UTC',
    PRIMARY KEY (principal_id),
    UNIQUE KEY uk_iam_principal_login (login_name),
    KEY idx_iam_principal_tenant (tenant_id),
    CONSTRAINT fk_iam_principal_tenant FOREIGN KEY (tenant_id) REFERENCES iam_tenant (tenant_id),
    CONSTRAINT ck_iam_principal_type CHECK (principal_type IN ('USER')),
    CONSTRAINT ck_iam_principal_status CHECK (status IN ('ACTIVE', 'REVOKED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'IAM 登录主体';

CREATE TABLE iam_role (
    principal_id VARCHAR(64) NOT NULL,
    role_code    VARCHAR(32) NOT NULL,
    PRIMARY KEY (principal_id, role_code),
    CONSTRAINT fk_iam_role_principal FOREIGN KEY (principal_id) REFERENCES iam_principal (principal_id),
    CONSTRAINT ck_iam_role_code CHECK (role_code IN ('ENTERPRISE_OPERATOR','PERSONAL_CUSTOMER','TELLER','OPS_MAKER','OPS_CHECKER','AUDITOR','ADMIN'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'IAM 主体角色';

CREATE TABLE iam_grant (
    principal_id  VARCHAR(64) NOT NULL,
    resource_type VARCHAR(16) NOT NULL,
    resource_id   VARCHAR(64) NOT NULL,
    created_at    DATETIME(3) NOT NULL COMMENT 'UTC',
    PRIMARY KEY (principal_id, resource_type, resource_id),
    CONSTRAINT fk_iam_grant_principal FOREIGN KEY (principal_id) REFERENCES iam_principal (principal_id),
    CONSTRAINT ck_iam_grant_type CHECK (resource_type IN ('CUSTOMER', 'ACCOUNT'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'IAM 资源授权（客户/账户范围）';

CREATE TABLE iam_auth_audit (
    audit_id     BIGINT       NOT NULL AUTO_INCREMENT,
    principal_id VARCHAR(64)  NULL,
    tenant_id    VARCHAR(64)  NULL,
    action       VARCHAR(32)  NOT NULL,
    outcome      VARCHAR(16)  NOT NULL,
    trace_id     VARCHAR(64)  NOT NULL,
    detail       VARCHAR(256) NULL COMMENT '脱敏摘要：绝不记录口令、令牌、密钥或完整证件',
    created_at   DATETIME(3)  NOT NULL COMMENT 'UTC',
    PRIMARY KEY (audit_id),
    KEY idx_iam_audit_principal (principal_id, audit_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'IAM 登录/管理审计（只追加）';
