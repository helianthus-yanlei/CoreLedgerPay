-- A02 人工冻结与冻结事件（MySQL 8，InnoDB，utf8mb4）
-- 冻结只限制可用额度（不产生凭证）；账户冻结余额为当前态，冻结事件只追加。
-- 交易冻结（hold_type=PAYMENT 等）留给后续任务，本迁移仅允许 MANUAL。

CREATE TABLE fund_hold (
    hold_no      VARCHAR(64)  NOT NULL COMMENT '冻结号（唯一业务号）',
    account_id   VARCHAR(64)  NOT NULL,
    amount_fen   BIGINT       NOT NULL,
    currency     CHAR(3)      NOT NULL,
    hold_type    VARCHAR(16)  NOT NULL COMMENT 'MANUAL（A02 仅人工冻结）',
    reason       VARCHAR(128) NOT NULL,
    approval_ref VARCHAR(64)  NOT NULL COMMENT '合成审批引用',
    state        VARCHAR(16)  NOT NULL COMMENT 'ACTIVE / RELEASED / CONSUMED',
    created_at   DATETIME(3)  NOT NULL COMMENT 'UTC',
    updated_at   DATETIME(3)  NOT NULL COMMENT 'UTC',
    version      BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (hold_no),
    KEY idx_hold_account_state (account_id, state),
    CONSTRAINT fk_hold_account FOREIGN KEY (account_id) REFERENCES account (account_id),
    CONSTRAINT ck_hold_amount CHECK (amount_fen > 0),
    CONSTRAINT ck_hold_currency CHECK (currency = 'CNY'),
    CONSTRAINT ck_hold_type CHECK (hold_type IN ('MANUAL')),
    CONSTRAINT ck_hold_state CHECK (state IN ('ACTIVE', 'RELEASED', 'CONSUMED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '资金冻结（当前态）';

CREATE TABLE hold_event (
    event_id     BIGINT       NOT NULL AUTO_INCREMENT,
    hold_no      VARCHAR(64)  NOT NULL,
    seq          INT          NOT NULL,
    event_type   VARCHAR(16)  NOT NULL COMMENT 'CREATED / RELEASED / CONSUMED',
    before_state VARCHAR(16)  NULL,
    after_state  VARCHAR(16)  NOT NULL,
    actor        VARCHAR(64)  NOT NULL,
    trace_id     VARCHAR(64)  NOT NULL,
    detail       VARCHAR(256) NULL,
    occurred_at  DATETIME(3)  NOT NULL COMMENT 'UTC',
    PRIMARY KEY (event_id),
    UNIQUE KEY uk_hold_event_seq (hold_no, seq),
    CONSTRAINT fk_hold_event_hold FOREIGN KEY (hold_no) REFERENCES fund_hold (hold_no),
    CONSTRAINT ck_hold_event_type CHECK (event_type IN ('CREATED', 'RELEASED', 'CONSUMED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '冻结事件（只追加）';
