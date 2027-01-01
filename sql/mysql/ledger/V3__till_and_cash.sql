-- A02 柜面：柜员钱箱、班次、现金单据、交付记录、盘点与待处理差错（MySQL 8，InnoDB，utf8mb4）
-- 历史/追加型表：cash_delivery_event、till_count、till_discrepancy 对运行账号只授 SELECT、INSERT。

CREATE TABLE teller_till (
    till_id         VARCHAR(64) NOT NULL,
    teller_ref      VARCHAR(64) NOT NULL COMMENT '柜员引用（合成身份，A04 接入鉴权后替换）',
    currency        CHAR(3)     NOT NULL,
    cash_account_id VARCHAR(64) NOT NULL COMMENT '钱箱现金明细账户（1001 库存现金下的内部科目账户）',
    status          VARCHAR(16) NOT NULL,
    created_at      DATETIME(3) NOT NULL COMMENT 'UTC',
    updated_at      DATETIME(3) NOT NULL COMMENT 'UTC',
    version         BIGINT      NOT NULL DEFAULT 0,
    PRIMARY KEY (till_id),
    UNIQUE KEY uk_till_cash_account (cash_account_id),
    KEY idx_till_teller (teller_ref),
    CONSTRAINT fk_till_cash_account FOREIGN KEY (cash_account_id) REFERENCES account (account_id),
    CONSTRAINT ck_till_currency CHECK (currency = 'CNY'),
    CONSTRAINT ck_till_status CHECK (status IN ('ACTIVE', 'INACTIVE'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '柜员钱箱';

CREATE TABLE till_session (
    session_id       VARCHAR(64) NOT NULL,
    till_id          VARCHAR(64) NOT NULL,
    teller_ref       VARCHAR(64) NOT NULL,
    biz_date         DATE        NOT NULL,
    status           VARCHAR(16) NOT NULL COMMENT 'OPEN / CLOSED',
    opened_at        DATETIME(3) NOT NULL COMMENT 'UTC',
    closed_at        DATETIME(3) NULL COMMENT 'UTC',
    counted_fen      BIGINT      NULL COMMENT '实盘金额',
    book_fen_at_close BIGINT     NULL COMMENT '关班时钱箱现金科目账面',
    difference_fen   BIGINT      NULL COMMENT '实盘 - 账面',
    active_till_id   VARCHAR(64) GENERATED ALWAYS AS (CASE WHEN status = 'OPEN' THEN till_id ELSE NULL END) STORED,
    PRIMARY KEY (session_id),
    UNIQUE KEY uk_session_active_till (active_till_id),
    KEY idx_session_till (till_id, biz_date),
    CONSTRAINT fk_session_till FOREIGN KEY (till_id) REFERENCES teller_till (till_id),
    CONSTRAINT ck_session_status CHECK (status IN ('OPEN', 'CLOSED')),
    CONSTRAINT ck_session_consistency CHECK (
        (status = 'OPEN' AND closed_at IS NULL AND counted_fen IS NULL AND book_fen_at_close IS NULL AND difference_fen IS NULL)
        OR (status = 'CLOSED' AND closed_at IS NOT NULL AND counted_fen IS NOT NULL AND book_fen_at_close IS NOT NULL AND difference_fen IS NOT NULL)
    )
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '钱箱班次（同一钱箱最多一个 OPEN 班次）';

CREATE TABLE cash_slip (
    slip_no                VARCHAR(64) NOT NULL COMMENT '柜员单据号（唯一业务号）',
    slip_type              VARCHAR(16) NOT NULL COMMENT 'DEPOSIT / WITHDRAWAL',
    session_id             VARCHAR(64) NOT NULL,
    till_id                VARCHAR(64) NOT NULL,
    account_id             VARCHAR(64) NOT NULL,
    amount_fen             BIGINT      NOT NULL,
    currency               CHAR(3)     NOT NULL,
    biz_date               DATE        NOT NULL,
    authorization_ref      VARCHAR(64) NOT NULL COMMENT '合成授权/实收引用',
    status                 VARCHAR(16) NOT NULL COMMENT 'POSTED',
    delivery_state         VARCHAR(16) NOT NULL COMMENT 'RECEIVED / PENDING / DELIVERED / UNKNOWN',
    delivery_confirmed_ref VARCHAR(64) NULL,
    journal_no             VARCHAR(64) NOT NULL,
    discrepancy_id         VARCHAR(64) NULL COMMENT '交付不明转人工的待处理记录',
    client_id              VARCHAR(64) NOT NULL,
    created_at             DATETIME(3) NOT NULL COMMENT 'UTC',
    updated_at             DATETIME(3) NOT NULL COMMENT 'UTC',
    version                BIGINT      NOT NULL DEFAULT 0,
    PRIMARY KEY (slip_no),
    UNIQUE KEY uk_cash_slip_journal (journal_no),
    KEY idx_cash_slip_account (account_id, created_at),
    KEY idx_cash_slip_session (session_id),
    CONSTRAINT fk_slip_session FOREIGN KEY (session_id) REFERENCES till_session (session_id),
    CONSTRAINT fk_slip_till FOREIGN KEY (till_id) REFERENCES teller_till (till_id),
    CONSTRAINT fk_slip_account FOREIGN KEY (account_id) REFERENCES account (account_id),
    CONSTRAINT fk_slip_journal FOREIGN KEY (journal_no) REFERENCES journal (journal_no),
    CONSTRAINT ck_slip_type CHECK (slip_type IN ('DEPOSIT', 'WITHDRAWAL')),
    CONSTRAINT ck_slip_amount CHECK (amount_fen > 0),
    CONSTRAINT ck_slip_currency CHECK (currency = 'CNY'),
    CONSTRAINT ck_slip_status CHECK (status IN ('POSTED')),
    CONSTRAINT ck_slip_delivery CHECK (
        (slip_type = 'DEPOSIT' AND delivery_state = 'RECEIVED')
        OR (slip_type = 'WITHDRAWAL' AND delivery_state IN ('PENDING', 'DELIVERED', 'UNKNOWN'))
    ),
    CONSTRAINT ck_slip_delivery_ref CHECK (
        (delivery_state IN ('RECEIVED', 'DELIVERED') AND delivery_confirmed_ref IS NOT NULL)
        OR (delivery_state IN ('PENDING', 'UNKNOWN') AND delivery_confirmed_ref IS NULL)
    )
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '柜面现金存取单据';

CREATE TABLE cash_delivery_event (
    event_id         BIGINT      NOT NULL AUTO_INCREMENT,
    slip_no          VARCHAR(64) NOT NULL,
    seq              INT         NOT NULL,
    outcome          VARCHAR(16) NOT NULL COMMENT 'DELIVERED / UNKNOWN',
    confirmation_ref VARCHAR(64) NOT NULL,
    request_no       VARCHAR(64) NOT NULL,
    actor            VARCHAR(64) NOT NULL,
    trace_id         VARCHAR(64) NOT NULL,
    occurred_at      DATETIME(3) NOT NULL COMMENT 'UTC',
    PRIMARY KEY (event_id),
    UNIQUE KEY uk_delivery_event_slip_seq (slip_no, seq),
    KEY idx_delivery_event_request (slip_no, request_no),
    CONSTRAINT fk_delivery_event_slip FOREIGN KEY (slip_no) REFERENCES cash_slip (slip_no),
    CONSTRAINT ck_delivery_outcome CHECK (outcome IN ('DELIVERED', 'UNKNOWN'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '现金交付确认事件（只追加）';

CREATE TABLE till_count (
    count_id       VARCHAR(64) NOT NULL,
    session_id     VARCHAR(64) NOT NULL,
    till_id        VARCHAR(64) NOT NULL,
    counted_fen    BIGINT      NOT NULL COMMENT '实盘金额',
    book_fen       BIGINT      NOT NULL COMMENT '盘点时钱箱现金科目账面',
    difference_fen BIGINT      NOT NULL COMMENT '实盘 - 账面',
    request_no     VARCHAR(64) NOT NULL,
    created_at     DATETIME(3) NOT NULL COMMENT 'UTC',
    PRIMARY KEY (count_id),
    UNIQUE KEY uk_till_count_session (session_id),
    CONSTRAINT fk_count_session FOREIGN KEY (session_id) REFERENCES till_session (session_id),
    CONSTRAINT fk_count_till FOREIGN KEY (till_id) REFERENCES teller_till (till_id),
    CONSTRAINT ck_count_counted CHECK (counted_fen >= 0),
    CONSTRAINT ck_count_book CHECK (book_fen >= 0)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '钱箱实盘盘点记录（只追加）';

CREATE TABLE till_discrepancy (
    discrepancy_id VARCHAR(64) NOT NULL,
    kind           VARCHAR(32) NOT NULL COMMENT 'COUNT_DIFF / DELIVERY_UNKNOWN',
    status         VARCHAR(16) NOT NULL COMMENT 'PENDING',
    till_id        VARCHAR(64) NOT NULL,
    session_id     VARCHAR(64) NOT NULL,
    slip_no        VARCHAR(64) NULL,
    count_id       VARCHAR(64) NULL,
    amount_fen     BIGINT      NULL COMMENT '盘点差额（带符号）或交付不明金额',
    detail         VARCHAR(256) NOT NULL,
    created_at     DATETIME(3) NOT NULL COMMENT 'UTC',
    PRIMARY KEY (discrepancy_id),
    UNIQUE KEY uk_discrepancy_slip (slip_no),
    UNIQUE KEY uk_discrepancy_count (count_id),
    KEY idx_discrepancy_till_status (till_id, status),
    CONSTRAINT fk_discrepancy_till FOREIGN KEY (till_id) REFERENCES teller_till (till_id),
    CONSTRAINT fk_discrepancy_session FOREIGN KEY (session_id) REFERENCES till_session (session_id),
    CONSTRAINT ck_discrepancy_kind CHECK (kind IN ('COUNT_DIFF', 'DELIVERY_UNKNOWN')),
    CONSTRAINT ck_discrepancy_status CHECK (status IN ('PENDING')),
    CONSTRAINT ck_discrepancy_subject CHECK (
        (kind = 'COUNT_DIFF' AND count_id IS NOT NULL AND slip_no IS NULL AND amount_fen IS NOT NULL)
        OR (kind = 'DELIVERY_UNKNOWN' AND slip_no IS NOT NULL AND count_id IS NULL AND amount_fen IS NOT NULL)
    )
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '钱箱/交付待处理差错记录（只追加）';
