# A03-R1 缺陷修复报告

- 任务编号：A03-R1（对应 [docs/agents/A03-review.md](../agents/A03-review.md) 首轮退回：P0-01 变更调用方头重复扣款、P1-02 转账中途故障缺少统一安全 5xx 业务错误）
- 实施角色：DeepSeek Harness（工程实施 Agent）
- 工程目录：`D:\java--files\Bank`；报告时间：2027-01-01（Asia/Shanghai）
- 状态：**待 Codex 复验**。未进入 A04，未提交、未推送。

## 1. 结论摘要

- **P0-01 已修**：新增版本化迁移 [V5__transfer_order_guard.sql](<D:\java--files\Bank\sql\mysql\ledger\V5__transfer_order_guard.sql>) 与 `transfer_order` 表，主键 `(payer_account_id, transfer_no)`。转账在同一本地事务内先插入 `(付款账户, 转账业务号)` 占位（成功后回填凭证号；失败/回滚自动释放）。跨调用方、并发首发、串行重发、金额/收款人/大小写变更、自报 `X-Client-Id` 变更均无法令同一付款账户的同一业务号再次入账；不使用进程锁，不是“先查后写”的事后检查，也不依赖请求头。原调用方同参重放（`replayed=true` 原凭证）与异参 `409 IDEMPOTENCY_CONFLICT` 保留；其他调用方一律 `409 TRANSFER_NUMBER_CONFLICT`，响应不含 `journalNo`/`replayed` 或任何 `JRN-`，其他调用方查单仍 404。不同付款账户可合法复用同一业务号（不是全局唯一）。升级前历史成功单由 V5 从历史 TRANSFER 凭证回填；历史存在重复时 V5 以 1062 失败阻断、不改写历史账；应用不自动修账。
- **P1-02 已修**：转账处理中未预期的内部异常由 `TransferController` 转为 `TransferOutcomeUnknownException`，`ApiExceptionHandler` 统一返回 **HTTP 500** 安全错误体 `{code:"TRANSFER_OUTCOME_UNKNOWN", message, traceId, bizNo:原业务号, retryable:true}`；不回显底层 SQL/异常消息，不断言失败、不建议换号。新增真实 HTTP 回归（`@MockitoSpyBean AccountMapper` 测试专用注入，**生产代码无任何故障开关**）在付款方余额已更新、收款方余额写入前抛错：双方余额/版本、凭证、分录、指令、业务占位、审计全部回滚；故障解除后原业务号同参重试成功一次，重放 `replayed=true`，原调用方查单 200、其他调用方查单 404/重发 409。原 `TransferFaultInjectionTest`（分录写入前故障、死锁有限重试/耗尽）原样保留并通过。
- **验证**：先写 5 个失败回归（修复前 **2 失败 + 3 错误**）→ 修复后 `bank-ledger` verify **70/70（原 65 + 新增 5），退出码 0**；最终全仓 `mvn.cmd -B clean verify` **退出码 0，8 个 reactor 项全部 SUCCESS，80 个测试全部通过（ledger 70 + 其余 5 模块 10），0 失败、0 错误、0 跳过**，总耗时 1:03 min（Finished 2027-01-01T15:42:53+08:00）。
- **迁移兼容性实测**（临时实例 scratch schema）：单条升级前历史成功单 → V5 `SOURCE` 退出码 0，回填 1 条占位且凭证/调用方匹配，历史凭证与指令各 1 未改；同一付款账户同号两张历史凭证 → V5 退出码 1，`ERROR 1062 (23000) at line 36 … Duplicate entry 'ACC-MIG-PAYER-LEGACY-DUP-1' for key 'transfer_order.PRIMARY'`，`transfer_order` 0 行、历史 `journals=2 entries=4 commands=2` 原样未动。
- **终版独立 SQL**：重放差异、失衡凭证、少分录凭证、冻结不一致、非法余额、销户/关班本地证据类不变量全部 **0**；`transfer_commands=169`、`transfer_journals=169`、`transfer_orders=169`，`claims_without_journal=0`、`claim_journal_mismatch=0`、`transfer_journal_without_claim=0`、`command_result_matched=169`；CNY 借/贷各 **5,326,400 分（各 309 条）**。
- 仅改 `bank-ledger`（3 个主代码文件 + 1 个新异常类 + 2 个新 Mapper 文件 + 2 个新测试类）与 `sql/mysql/ledger`（新增 V5、追加最小运行权限），并新增本报告；**未改 V1–V4、未改历史账、未改 `test-mysql.ps1`、未改任何 README、验收文档、POM、`application*.yml`、其他模块**。

## 2. 基线、外部改动与复现

