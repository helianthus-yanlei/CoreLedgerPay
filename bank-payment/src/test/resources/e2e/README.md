# A06 isolated end-to-end runbook

The script `a06-e2e.ps1` creates one uniquely named directory under `%TEMP%`, starts its own temporary MySQL
(`sql/mysql/payment/test-mysql.ps1`, port 13317 with an ownership marker), Redis 5.0.14.1 (port 16389), Apache
RocketMQ 5.3.2 nameserver/broker (19877/10921), and IAM/Gateway/Ledger/Payment JARs on 18111/18110/18112/18113.
It never connects to the existing 3306 MySQL instance and never reuses a pre-existing MySQL data directory.

Prerequisites:

1. JDK 17 at `D:\soft\openjdk17`; MySQL 8.4 binaries under `D:\mysql\bin`.
2. Build the four executable JARs with JDK 17: `mvn.cmd -B -pl bank-iam,bank-ledger,bank-gateway,bank-payment -am package -DskipTests`.
3. Tools outside the repository: extract `rocketmq-all-5.3.2-bin-release.zip` to
   `<ToolsDir>\rocketmq-5.3.2\rocketmq-all-5.3.2-bin-release`; place `redis-server.exe` and `redis-cli.exe`
   (5.0.14.1) in `<ToolsDir>\redis-5.0.14.1`. The script does not download or delete tools.

Run:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File bank-payment\src\test\resources\e2e\a06-e2e.ps1
```

Output is a PASS/FAIL line per check. Logs are retained under `D:\DeepSeekWork\bank-a06-logs\<runId>`; all
credentials, JWT/TLS/data keys and synthetic inputs are generated per run outside the repository. The final
`finally` stops the processes it started, stops its owned MySQL through the ownership-checked script, removes its
unique temp directory only after checking `.a06-e2e-owner`, and leaves logs for review. It does not clean logs.

Covered checks include gateway-to-payment routing, live IAM token audience and forged headers, upstream
paid/unapproved records, strict malformed JSON/amount handling, same/different request replay, cross-batch item
dedupe, concurrent submissions and explicit rollback, real Broker checkback, primary DB outage returning
`UNKNOWN` followed by convergence, consumer process kill/restart, durable scanner redelivery plus duplicate
delivery, Redis outage/recovery, paging/masking/cross-tenant isolation, SQL task integrity and log redaction.

For the real-broker Maven IT (not part of default surefire):

```powershell
# with an isolated bank_payment_test env loaded and RocketMQ nameserver on 127.0.0.1:19876
mvn.cmd -B -pl bank-payment -am test -Dtest=A06RealBrokerIT -Dsurefire.failIfNoSpecifiedTests=false
```
