-- A01 账务内核初始迁移（MySQL 8，InnoDB，utf8mb4）
-- 执行方式：先选择目标 schema（USE <schema>；迁移账号需要 DDL/DML 权限），再按版本顺序执行。
-- 历史表（journal / journal_entry / audit_log / account_event）由运行账号只授 SELECT、INSERT（见 runtime-grants.sql）。

CREATE TABLE subject (
    subject_code  VARCHAR(16)  NOT NULL,
    subject_name  VARCHAR(64)  NOT NULL,
    category      VARCHAR(16)  NOT NULL COMMENT 'ASSET / LIABILITY',
    normal_side   VARCHAR(8)   NOT NULL COMMENT 'DEBIT / CREDIT',
    status        VARCHAR(16)  NOT NULL,
    created_at    DATETIME(3)  NOT NULL COMMENT 'UTC',
    PRIMARY KEY (subject_code),
    CONSTRAINT ck_subject_category    CHECK (category IN ('ASSET', 'LIABILITY')),
    CONSTRAINT ck_subject_normal_side CHECK (normal_side IN ('DEBIT', 'CREDIT')),
    CONSTRAINT ck_subject_status      CHECK (status IN ('ACTIVE', 'INACTIVE'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '会计科目';

CREATE TABLE customer (
    customer_id       VARCHAR(64)  NOT NULL,
    customer_type     VARCHAR(16)  NOT NULL COMMENT 'PERSONAL / CORPORATE',
    credential_ref    VARCHAR(128) NOT NULL COMMENT '合成证件引用；A01 只接收模拟标识，不接收明文证件',
    credential_lookup CHAR(64)     NOT NULL COMMENT '证件检索值 SHA-256(customerType|credentialRef)',
    status            VARCHAR(16)  NOT NULL,
    created_at        DATETIME(3)  NOT NULL COMMENT 'UTC',
    updated_at        DATETIME(3)  NOT NULL COMMENT 'UTC',
    PRIMARY KEY (customer_id),
    UNIQUE KEY uk_customer_credential (customer_type, credential_lookup),
    CONSTRAINT ck_customer_type   CHECK (customer_type IN ('PERSONAL', 'CORPORATE')),
    CONSTRAINT ck_customer_status CHECK (status IN ('ACTIVE'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '客户档案';

CREATE TABLE account (
    account_id   VARCHAR(64) NOT NULL,
    account_no   VARCHAR(32) NOT NULL COMMENT '对外账号引用（合成）',
    owner_type   VARCHAR(16) NOT NULL COMMENT 'CUSTOMER / BANK',
    customer_id  VARCHAR(64) NULL,
    product_code VARCHAR(32) NOT NULL,
    currency     CHAR(3)     NOT NULL,
    subject_code VARCHAR(16) NOT NULL,
    normal_side  VARCHAR(8)  NOT NULL COMMENT '科目余额方向 DEBIT / CREDIT',
    book_fen     BIGINT      NOT NULL DEFAULT 0,
    frozen_fen   BIGINT      NOT NULL DEFAULT 0,
    status       VARCHAR(16) NOT NULL,
    version      BIGINT      NOT NULL DEFAULT 0,
    created_at   DATETIME(3) NOT NULL COMMENT 'UTC',
    updated_at   DATETIME(3) NOT NULL COMMENT 'UTC',
    PRIMARY KEY (account_id),
    UNIQUE KEY uk_account_no (account_no),
    KEY idx_account_customer (customer_id),
    KEY idx_account_subject (subject_code),
    CONSTRAINT fk_account_customer FOREIGN KEY (customer_id) REFERENCES customer (customer_id),
    CONSTRAINT fk_account_subject  FOREIGN KEY (subject_code) REFERENCES subject (subject_code),
    CONSTRAINT ck_account_owner CHECK (
        (owner_type = 'BANK' AND customer_id IS NULL)
        OR (owner_type = 'CUSTOMER' AND customer_id IS NOT NULL)
    ),
    CONSTRAINT ck_account_currency    CHECK (currency = 'CNY'),
    CONSTRAINT ck_account_book        CHECK (book_fen >= 0),
    CONSTRAINT ck_account_frozen      CHECK (frozen_fen >= 0 AND frozen_fen <= book_fen),
    CONSTRAINT ck_account_normal_side CHECK (normal_side IN ('DEBIT', 'CREDIT')),
    CONSTRAINT ck_account_status      CHECK (status IN ('ACTIVE', 'DEBIT_BLOCKED', 'BLOCKED', 'CLOSING', 'CLOSED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '账户（当前余额与状态）';

CREATE TABLE account_event (
    event_id      BIGINT       NOT NULL AUTO_INCREMENT,
    account_id    VARCHAR(64)  NOT NULL,
    event_type    VARCHAR(32)  NOT NULL,
    before_status VARCHAR(16)  NULL,
    after_status  VARCHAR(16)  NOT NULL,
    operator_ref  VARCHAR(64)  NOT NULL,
    reason        VARCHAR(128) NULL,
    occurred_at   DATETIME(3)  NOT NULL COMMENT 'UTC',
    PRIMARY KEY (event_id),
    KEY idx_account_event_account (account_id, event_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '账户事件（只追加）';

CREATE TABLE ledger_command (
    client_id      VARCHAR(64) NOT NULL,
    action         VARCHAR(32) NOT NULL,
    biz_no         VARCHAR(64) NOT NULL,
    request_digest CHAR(64)    NOT NULL COMMENT '规范化请求指纹 SHA-256',
    result_ref     VARCHAR(64) NULL COMMENT '客户号 / 账户号 / 凭证号',
    created_at     DATETIME(3) NOT NULL COMMENT 'UTC',
    updated_at     DATETIME(3) NOT NULL COMMENT 'UTC',
    PRIMARY KEY (client_id, action, biz_no)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '账务/开户幂等指令';

CREATE TABLE journal (
    journal_no   VARCHAR(64) NOT NULL,
    biz_date     DATE        NOT NULL,
    journal_type VARCHAR(32) NOT NULL,
    biz_no       VARCHAR(64) NOT NULL,
    client_id    VARCHAR(64) NOT NULL,
    trace_id     VARCHAR(64) NOT NULL,
    recorded_at  DATETIME(3) NOT NULL COMMENT 'UTC',
    PRIMARY KEY (journal_no),
    KEY idx_journal_biz (journal_type, biz_no),
    KEY idx_journal_biz_date (biz_date, journal_type)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '记账凭证（只追加）';

CREATE TABLE journal_entry (
    journal_no VARCHAR(64) NOT NULL,
    line_no    INT         NOT NULL,
    account_id VARCHAR(64) NOT NULL,
    side       VARCHAR(8)  NOT NULL COMMENT 'DEBIT / CREDIT',
    amount_fen BIGINT      NOT NULL COMMENT '恒正，单位分',
    sign       TINYINT     NOT NULL DEFAULT 1 COMMENT '1 或 -1（A01 仅记账，红字冲正在后续任务）',
    currency   CHAR(3)     NOT NULL,
    biz_date   DATE        NOT NULL,
    PRIMARY KEY (journal_no, line_no),
    KEY idx_entry_account (account_id, biz_date, journal_no, line_no),
    CONSTRAINT fk_entry_journal FOREIGN KEY (journal_no) REFERENCES journal (journal_no),
    CONSTRAINT ck_entry_side   CHECK (side IN ('DEBIT', 'CREDIT')),
    CONSTRAINT ck_entry_amount CHECK (amount_fen > 0),
    CONSTRAINT ck_entry_sign   CHECK (sign IN (1, -1))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '记账分录（只追加）';

CREATE TABLE audit_log (
    audit_id    BIGINT       NOT NULL AUTO_INCREMENT,
    entity_type VARCHAR(32)  NOT NULL,
    entity_id   VARCHAR(128) NOT NULL,
    action      VARCHAR(48)  NOT NULL,
    actor       VARCHAR(64)  NOT NULL,
    trace_id    VARCHAR(64)  NOT NULL,
    biz_no      VARCHAR(64)  NULL,
    detail      VARCHAR(512) NULL,
    created_at  DATETIME(3)  NOT NULL COMMENT 'UTC',
    PRIMARY KEY (audit_id),
    KEY idx_audit_entity (entity_type, entity_id),
    KEY idx_audit_biz (biz_no)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '基础审计（只追加）';
