-- A06 bank_payment_app least privilege for schema bank_payment (source host 127.0.0.1).
-- No credentials in this file. The deployer creates bank_payment_migrator / bank_payment_app separately.
-- Runtime rows are business evidence: no DELETE privilege is granted.

GRANT SELECT, INSERT, UPDATE ON bank_payment.payroll_batch TO 'bank_payment_app'@'127.0.0.1';
GRANT SELECT, INSERT, UPDATE ON bank_payment.payroll_tx_decision TO 'bank_payment_app'@'127.0.0.1';
GRANT SELECT, INSERT, UPDATE ON bank_payment.payroll_item TO 'bank_payment_app'@'127.0.0.1';
GRANT SELECT, INSERT, UPDATE ON bank_payment.payroll_payment_task TO 'bank_payment_app'@'127.0.0.1';
GRANT SELECT, INSERT, UPDATE ON bank_payment.payroll_inbox TO 'bank_payment_app'@'127.0.0.1';
GRANT SELECT, INSERT ON bank_payment.payroll_tx_check_log TO 'bank_payment_app'@'127.0.0.1';