- 基线：A03 首轮交付已由 Codex 独立验收并退回（[docs/agents/A03-review.md](../agents/A03-review.md)，15:17:11）。外部同期变更原样保留：根 `README.md` 与 `docs/agents/A03-review.md`（15:17:11）；A03-R1 开始前无 `java.exe`、无临时 MySQL 实例/目录，现有 3306 MySQL 服务 Running（PID 6868/8212）。
- 先写失败回归（未改生产代码/未加 V5 时运行 `mvn.cmd -B -pl bank-ledger -am test '-Dtest=TransferBusinessGuardIntegrationTest,TransferHttpFaultIntegrationTest' '-DfailIfNoSpecifiedTests=false'`）：

```text
退出码 1：Tests run: 5, Failures: 2, Errors: 3, Skipped: 0
- changingCallerHeaderCannotDebitSamePayerTwiceOrLeakOriginalVoucher（失败）：仅将 X-Client-Id 改为 OTHER，期望 409，实际 200（replayed=false，重复扣款）
- concurrentFirstSubmissionsByDifferentCallersDebitSamePayerOnlyOnce（失败）：8 个不同调用方并发首发同一付款账户同号，出现多个 200 成功
- preUpgradeHistoricalSuccessfulTransfer…、sameBusinessNumberOnDifferentPayerAccounts…（错误）：修复前不存在 transfer_order / 迁移回填，BadSqlGrammar
- TransferHttpFaultIntegrationTest.httpFailureAfterPayerBalanceUpdated…（错误）：未预期 RuntimeException 返回 Spring Boot 默认 500 响应体，无 code/bizNo/traceId（JsonNode.get("code") 为 null）
```

## 3. 修复内容

### 3.1 P0-01 · 同一付款账户 + 转账业务号的本地事务持久化防重（跨调用方）

- **迁移 V5（新增，不改旧迁移）**：`transfer_order(payer_account_id, transfer_no, journal_no, client_id, request_digest, created_at, updated_at)`，`PRIMARY KEY (payer_account_id, transfer_no)`，`UNIQUE KEY uk_transfer_order_journal_no (journal_no)`，`utf8mb4_0900_ai_ci`（业务号/账户 ID 大小写不敏感，与现有唯一键语义一致）。**不设外键**：避免占位 INSERT 对付款账户加 S 锁与随后余额 UPDATE 的 X 锁形成 S→X 死锁（实现过程中实测并发退化的根因，详见第 6 节）。
- **最小运行权限**：`runtime-grants.sql` 末尾追加 `GRANT SELECT, INSERT, UPDATE ON bank_ledger.transfer_order TO 'bank_ledger_app'@'127.0.0.1';`（无 DELETE；追加块为纯 ASCII，原因见第 6 节）。实测运行账号 `UPDATE … WHERE 1=0` 允许（0 行），`DELETE FROM transfer_order WHERE 1=0` 被 MySQL 以 **1142** 拒绝。
- **同一本地事务（`TransferService.doTransfer`）**：`ledger_command(client, TRANSFER, transferNo)` 占位 → 非锁定预检付款/收款账户存在性（未知账户稳定 404）→ 插入 `transfer_order` 占位（`journal_no=NULL`）→ 按 `account_id` 升序锁定双方账户 → 全部业务校验 → `InternalPostingService` 记账（余额、复式凭证、分录、内部指令、审计）→ 回填 `transfer_order.journal_no`（必须更新 1 行，否则抛异常整事务回滚，不自动修账）→ 回填 `ledger_command.result_ref` → 审计 `TRANSFER_POSTED`。任一步异常/拒绝/回滚都会连同占位整体回滚，失败或被拒的交易不占用业务号。
- **并发与跨调用方语义**（`TransferService.transfer` 异常分流）：
  - `ledger_command.PRIMARY` 冲突（同一调用方 + 业务号，事务已回滚）→ 原逻辑：同参读取原凭证返回 `replayed=true`；异参 `409 IDEMPOTENCY_CONFLICT` + 审计冲突。
  - `transfer_order.PRIMARY` 冲突（同一付款账户 + 业务号已被成功入账，事务已完整回滚）→ 读取已提交占位：**占位持有调用方与请求指纹均匹配**才重放原凭证（`replayed=true`，审计 `IDEMPOTENT_REPLAY`）；**占位持有调用方匹配但内容不同** → `409 IDEMPOTENCY_CONFLICT`；**调用方不同**（无论内容、金额、收款人、大小写）→ 审计 `TRANSFER_NUMBER_CONFLICT` 并返回 **`409 TRANSFER_NUMBER_CONFLICT`**，错误体仅含 `code/message/traceId/bizNo/retryable`，不含 `journalNo`、`replayed` 或原凭证号，不泄露占位持有者。占位缺失凭证引用等不一致数据不自动修账，抛 `IllegalStateException` → 安全 500。
  - 其他完整性错误仍为 `422 LEDGER_INTEGRITY_VIOLATION`；`PessimisticLockingFailureException` 仍仅整事务有限重试（总尝试 4 次）→ 耗尽 `409 TRANSFER_BUSY`（retryable=true）。
