-- A04 IAM runtime account minimal privileges (target schema: bank_iam; host: 127.0.0.1).
-- ASCII-only comments: Windows PowerShell 5.1 reads UTF-8 without BOM as ANSI.
-- iam_auth_audit is append-only (SELECT, INSERT only). iam_grant needs DELETE for grant revocation.
GRANT SELECT, INSERT ON bank_iam.iam_tenant TO 'bank_iam_app'@'127.0.0.1';
GRANT SELECT, INSERT, UPDATE ON bank_iam.iam_principal TO 'bank_iam_app'@'127.0.0.1';
GRANT SELECT, INSERT ON bank_iam.iam_role TO 'bank_iam_app'@'127.0.0.1';
GRANT SELECT, INSERT, DELETE ON bank_iam.iam_grant TO 'bank_iam_app'@'127.0.0.1';
GRANT SELECT, INSERT ON bank_iam.iam_auth_audit TO 'bank_iam_app'@'127.0.0.1';
