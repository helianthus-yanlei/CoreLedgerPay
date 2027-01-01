-- A01 运行时账号 bank_ledger_app 的最小权限（目标 schema：bank_ledger，来源主机：127.0.0.1）。
-- 本文件不包含任何口令。账号与迁移账号 bank_ledger_migrator 由 DBA 预先创建，口令由部署方保管：
--   CREATE USER 'bank_ledger_migrator'@'127.0.0.1' IDENTIFIED BY '<部署方口令>';
--   CREATE USER 'bank_ledger_app'@'127.0.0.1' IDENTIFIED BY '<部署方口令>';
--   GRANT ALL PRIVILEGES ON bank_ledger.* TO 'bank_ledger_migrator'@'127.0.0.1';
-- 然后以管理员执行本文件。
--
-- 权限原则：
--   历史表 journal / journal_entry / audit_log / account_event 只授 SELECT、INSERT（只追加，不能 UPDATE / DELETE）。
--   可变的当前态：account（余额与版本）、ledger_command（幂等结果引用）。
--   customer、subject 在 A01 只读/新增：SELECT、INSERT。

GRANT SELECT ON bank_ledger.subject TO 'bank_ledger_app'@'127.0.0.1';

GRANT SELECT, INSERT ON bank_ledger.customer TO 'bank_ledger_app'@'127.0.0.1';

GRANT SELECT, INSERT, UPDATE ON bank_ledger.account TO 'bank_ledger_app'@'127.0.0.1';

GRANT SELECT, INSERT ON bank_ledger.account_event TO 'bank_ledger_app'@'127.0.0.1';

GRANT SELECT, INSERT, UPDATE ON bank_ledger.ledger_command TO 'bank_ledger_app'@'127.0.0.1';

GRANT SELECT, INSERT ON bank_ledger.journal TO 'bank_ledger_app'@'127.0.0.1';

GRANT SELECT, INSERT ON bank_ledger.journal_entry TO 'bank_ledger_app'@'127.0.0.1';

GRANT SELECT, INSERT ON bank_ledger.audit_log TO 'bank_ledger_app'@'127.0.0.1';

-- A02 柜面与账户生命周期：
--   当前态可更新：teller_till、till_session、cash_slip、fund_hold
--   追加型（只 SELECT、INSERT）：cash_delivery_event、till_count、till_discrepancy、hold_event
GRANT SELECT, INSERT, UPDATE ON bank_ledger.teller_till TO 'bank_ledger_app'@'127.0.0.1';

GRANT SELECT, INSERT, UPDATE ON bank_ledger.till_session TO 'bank_ledger_app'@'127.0.0.1';

GRANT SELECT, INSERT, UPDATE ON bank_ledger.cash_slip TO 'bank_ledger_app'@'127.0.0.1';

GRANT SELECT, INSERT ON bank_ledger.cash_delivery_event TO 'bank_ledger_app'@'127.0.0.1';

GRANT SELECT, INSERT ON bank_ledger.till_count TO 'bank_ledger_app'@'127.0.0.1';

GRANT SELECT, INSERT ON bank_ledger.till_discrepancy TO 'bank_ledger_app'@'127.0.0.1';

GRANT SELECT, INSERT, UPDATE ON bank_ledger.fund_hold TO 'bank_ledger_app'@'127.0.0.1';

GRANT SELECT, INSERT ON bank_ledger.hold_event TO 'bank_ledger_app'@'127.0.0.1';

-- A03-R1: transfer_order is the persistent per-payer business-number guard for incoming transfers.
-- Current-state table: INSERT claim first, then UPDATE journal_no in the same transaction.
-- Runtime account gets SELECT, INSERT, UPDATE only (no DELETE); it must never delete a claim.
GRANT SELECT, INSERT, UPDATE ON bank_ledger.transfer_order TO 'bank_ledger_app'@'127.0.0.1';

-- A05: sensitive_field stores only SM4-GCM ciphertext, masked value and HMAC blind index (never plaintext).
-- Current-state table: upsert on first protection and on explicit rotation re-encryption. Runtime account has SELECT, INSERT, UPDATE only (no DELETE).
GRANT SELECT, INSERT, UPDATE ON bank_ledger.sensitive_field TO 'bank_ledger_app'@'127.0.0.1';