- **保留的隔离与大小写策略**：`ledger_command` 按 `(client_id, action, biz_no)` 继续用于查单/重放隔离；`Digests.canonicalKey` 指纹与数据库 CI 唯一键一致（业务号/账户/调用方大小写变体：同参重放、异参冲突、跨调用方冲突）。`transfer_order` 存储首次提交原文，比较由数据库 CI 排序规则完成。
- **合法同号**：`(payer_account_id, transfer_no)` 才是防重域，不是全局业务号唯一。不同调用方/不同付款账户使用同一业务号各自独立入账、各自重放与查单。**同一调用方**复用自己已占用的业务号去转另一个付款人，按既有 `调用方 + 业务号` 幂等键返回 `409 IDEMPOTENCY_CONFLICT`（既有语义，本轮保留）。
- **升级前历史成功单**：V5 的 `INSERT … SELECT` 从 `journal(TRANSFER)` + 借方分录（`side='DEBIT' AND sign=1`）确定 `(payer_account_id, biz_no)`，从对应成功 `ledger_command`（`client_id/action/biz_no/result_ref` 匹配）取调用方与指纹，`recorded_at` 作为时间回填；`NOT EXISTS` 跳过已存在占位。历史回填后：原调用方（含大小写变体）重放返回原凭证且不再入账；其他调用方对同一付款账户 + 历史业务号得到 `409 TRANSFER_NUMBER_CONFLICT` 不泄露原凭证；原调用方异参 `409 IDEMPOTENCY_CONFLICT`。
- **历史重复时阻断**：若历史存在同一 `(payer_account_id, transfer_no)` 对应多张 TRANSFER 凭证，回填 `INSERT…SELECT` 因 `PRIMARY` 冲突失败（1062），不选择、不合并、不改写任何历史账；V5 注释内置升级前报告查询（按付款账户 + 业务号统计 `HAVING COUNT(*) > 1`，需 0 行才可升级）。应用运行期不自动修复任何歧义/不一致数据。
- **同一调用方现金与转账共用业务号的现行语义（说明，未改动）**：存款/支取与转账的内部记账都写入 `ledger_command(client_id, 'INTERNAL_POST', biz_no)`。因此同一调用方用同一号码先做存款再做转账（或反向）时，第二笔会因内部 `INTERNAL_POST` 键/指纹不同得到 `409 IDEMPOTENCY_CONFLICT`（A03 验收观察项）。本轮新增的 `transfer_order` 仅防止“同一付款账户 + 转账业务号”被重复转账，不放宽也不改变上述内部防重；不同调用方之间的同号存款/转账（现有 `transactionQueryIsScopedByCallerAndBusinessTypeWithoutLeakage` 用例）仍各自独立。

### 3.2 P1-02 · 转账未预期异常的統一安全 5xx 业务错误

- 新增 `domain/TransferOutcomeUnknownException`（携带原 `bizNo`、`traceId`、异常类型）。
- `TransferController.transfer`：`LedgerException` 原样抛出交给既有处理器；任何其他 `RuntimeException` 记录安全日志（仅 `traceId`、`bizNoPresent`、异常类名，不记录驱动消息/SQL/堆栈）并抛 `TransferOutcomeUnknownException(request.transferNo(), traceId, ex.getClass().getName())`。
- `ApiExceptionHandler` 新增处理器：HTTP **500**，`ErrorResponse("TRANSFER_OUTCOME_UNKNOWN", "转账处理发生内部异常，结果未知；请使用原业务号与同一调用方查询交易结果，确认未入账后再以原业务号安全重试，切勿更换业务号", traceId, bizNo, true)`。语义：不断言失败、不建议换号、不泄露底层细节；事务内抛出的异常已经由 `TransactionTemplate` 完整回滚（测试验证），客户端可用原业务号同参安全重试或原调用方查单。
- **无生产故障开关**：生产主代码不含任何故障注入分支/配置；故障仅由测试用 `@MockitoSpyBean AccountMapper` 经 `SqlSessionTemplate.getMapper` 委托真实 Mapper，在第 2 次 `updateBalance`（收款方/贷方余额写入前；通过循环开户保证付款方 `account_id` 排序在前，使第 1 次即付款方扣减）抛错注入。原 `TransferFaultInjectionTest`（分录写入前异常、死锁有限重试/耗尽）保留不变并通过。

## 4. 修改文件清单（A03-R1）

修改（既有）：

- `bank-ledger/src/main/java/com/example/bank/ledger/service/TransferService.java`（占位防重、冲突/重放分流、存在性预检、回填与不自动修账）
- `bank-ledger/src/main/java/com/example/bank/ledger/api/TransferController.java`（未预期异常转安全 500 业务异常）
- `bank-ledger/src/main/java/com/example/bank/ledger/api/ApiExceptionHandler.java`（`TRANSFER_OUTCOME_UNKNOWN` 500 处理器）
- `sql/mysql/ledger/runtime-grants.sql`（仅追加 transfer_order 的最小权限，纯 ASCII 注释块）

新增：

