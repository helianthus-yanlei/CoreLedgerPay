-- A06 payment-owned schema (MySQL 8, InnoDB, utf8mb4).
-- Scope: payroll acceptance, transaction decision/checkback evidence, unique pending-payment tasks,
-- and durable consumer inbox. Actual freeze/payment/channel recovery belongs to A07.

CREATE TABLE payroll_batch (
    id                  BIGINT       NOT NULL AUTO_INCREMENT,
    batch_no            VARCHAR(32)  NOT NULL COMMENT 'deterministic PB- identifier scoped by tenant/clientBatchNo',
    tenant_id           VARCHAR(64)  NOT NULL COMMENT 'trusted IAM tenant; never taken from client header',
    client_batch_no     VARCHAR(64)  NOT NULL,
    payer_account_id    VARCHAR(64)  NOT NULL,
    currency            CHAR(3)      NOT NULL,
    total_count         INT          NOT NULL,
    total_fen           BIGINT       NOT NULL,
    request_fingerprint CHAR(64)     NOT NULL COMMENT 'SHA-256 of all economic fields; order-insensitive by item no',
    business_key        VARCHAR(160) NOT NULL COMMENT 'tenant#clientBatchNo; also RocketMQ message key',
    status              VARCHAR(32)  NOT NULL,
    distribution_status VARCHAR(24)  NOT NULL,
    distributed_count   INT          NOT NULL DEFAULT 0,
    redelivery_count    INT          NOT NULL DEFAULT 0,
    last_redelivery_at  DATETIME(3)  NULL,
    created_at          DATETIME(3)  NOT NULL COMMENT 'UTC',
    updated_at          DATETIME(3)  NOT NULL COMMENT 'UTC',
    version             BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_payroll_batch_no (batch_no),
    UNIQUE KEY uk_payroll_batch_tenant_client (tenant_id, client_batch_no),
    UNIQUE KEY uk_payroll_batch_business_key (business_key),
    KEY idx_payroll_batch_recovery (distribution_status, updated_at, last_redelivery_at),
    CONSTRAINT ck_payroll_batch_currency CHECK (currency = 'CNY'),
    CONSTRAINT ck_payroll_batch_totals CHECK (total_count BETWEEN 1 AND 500 AND total_fen > 0),
    CONSTRAINT ck_payroll_batch_status CHECK (status IN ('ACCEPTED', 'DISTRIBUTING', 'PENDING_PAYMENT')),
    CONSTRAINT ck_payroll_batch_distribution CHECK (distribution_status IN ('PENDING', 'DISTRIBUTING', 'DISTRIBUTED')),
    CONSTRAINT ck_payroll_batch_progress CHECK (distributed_count >= 0 AND distributed_count <= total_count),
    CONSTRAINT ck_payroll_batch_redelivery CHECK (redelivery_count >= 0)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'A06 payroll acceptance batches';

CREATE TABLE payroll_tx_decision (
    id                  BIGINT       NOT NULL AUTO_INCREMENT,
    transaction_id      VARCHAR(128) NOT NULL COMMENT 'RocketMQ transaction id / unique client message id',
    producer_group      VARCHAR(64)  NOT NULL,
    business_key        VARCHAR(160) NOT NULL,
    state               VARCHAR(16)  NOT NULL COMMENT 'COMMIT or explicit ROLLBACK',
    batch_no            VARCHAR(32)  NULL COMMENT 'required for COMMIT',
    request_fingerprint CHAR(64)     NOT NULL,
    created_at          DATETIME(3)  NOT NULL COMMENT 'UTC',
    updated_at          DATETIME(3)  NOT NULL COMMENT 'UTC',
    PRIMARY KEY (id),
    UNIQUE KEY uk_payroll_tx_decision_tx (transaction_id, producer_group),
    KEY idx_payroll_tx_decision_business (business_key, updated_at),
    CONSTRAINT ck_payroll_tx_decision_state CHECK (state IN ('COMMIT', 'ROLLBACK')),
    CONSTRAINT ck_payroll_tx_decision_batch CHECK (
        (state = 'COMMIT' AND batch_no IS NOT NULL) OR (state = 'ROLLBACK' AND batch_no IS NULL)
    )
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'A06 transactional message decisions';

CREATE TABLE payroll_item (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    batch_id        BIGINT       NOT NULL,
    tenant_id       VARCHAR(64)  NOT NULL,
    client_item_no  VARCHAR(64)  NOT NULL,
    payee_ref       VARCHAR(64)  NOT NULL COMMENT 'synthetic payee reference; never returned by API/MQ',
    payee_ref_mask  VARCHAR(96)  NOT NULL,
    amount_fen      BIGINT       NOT NULL,
    currency        CHAR(3)      NOT NULL,
    status          VARCHAR(24)  NOT NULL,
    created_at      DATETIME(3)  NOT NULL COMMENT 'UTC',
    updated_at      DATETIME(3)  NOT NULL COMMENT 'UTC',
    PRIMARY KEY (id),
    UNIQUE KEY uk_payroll_item_tenant_client_no (tenant_id, client_item_no),
    UNIQUE KEY uk_payroll_item_batch_client_no (batch_id, client_item_no),
    KEY idx_payroll_item_batch_status (batch_id, status, id),
    CONSTRAINT fk_payroll_item_batch FOREIGN KEY (batch_id) REFERENCES payroll_batch (id),
    CONSTRAINT ck_payroll_item_amount CHECK (amount_fen > 0),
    CONSTRAINT ck_payroll_item_currency CHECK (currency = 'CNY'),
    CONSTRAINT ck_payroll_item_status CHECK (status IN ('ACCEPTED', 'PENDING_PAYMENT'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'A06 unique payroll items (client item no unique across batches in a tenant)';

CREATE TABLE payroll_payment_task (
    id              BIGINT       NOT NULL AUTO_INCREMENT,
    task_no         VARCHAR(32)  NOT NULL,
    tenant_id       VARCHAR(64)  NOT NULL,
    batch_id        BIGINT       NOT NULL,
    item_id         BIGINT       NOT NULL,
    amount_fen      BIGINT       NOT NULL,
    currency        CHAR(3)      NOT NULL,
    payee_ref_mask  VARCHAR(96)  NOT NULL,
    status          VARCHAR(24)  NOT NULL COMMENT 'A06 only persists PENDING_PAYMENT; A07 advances it',
    created_at      DATETIME(3)  NOT NULL COMMENT 'UTC',
    updated_at      DATETIME(3)  NOT NULL COMMENT 'UTC',
    PRIMARY KEY (id),
    UNIQUE KEY uk_payroll_task_no (task_no),
    UNIQUE KEY uk_payroll_task_item (item_id),
    KEY idx_payroll_task_batch_status (batch_id, status),
    CONSTRAINT fk_payroll_task_batch FOREIGN KEY (batch_id) REFERENCES payroll_batch (id),
    CONSTRAINT fk_payroll_task_item FOREIGN KEY (item_id) REFERENCES payroll_item (id),
    CONSTRAINT ck_payroll_task_amount CHECK (amount_fen > 0),
    CONSTRAINT ck_payroll_task_currency CHECK (currency = 'CNY'),
    CONSTRAINT ck_payroll_task_status CHECK (status IN ('PENDING_PAYMENT'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'A06 unique pending-payment task per item';

CREATE TABLE payroll_inbox (
    id               BIGINT       NOT NULL AUTO_INCREMENT,
    consumer_group   VARCHAR(64)  NOT NULL,
    business_key     VARCHAR(160) NOT NULL,
    batch_no         VARCHAR(32)  NOT NULL,
    event_type       VARCHAR(32)  NOT NULL,
    message_id       VARCHAR(128) NOT NULL,
    outcome          VARCHAR(32)  NOT NULL,
    attempts         INT          NOT NULL DEFAULT 1,
    first_consumed_at DATETIME(3) NOT NULL COMMENT 'UTC',
    last_consumed_at  DATETIME(3) NOT NULL COMMENT 'UTC',
    PRIMARY KEY (id),
    UNIQUE KEY uk_payroll_inbox_consumer_business (consumer_group, business_key),
    KEY idx_payroll_inbox_batch (batch_no),
    CONSTRAINT ck_payroll_inbox_attempts CHECK (attempts >= 1)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'A06 durable consumer dedupe keyed by original business key';

CREATE TABLE payroll_tx_check_log (
    id               BIGINT       NOT NULL AUTO_INCREMENT,
    transaction_id   VARCHAR(128) NOT NULL,
    producer_group   VARCHAR(64)  NOT NULL,
    business_key     VARCHAR(160) NOT NULL,
    observed_state   VARCHAR(16)  NOT NULL COMMENT 'COMMIT / ROLLBACK / UNKNOWN',
    result_state     VARCHAR(16)  NOT NULL COMMENT 'state returned to broker',
    reason           VARCHAR(64)  NOT NULL,
    checked_at       DATETIME(3)  NOT NULL COMMENT 'UTC',
    PRIMARY KEY (id),
    KEY idx_payroll_check_tx (transaction_id, checked_at),
    KEY idx_payroll_check_business (business_key, checked_at),
    CONSTRAINT ck_payroll_check_observed CHECK (observed_state IN ('COMMIT', 'ROLLBACK', 'UNKNOWN')),
    CONSTRAINT ck_payroll_check_result CHECK (result_state IN ('COMMIT', 'ROLLBACK', 'UNKNOWN'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'A06 primary-DB transaction checkback evidence (no payload)';
