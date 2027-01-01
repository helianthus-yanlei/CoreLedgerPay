-- A03-R1 P0-01：行内转账 (付款账户, 转账业务号) 本地事务持久化防重。
--
-- 背景：ledger_command 主键 (client_id, action, biz_no) 只提供“调用方 + 动作 + 业务号”的结果隔离与重放；
-- 请求头 X-Client-Id 由调用方自报，更换它不得让同一付款账户的同一转账业务号再次入账（00-core 第 50 行）。
-- 本表以 PRIMARY KEY (payer_account_id, transfer_no) 在本地事务内占位：
--   * 转账事务开始时 INSERT（journal_no 先为 NULL），成功后同事务 UPDATE 回填凭证号；失败/回滚自动释放占位；
--   * 并发（含不同调用方并发首发）由 InnoDB 唯一键串行化，只有一个事务能成功提交；
--   * 不把业务号设为全局唯一：不同付款账户可以合法使用同一业务号；
--   * client_id / request_digest 仅用于判定“原调用方同参重放 / 原调用方异参冲突 / 其他调用方冲突”，其他调用方不会取得凭证。
-- 运行账号仅授予 SELECT、INSERT、UPDATE（无 DELETE），见 runtime-grants.sql。
--
-- 升级前已成功的转账：从只追加的历史凭证回填。若历史数据中同一 (payer_account_id, transfer_no) 对应多张 TRANSFER 凭证
-- （历史重复扣款），下方 INSERT 会因 PRIMARY 冲突（MySQL 1062）失败并阻断迁移：不选择、不合并、不改写任何历史账。
-- 升级前先执行以下报告查询（必须返回 0 行才可升级）：
--   SELECT e.account_id AS payer_account_id, j.biz_no, COUNT(*) AS voucher_count,
--          GROUP_CONCAT(j.journal_no ORDER BY j.journal_no) AS journals
--   FROM journal j
--   JOIN journal_entry e ON e.journal_no = j.journal_no AND e.side = 'DEBIT' AND e.sign = 1
--   WHERE j.journal_type = 'TRANSFER'
--   GROUP BY e.account_id, j.biz_no
--   HAVING COUNT(*) > 1;

CREATE TABLE transfer_order (
    payer_account_id VARCHAR(64) NOT NULL COMMENT '付款账户（扣方）',
    transfer_no      VARCHAR(64) NOT NULL COMMENT '转账业务号，大小写不敏感（与 utf8mb4_0900_ai_ci 一致）',
    journal_no       VARCHAR(64) NULL COMMENT '成功入账的 TRANSFER 凭证号；同事务内回填',
    client_id        VARCHAR(64) NOT NULL COMMENT '首次成功入账的调用方（仅用于原调用方重放/冲突判定）',
    request_digest   CHAR(64)    NOT NULL COMMENT '规范化请求指纹 SHA-256（与 ledger_command 转账指纹一致）',
    created_at       DATETIME(3) NOT NULL COMMENT 'UTC',
    updated_at       DATETIME(3) NOT NULL COMMENT 'UTC',
    PRIMARY KEY (payer_account_id, transfer_no),
    UNIQUE KEY uk_transfer_order_journal_no (journal_no)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'A03-R1 行内转账(付款账户,业务号)唯一业务占位';

-- 历史成功转账回填：每个 TRANSFER 凭证的借方（付款方）分录决定付款账户；口令/摘要/调用方取自该凭证对应的成功指令。
INSERT INTO transfer_order (payer_account_id, transfer_no, journal_no, client_id, request_digest, created_at, updated_at)
SELECT e.account_id, j.biz_no, j.journal_no, c.client_id, c.request_digest, j.recorded_at, j.recorded_at
FROM journal j
JOIN journal_entry e ON e.journal_no = j.journal_no AND e.side = 'DEBIT' AND e.sign = 1
JOIN ledger_command c ON c.client_id = j.client_id
                     AND c.action = 'TRANSFER'
                     AND c.biz_no = j.biz_no
                     AND c.result_ref = j.journal_no
WHERE j.journal_type = 'TRANSFER'
  AND NOT EXISTS (SELECT 1 FROM transfer_order t WHERE t.payer_account_id = e.account_id AND t.transfer_no = j.biz_no);