- `sql/mysql/ledger/V5__transfer_order_guard.sql`（新表 + 历史回填 + 重复阻断说明/报告查询）
- `bank-ledger/src/main/java/com/example/bank/ledger/repository/TransferOrderMapper.java`、`bank-ledger/src/main/resources/mapper/TransferOrderMapper.xml`
- `bank-ledger/src/main/java/com/example/bank/ledger/domain/TransferOutcomeUnknownException.java`
- `bank-ledger/src/test/java/com/example/bank/ledger/TransferBusinessGuardIntegrationTest.java`（4 个真实 HTTP 用例）
- `bank-ledger/src/test/java/com/example/bank/ledger/TransferHttpFaultIntegrationTest.java`（1 个真实 HTTP 故障用例）
- `docs/implementation/A03-R1-report.md`（本报告）

共 10 个代码/迁移/测试文件 + 本报告。未改动（保留）：根 `pom.xml`、`bank-ledger/pom.xml`、`application*.yml`、`sql/mysql/ledger/V1–V4`、`test-mysql.ps1`、`mysql-owner-check.ps1`、sql README、根/模块 README、`docs/agents/A03-review.md` 与 plan、`docs/00–05*.md`、A00–A03 历史报告、其他 6 个模块。既有测试 65 个全部原样保留（本轮未修改任何既有测试断言）。

## 5. 验证结果

### 5.1 命令、退出码与测试计数

| 命令（仓库根，OpenJDK 17.0.2 / Maven 3.9.16，隔离临时 MySQL 8.4.11，全新 schema） | 退出码 | 结果 |
| --- | ---: | --- |
| `test-mysql.ps1 -Action init`（隔离实例、随机口令，仅回环 127.0.0.1:13306） | 0 | 初始化自有实例 |
| `mvn.cmd -B -pl bank-ledger -am test '-Dtest=TransferBusinessGuardIntegrationTest,TransferHttpFaultIntegrationTest' '-DfailIfNoSpecifiedTests=false'`（修复前） | 1 | **5 个测试：2 失败、3 错误**（见第 2 节） |
| 同命令（修复后、reset 应用 V5 与授权） | 1 → 修正测试预期后 0 | 首次 2 失败为测试自身预期问题（硬编码余额、cross caller 选了已占用自身业务号键的 caller2）；修正后 5/5 通过（`a03r1-targeted-2.log`） |
| `test-mysql.ps1 -Action reset`（V1–V5 全部应用 + 最小授权） | 0 | `applied migrations: V1…V5`；`tables=17 subjects=5` |
| `mvn.cmd -B -pl bank-ledger -am verify`（首次，含既有测试） | 1 | 70 个测试中 3 失败（既有 `TransferIntegrationTest`：未知付款人 422 应为 404；并发成功 26/100、双向出现 409 而非 422——外键 S→X 死锁所致，见第 6 节） |
| 修复外键与存在性预检后 `mvn.cmd -B -pl bank-ledger -am verify` | **0** | `bank-ledger` **70/70**（`ledger-verify-2.log`） |
| `mvn.cmd -B clean verify`（reset 后最终） | **0** | 8 项 SUCCESS，**80/80**（ledger 70 + 其余 10），`Total time: 01:03 min`，`Finished at: 2027-01-01T15:42:53+08:00`，无 `[ERROR]`（`full-verify-a03r1.log`） |

最终 Reactor 摘要：`bank-parent SUCCESS [0.140 s]`、`bank-contracts SUCCESS [1.251 s]`、`bank-gateway SUCCESS [9.682 s]`、`bank-iam SUCCESS [6.101 s]`、`bank-ledger SUCCESS [27.654 s]`、`bank-payment SUCCESS [6.243 s]`、`bank-channel-mock SUCCESS [6.187 s]`、`bank-clearing SUCCESS [6.166 s]`、`BUILD SUCCESS`。

测试计数：gateway 2 + iam 2 + **ledger 70** + payment 2 + channel-mock 2 + clearing 2 = **80**，失败 0、错误 0、跳过 0。`bank-ledger` 各类最终耗时：`A02AppendOnlyAndConsistencyTest` 2 (4.398 s)、`A03ConsistencyAndPaginationTest` 2 (3.570 s)、`AccountClosureStandInTest` 2 (1.173 s)、`AccountLifecycleIntegrationTest` 5 (0.651 s)、`AccountOpeningIntegrationTest` 7 (0.209 s)、`ClosureLocalEvidenceStandInTest` 3 (0.671 s)、`CustomerReferenceAndAccountMaskingTest` 2 (0.068 s)、`HoldConcurrencyTest` 1 (0.066 s)、`InternalPostingServiceTest` 5 (0.140 s)、`LedgerApplicationTests` 2 (0.039 s)、`LedgerReplayAndPermissionTest` 3 (0.056 s)、`PostingAvailableBalanceTest` 1 (0.028 s)、`PostingInputSnapshotTest` 3 (0.045 s)、`PostingIntegrityClassificationTest` 1 (1.332 s)、`PostingRollbackTest` 2 (0.856 s)、`SessionCloseAndDeliverySerializationTest` 4 (1.082 s)、`StrictJsonAmountIntegrationTest` 4 (0.703 s)、`TellerCashIntegrationTest` 7 (0.930 s)、**`TransferBusinessGuardIntegrationTest` 4 (0.670 s)**、`TransferFaultInjectionTest` 2 (0.337 s)、**`TransferHttpFaultIntegrationTest` 1 (1.058 s)**、`TransferIntegrationTest` 7 (2.183 s)。

