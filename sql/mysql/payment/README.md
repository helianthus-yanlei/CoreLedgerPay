# bank-payment migrations (A06)

`V1__payroll_acceptance.sql` creates payment-owned tables only. Apply versioned `V*.sql` files in filename order
to the isolated `bank_payment` schema with the migrator account, then apply `runtime-grants.sql` as an administrator.
The runtime account `bank_payment_app` receives only DML needed by acceptance/distribution and has no `DELETE`.

The migration stores synthetic payee references for the future payment stage and a mask for all queries/messages.
It contains no test account, password, JWT secret, or real card/credential data.

The comprehensive A06 setup/rerun commands and isolated resource cleanup live in
`bank-payment/src/test/resources/e2e/README.md` and the final `docs/implementation/A06-report.md`.