### 5.2 A03-R1 新增回归覆盖

- `TransferBusinessGuardIntegrationTest`（4，真实 HTTP）：
  1. `changingCallerHeaderCannotDebitSamePayerTwiceOrLeakOriginalVoucher`：A 存 100000 → A→B 100000（A=0、B=100000）→ 默认调用方 `RV-ONCE` B→A 50000 成功一次（A=50000、B=50000）；同参重放 200 `replayed=true` 原凭证；**仅改 `X-Client-Id: OTHER`** → 409 `TRANSFER_NUMBER_CONFLICT`、体无 `journalNo`/`replayed`/`JRN-`；其他调用方串行重发、改金额 50001、改收款人、业务号小写、小写业务号+`Other` 头全部 409 且无凭证泄露；每次后断言 A=50000、B=50000、仅 1 张 `TRANSFER` 凭证、`ledger_command(TRANSFER)` 1 条、`transfer_order` 1 条且 `journal_no` 为原凭证并归属付款方 B；原调用方异参（金额/收款人）409 `IDEMPOTENCY_CONFLICT`；OTHER 查单 404、原调用方查单 200 原凭证；`TRANSFER_NUMBER_CONFLICT` 审计 ≥1 条。
  2. `concurrentFirstSubmissionsByDifferentCallersDebitSamePayerOnlyOnce`：8 个不同调用方并发首发同一付款账户 + 同业务号（各 20000，付款方 100000）：恰 1 个 200（`replayed=false`）、7 个 409 `TRANSFER_NUMBER_CONFLICT` 且无 `journalNo`；A=80000、B=20000；仅 1 张凭证/2 条分录/1 条 `TRANSFER` 指令；`transfer_order` 1 行且 `client_id` 为胜出调用方；胜出方可重放与查单，失败调用方查单均 404、串行重试仍 409；再次断言仅扣一次。
  3. `sameBusinessNumberOnDifferentPayerAccountsIsLegalAndIsolated`：调用方 1（A→B 2000）与调用方 2（C→D 3000）并发使用同一业务号：均 200、凭证不同、`replayed=false`；A=48000/B=2000/C=47000/D=3000；`journal(TRANSFER, 同号)=2`、`transfer_order(同号)=2`；各自重放与查单只得到自己的凭证；第三调用方对付款账户 A 重试同号 → 409 `TRANSFER_NUMBER_CONFLICT` 无泄露、A/B 不变、凭证仍 2；调用方 2 复用自己已占用业务号改付款人 → 409 `IDEMPOTENCY_CONFLICT`（既有语义）。
  4. `preUpgradeHistoricalSuccessfulTransferIsProtectedAfterBackfillWithoutRewritingHistory`：直接写入与升级前一致的已成功转账历史（`ledger_command(TRANSFER)` + `TRANSFER` 凭证 + 借/贷两条分录 + 余额变动，`transfer_order` 无占位）→ 执行与 V5 相同的回填 SQL → 占位恢复为原凭证/原调用方；原调用方原样与大小写变体重放均 200 `replayed=true` 原凭证；其他调用方原样/小写/改金额均 409 `TRANSFER_NUMBER_CONFLICT` 无凭证泄露；原调用方改金额 409 `IDEMPOTENCY_CONFLICT`；历史仅 1 张原凭证、原 `client_id` 与 `journal_no` 未改、余额 90000/10000 不变、`ledger_command(TRANSFER, 历史号)=1`。
- `TransferHttpFaultIntegrationTest`（1，真实 HTTP + `@MockitoSpyBean AccountMapper`）：
  - `httpFailureAfterPayerBalanceUpdatedReturnsSafe5xxAndOriginalNumberRetryOrQuerySucceeds`：确保付款方 `account_id` 排序在前；第 1 次 `updateBalance` 真实扣减付款方、第 2 次（收款方）抛 `RuntimeException`；HTTP **500**，`code=TRANSFER_OUTCOME_UNKNOWN`、`bizNo=原 transferNo`、`traceId=请求 X-Trace-Id`、`retryable=true`、message 含“原业务号”，响应文本不含 `injected/sql/exception/stack`；`updateBalance` 调用恰 2 次；双方余额/版本、凭证、`TRANSFER`/`INTERNAL_POST` 指令、`transfer_order` 占位、审计均为 0/不变。重置 spy 后原业务号同参重试 200 `replayed=false` 新凭证，A=70000/B=30000，1 张凭证 2 条分录，占位 1 行 `journal_no` 与新凭证一致且 `client_id` 为原调用方；再次重放 200 `replayed=true` 同凭证；原调用方查单 200 原凭证；其他调用方查单 404、重发同参 409 `TRANSFER_NUMBER_CONFLICT` 无 `journalNo`，余额与凭证数不变。

### 5.3 既有专项与回归（本轮全部通过）

- `TransferIntegrationTest`（7，保留）：§5 步骤 1–3、校验（同账户/同客户/非客户账户/未知账户/币种/金额严格整数/重复字段/状态）、查单隔离、大小写、**100 并发同号（created=1 / replayed=99，1 张凭证）**、**100 个不同号各 20 元竞争 1000 元（成功 50、422 `INSUFFICIENT_FUNDS` 50、其他 0，A=0、B=100000）**、**双向各 50 笔并发（全部 200/422，A+B=100000 守恒、与成功笔数公式一致、无负余额/失衡）**。
- `TransferFaultInjectionTest`（2，保留原分录故障用例）：分录写入前异常全回滚+同号重试成功+再重放；死锁注入前 2 次失败第 3 次成功（写入调用 4 次、1 张凭证）；持续死锁 4 次尝试后 409 `TRANSFER_BUSY` 零副作用、原号重试成功。占位防重下上述回滚/重试路径仍全部通过。
- `A03ConsistencyAndPaginationTest`（2）、其余 A01/A02/A02-R1/A03 既有测试全部通过；无跳过、禁用或删除。

## 6. 实现过程中的问题与修正（如实记录）

1. **Windows PowerShell 5.1 读取 UTF-8 注释导致追加 GRANT 被跳过**：`test-mysql.ps1` 以 `powershell.exe` 运行，`Get-Content -Raw`（无 `-Encoding UTF8`）把 UTF-8 无 BOM 的 `runtime-grants.sql` 当作 ANSI 解码；追加块的中文注释末尾字节与换行被错误配对，`GRANT … transfer_order` 被并入 `--` 注释行，运行账号对该表 SELECT/INSERT/UPDATE 全被拒（测试报 `command denied … transfer_order`，转账返回 500）。修正：仅将追加的注释/授权块改为**纯 ASCII**（旧行与脚本均未改），reset 后 `SHOW GRANTS` 确认授权存在，测试通过。
2. **`transfer_order` 外键导致并发 S→X 死锁**：首版迁移对 `account` 与 `journal` 建外键。并发 100 笔时占位 INSERT 对付款账户取得 S 锁，随后各事务升级为余额 UPDATE 的 X 锁，发生死锁与有限重试耗尽（实测 100 笔竞争仅 26 笔成功、双向用例出现 409 `TRANSFER_BUSY` 而非 422）。修正：V5 去掉两个外键（主键/唯一键已满足防重与凭证唯一映射，占位正确性由同一本地事务与应用校验保证），并在占位前增加账户存在性非锁定预检以保持未知账户 404；修正后 100 笔竞争恢复 50 成功/50 余额不足，双向全部 200/422，70/70 通过。
3. **新测试预期修正（测试代码，非放宽功能）**：`assertGuardState` 增加期望余额参数（原硬编码第一用例的 50000/50000 被并发用例复用）；不同付款人用例中 `caller2` 已用该业务号完成自己那笔，再用它转别的付款人按既有 `调用方+业务号` 幂等键返回 `IDEMPOTENCY_CONFLICT`（保留语义），改为用未占用该键的第三调用方验证 `TRANSFER_NUMBER_CONFLICT`，并同时断言 `caller2` 的 `IDEMPOTENCY_CONFLICT`。
4. 注：A03 阶段曾把 `@MockitoSpyBean` Mapper 的 `callRealMethod()` 改为 `SqlSessionTemplate.getMapper` 真实委托；本次 HTTP 故障测试沿用同一测试技术。生产代码未引入任何故障开关。

## 7. 终版独立 SQL 证据与 EXPLAIN（最终全量测试后，运行账号 `bank_ledger_app@127.0.0.1` 直读测试库）

```text
replay_mismatch = 0   unbalanced = 0   thin_journals = 0   frozen_mismatch = 0   invalid_balance = 0
closed_acct_unfinished_wd = 0   closed_acct_pending_dsp = 0   closed_sess_pending_slip = 0

transfer_commands = 169   transfer_journals = 169   transfer_orders = 169
claims_without_journal = 0   claim_journal_mismatch = 0
transfer_journal_without_claim = 0   command_result_matched = 169

audit_log: TRANSFER_POSTED = 168, IDEMPOTENT_REPLAY = 168, IDEMPOTENCY_CONFLICT = 14, TRANSFER_NUMBER_CONFLICT = 25
CNY DEBIT total_fen = 5,326,400 (309 条)   CNY CREDIT total_fen = 5,326,400 (309 条)
accounts = 163   journals = 309   journal_entry = 618   transfer_orders = 169
```

说明：`TRANSFER_POSTED` 168 条 + 1 条测试模拟的“升级前历史成功单”（无 `TRANSFER_POSTED` 审计，经 V5 回填占位）= 169 张 TRANSFER 凭证/指令/占位，逐一闭合（每个转账凭证都有占位、每个占位 `journal_no` 非空且对应 TRANSFER 凭证的业务号与付款账户匹配、每条 TRANSFER 指令 `result_ref` 匹配凭证）。`TRANSFER_NUMBER_CONFLICT` 审计来自其他调用方/大小写/改内容重发被拒记录；`IDEMPOTENT_REPLAY` 包含原调用方重放与命中占位的原调用方重放。

真实 `EXPLAIN`（新增占位查找，MySQL 8.4.11）：

```text
EXPLAIN SELECT payer_account_id, transfer_no, journal_no, client_id, request_digest
        FROM transfer_order WHERE payer_account_id = ? AND transfer_no = ?;
id=1 SIMPLE transfer_order type=const possible_keys=PRIMARY key=PRIMARY key_len=516 ref=const,const rows=1 filtered=100.00 Extra=NULL
```

A03 报告的既有执行计划未受本轮改动影响（本轮未改既有查询/索引）：`ledger_command` 幂等查找 `const PRIMARY rows=1`、账户锁读 `range PRIMARY rows=2`、凭证 `const PRIMARY`、流水分页 `idx_entry_account ref`（无 filesort）。占位唯一性由 InnoDB `PRIMARY (payer_account_id, transfer_no)` 强制，不依赖应用侧查询。运行账号权限：`UPDATE transfer_order … WHERE 1=0` 成功 0 行；`DELETE FROM transfer_order WHERE 1=0` → `ERROR 1142 (42000) … DELETE command denied … table 'transfer_order'`。

## 8. 迁移兼容性

- 版本化、追加式：新增 `V5__transfer_order_guard.sql`，未修改 V1–V4；`test-mysql.ps1 -Action reset` 自动按版本应用 V1–V5（输出 `applied migrations: V1…V5; tables=17 subjects=5`），随后应用 `runtime-grants.sql`（运行账号对新表 SELECT/INSERT/UPDATE）。旧版本运行账号权限行保持不变。
- **升级前历史成功单（scratch schema 实测）**：仅在 V1–V4 的独立 schema 中写入一条升级前风格的 `TRANSFER` 历史（`ledger_command` + `journal` + 两条 `journal_entry`，金额 12345 分）→ 以 root `SOURCE V5__transfer_order_guard.sql`：退出码 **0**，回填后 `transfer_order=1`、`journal_no_matches=1`、历史 `journals=1 commands=1` 不变。
- **升级前历史重复（scratch schema 实测，阻断）**：写入同一付款账户 `ACC-MIG-PAYER`、同一业务号 `LEGACY-DUP-1` 的两张 `TRANSFER` 凭证（两个不同 `client_id` 各自成功指令）→ `SOURCE V5`：退出码 **1**，`ERROR 1062 (23000) at line 36 … Duplicate entry 'ACC-MIG-PAYER-LEGACY-DUP-1' for key 'transfer_order.PRIMARY'`；`INSERT…SELECT` 整条回滚 → `transfer_order_rows=0`，历史 `journals=2 entries=4 commands=2` 原样未动。**不选择、不合并、不改写历史账；不自动修账**。升级前应运行 V5 注释中的报告查询（`GROUP BY e.account_id, j.biz_no HAVING COUNT(*) > 1`），必须 0 行才可升级；若存在重复需人工按审计/业务规则另案处理（不在本任务范围）。
- 回填口径：只匹配有成功 `ledger_command(TRANSFER)`（`client_id/action/biz_no/result_ref` 与凭证一致）的历史 `TRANSFER` 凭证；应用此前所有成功转账都会成对写入指令与凭证。异常手工造出的无指令孤立凭证不在回填范围（应用不会产生）。
- 运行期行为（`preUpgradeHistorical…` 用例，真实 HTTP）：回填后原调用方（含大小写变体）重放 200 `replayed=true` 原凭证；其他调用方同付款账户 + 历史号（含大小写/改金额）409 `TRANSFER_NUMBER_CONFLICT` 不泄露；原调用方异参 409 `IDEMPOTENCY_CONFLICT`；历史凭证/指令/余额未变。
- 兼容性结论基于隔离 MySQL 8.4.11 的 V1–V5 全量初始化与上述 scratch 升级探针；未在已有生产数据规模的库上演练（见第 9 节）。

## 9. 残余风险与未验项

1. **身份仍为自报**：`X-Client-Id` 未鉴权（A04 范围）。本轮修复的是“更换请求头不得重复扣款/查单不得泄露”的账务约束：即使攻击者伪造任意调用方，对已成功入账的（付款账户，业务号）也只能得到 409 `TRANSFER_NUMBER_CONFLICT` 且拿不到原凭证；但攻击者仍可伪造新的调用方对新的业务号发起转账、或作为原“首次占位”调用方抢得业务号。付方授权、调用方身份真实性仍待 A04 接入；本轮未实现访问控制。
2. **同一调用方现金与转账共用业务号**现行 409 `IDEMPOTENCY_CONFLICT` 为保留行为（第 3.1 节说明），若业务要求允许多种业务类型共享同一号码，需要另行设计 `ledger_command` 的业务域，不在本轮范围。
3. **迁移历史重复仅阻断、不修复**：如需清理历史重复扣款/冲正，需按后续账务差错/冲正流程另案处理；V5 不会自动改名、合并或删除任何历史凭证/指令。
4. **并发测试规模**：8 调用方并发首发、100 并发同号、100×20 元竞争、双向各 50 笔均在单 JVM、Hikari 最大连接 16、隔离 MySQL 8.4.11 下验证；未做多实例、长时间运行、>100 并发或真实 InnoDB 死锁自然触发（死锁重试仍以注入 `CannotAcquireLockException` 验证）。`transfer_order` 主键冲突在 InnoDB 下表现为唯一键等待/重复；高并发下若出现锁等待超时仍沿用有限重试与 `409 TRANSFER_BUSY`（retryable=true）。
5. **业务占位与凭证的一致性依赖单一事务**：`transfer_order.journal_no` 在成功事务内回填，缺失/不匹配视为数据不一致并返回安全 500，不自动修账；`transfer_order` 无外键，账户/凭证存在性由应用校验与同一事务记账保证（为避免 S→X 死锁有意去掉外键，已记录）。
6. **历史回填口径**：仅覆盖成对存在 `ledger_command(TRANSFER)` 的 `TRANSFER` 凭证；升级前需先跑重复报告查询。未在更大历史数据量上测回填耗时/锁影响（迁移期间应停写或维护窗口；本轮未验证在线升级）。
7. **5xx 业务错误范围**：仅转账控制器的未预期异常统一为 `TRANSFER_OUTCOME_UNKNOWN` 安全 500；其他接口/全局网关错误治理仍由 A04 负责。HTTP 回归通过嵌入式服务器验证（与 jar 同一 MVC/Jackson/异常处理配置）；本轮未单独 `java -jar` 启动产物复测。
8. **环境**：仅 Windows 11 + JDK 17.0.2 + Maven 3.9.16 + 隔离 MySQL 8.4.11；MySQL 8.0/Linux 未验证；未读写现有 3306 实例、凭据或全局配置，未输出任何口令/密钥。

## 10. 复现命令与清理

```powershell
Set-Location 'D:\java--files\Bank'
$env:JAVA_HOME = 'D:\soft\openjdk17'
$env:Path = "$env:JAVA_HOME\bin;D:\soft\Maven\apache-maven-3.9.16\bin;$env:Path"

powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action init    # 隔离临时 MySQL 8（仅回环 127.0.0.1:13306）
Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-ledger-test-mysql\test-db.env.ps1")
mvn.cmd -B -pl bank-ledger -am test '-Dtest=TransferBusinessGuardIntegrationTest,TransferHttpFaultIntegrationTest' '-DfailIfNoSpecifiedTests=false'
mvn.cmd -B -pl bank-ledger -am verify
mvn.cmd -B clean verify
powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action reset       # 应用 V1..V5 + runtime-grants
powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action stop
Remove-Item -Recurse -Force "$env:TEMP\bank-ledger-test-mysql"
```

- 日志（仓库外）：`D:\DeepSeekWork\bank-a03r1-logs\a03r1-repro.log`（修复前 2 失败+3 错误）、`a03r1-targeted-1.log`（授权问题定位）、`a03r1-targeted-2.log`（新回归 5/5）、`ledger-verify-1.log`（首轮 3 失败：外键死锁/404）、`ledger-verify-2.log`（70/70）、`full-verify-a03r1.log`（80/80）。
- 清理：临时 MySQL 实例已 `-Action stop` 并删除 `%TEMP%\bank-ledger-test-mysql`（独立 datadir、归属标记、随机口令文件一并删除）；scratch 迁移探针 schema `bank_ledger_mig_happy`/`bank_ledger_mig_dup` 已在停止前 `DROP DATABASE`；13306 无监听、临时 mysqld 进程 0、`java.exe` 0；现有 3306 MySQL 服务 PID 6868/8212、Running，全程未连接未改动。
- `git status --short --untracked-files=all`：本报告写入前 **186 条**未跟踪记录（写入后 187 条），其中 `target/` 条目 0；`git ls-files` 0、提交 0、远端 0。
- 未提交、未推送、未进入 A04。

## 11. 停止点

A03-R1 两项退回缺陷（P0-01、P1-02）已修复并完成专项回归、迁移探针、独立 SQL 与全仓 clean verify，**等待 Codex 复验**；未进入 A04，未提交 git，未推送，未改动用户及其他人变更、README、验收文档、历史迁移与历史账。
