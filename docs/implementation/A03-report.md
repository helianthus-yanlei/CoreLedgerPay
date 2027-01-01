# A03 行内转账与并发实施报告

- 任务编号：A03（行内转账与并发；只改 `bank-ledger` 与 `docs/implementation/A03-report.md`）
- 实施角色：DeepSeek Harness（工程实施 Agent）
- 工程目录：`D:\java--files\Bank`
- 报告时间：2027-01-01（Asia/Shanghai）
- 状态：**待 Codex 独立验收**。未进入 A04，未提交、未推送。

## 1. 结论摘要

- 实现 `POST /v1/transfers`（行内转账，复用 `InternalPostingService`：借付款方存款 / 贷收款方存款，同一本地事务提交幂等指令、双边余额、复式凭证与分录、业务结果与审计）；实现按调用方（`X-Client-Id`）+ 业务类型（`type`，必填）精确的 `GET /v1/transactions/{bizNo}` 查单（`CASH_DEPOSIT`/`CASH_WITHDRAWAL`/`TRANSFER`），并在 `/v1/cash-withdrawals/{slipNo}` 加入调用方范围；业务号大小写与数据库 `utf8mb4_0900_ai_ci` 唯一键一致；账户流水分页保持稳定键集分页并补并发插入下的稳定性回归。
- **先写失败测试再实现**：未改生产代码时运行 9 个新 HTTP/一致性测试 → **8 失败、0 错误**（7 个转账相关用例失败：`/v1/transfers` 404 或查单泄露；1 个 SQL 重放用例因转账 404 失败），1 个既有分页稳定性用例通过。实现后最终全仓 `mvn.cmd -B clean verify`：**退出码 0，8 个 reactor 项全部 SUCCESS，75 个测试全部通过（`bank-ledger` 65 个，其余 5 个模块 10 个），0 失败、0 错误、0 跳过**，总耗时 1:13 min；`bank-ledger` 单模块 verify 65/65 退出码 0。
- 00-core 第 5 节逐项实跑通过（金额以分表示）：A 存 1000.00 元 → 转 B 300.00 元 → B 支取 100.00 元并交付 → A 70000、B 20000、钱箱 90000 分、三张两行凭证；原样重放凭证与余额不变；保留原号改 101 元 409 幂等冲突并留痕；冻结 500.00 元后 A 账面 70000/冻结 50000/可用 20000，转 201.00 元 422 `INSUFFICIENT_FUNDS`，解冻后同号重转成功；钱箱实盘 899.00 元 vs 账面 900.00 元 → 差额 −100 分，生成 `till_discrepancy(COUNT_DIFF,PENDING)`。
- 并发（真实 HTTP + 隔离 MySQL 8.4.11）：100 个同号相同转账并发 → 全部 200、`created=1 / replayed=99`、只记 1 张凭证（2 条分录）、余额只变一次；100 个不同业务号各 20.00 元竞争 1000.00 元 → **成功 50、拒绝 50（均 422 `INSUFFICIENT_FUNDS`）、其他 0**，A 为 0、B 为 100000 分、恰好 50 张凭证；双向各 50 笔并发 → 全部为 200 或 422，A+B 总额守恒 100000 分、逐户余额与成功笔数公式一致、无负余额。
- 故障注入（测试专用 Mapper spy）：在扣方（付款方）账户已更新、付款分录已写入之后、贷方（收款方）分录写入前注入异常 → 双方余额、版本、凭证、分录、幂等指令、审计全部回滚；同业务号重试成功且只记一张凭证，再重放返回原结果。模拟死锁 `CannotAcquireLockException`：前两次整事务尝试失败、第三次成功（只记一张凭证）；持续死锁时总尝试 4 次（首次 + 3 次重试）后返回 409 `TRANSFER_BUSY`（`retryable=true`）且零副作用，故障解除后以原业务号重试成功。
- 最终独立 SQL（运行账号 `bank_ledger_app@127.0.0.1`）：重放差异、失衡凭证、少分录凭证、冻结不一致、非法余额、销户/关班本地证据类不变量全部为 **0**；`ledger_command(TRANSFER)` 162 条 = `journal(TRANSFER)` 162 张，全部恰 2 条分录且 `result_ref` 与凭证业务号逐一匹配；CNY 借/贷各 **4,611,400 分（各 296 条）**。真实 `EXPLAIN`：幂等指令按主键 `const`、账户锁读按主键 `range rows=2`、凭证按主键 `const`、账户流水分页命中 `idx_entry_account(ref, rows=101)` + `journal PRIMARY eq_ref`，无 filesort。
- **未新增迁移**（无需 DDL 变更），未改根/模块 POM、`application*.yml`、`sql/mysql/ledger/**`、其他模块、README、设计/验收文档与历史迁移。

## 2. 基线、范围与外部改动

- 基线：A02 与 A02-R1 已通过 Codex 独立复验（[docs/agents/A02-review.md](../agents/A02-review.md)，2027-01-01 14:51）。A03 开始前无 `java.exe`、无临时 MySQL 实例/目录，现有 3306 MySQL 服务 Running（PID 6868/8212）。
- 外部同期变更（非本 Agent 改动，原样保留）：根 `README.md`（14:51:54）与 `docs/agents/A02-review.md`（14:51:14），Codex 写入。
- 未改动：根 `pom.xml`、`bank-ledger/pom.xml`、`application*.yml`、`sql/mysql/ledger/**`（V1–V4、`runtime-grants.sql`、`test-mysql.ps1`、`mysql-owner-check.ps1`、README）、`bank-gateway`/`bank-iam`/`bank-payment`/`bank-channel-mock`/`bank-clearing`/`bank-contracts`、`docs/00–05*.md`、`docs/agents/*`、历史实施报告、根 `README.md`。**本轮未修改任何 README**。

## 3. 接口与行为（A03 新增/调整）

### 3.1 `POST /v1/transfers`

- 请求体：`transferNo`（业务号）、`payerAccountId`、`payeeRef`（收款方账户的合成 `accountId`，即账户的 `ACC-…` 内部引用，不使用账号全号）、`amountFen`（严格整数，`StrictFenDeserializer`）、`currency`（仅 `CNY`）。请求头 `X-Client-Id`（合成调用方，参与幂等键，缺省 `default-client`）、`X-Trace-Id`。
- 成功 200 响应：`{transferNo, status:"POSTED", journalNo, bizDate, payerAccountId, payeeAccountId, amountFen, currency, replayed, recordedAt}`（`payeeAccountId` 为按 `payeeRef` 解析出的规范账户 ID；不返回账号/明文敏感信息）。
- 复式分录：借 付款方存款（2001/2002，贷增借减 → 余额减少）/ 贷 收款方存款（余额增加），`journal.journal_type = 'TRANSFER'`，两条分录各 `sign=1`。`ledger_command`：`(client_id, action='TRANSFER', biz_no=transferNo)`，`result_ref = journal_no`；审计 `TRANSFER_POSTED`（`entity_type=TRANSFER, entity_id=transferNo`）。
- 校验：`transferNo/accountId/payeeRef` 格式；金额 >0 且 ≤ `AmountLimits.MAX_AMOUNT_FEN`；`currency=CNY`；同账户 422 `TRANSFER_SAME_ACCOUNT`；非客户存款账户（内部/银行账户）422 `TRANSFER_ACCOUNT_NOT_ALLOWED`；同客户不同账户 422 `TRANSFER_SAME_CUSTOMER`；非 CNY 账户 422 `CURRENCY_MISMATCH`；未知账户 404 `ACCOUNT_NOT_FOUND`；付款方仅 `ACTIVE`（`DEBIT_BLOCKED`/`BLOCKED` → 422 `ACCOUNT_RESTRICTED`，`CLOSING` → 422 `ACCOUNT_CLOSING`，`CLOSED` → 422 `ACCOUNT_CLOSED`）；收款方 `ACTIVE`/`DEBIT_BLOCKED` 允许收款（`BLOCKED` → 422 `ACCOUNT_BLOCKED`，`CLOSING`/`CLOSED` 同上）；可用余额不足（含不得侵占冻结）由内部记账以 422 `INSUFFICIENT_FUNDS` 拒绝；金额/合计溢出 400 `AMOUNT_OUT_OF_RANGE` 或被内部记账拒绝。JSON 分金额严格整数、重复字段拒绝规则沿用（`amountFen=10.9`、`"10"`、`null`、`true`、超 long/超上限、重复字段 → 400 且零副作用）。
- 幂等：指纹 = SHA-256(`TRANSFER\n` + 规范化 transferNo + 规范化 payer + 规范化 payee + amountFen + `CNY`)；同内容重放返回原 `journalNo` 与 `replayed=true`（读取原凭证分录还原 payer/payee/amount）；不同内容 409 `IDEMPOTENCY_CONFLICT` + `audit_log(IDEMPOTENCY_CONFLICT)` 留痕；并发同号由 `ledger_command` 主键竞争 + 回滚后重读已提交指令实现，只入账一次。

### 3.2 锁序、事务边界、死锁有限重试与结果不明策略

- 统一锁序：**till → session → slip → account（按 account_id 升序）**（A02 既有），转账与所有资金路径一致按 `account_id` 升序锁定双方账户（`TransferService.doTransfer` 先 `lockByIds(sorted)`；随后 `InternalPostingService` 在同一事务内以相同升序再次锁定）。不同方向（A→B 与 B→A）也按账户 ID 升序加锁，避免环路。
- 一个本地事务：`ledger_command(TRANSFER)` 占位 → 锁定双方账户 → 全部业务校验 → `InternalPostingService.postInternal`（内部 `ledger_command(INTERNAL_POST)`、余额条件更新（`version`）、`journal`、`journal_entry`、审计）→ `updateResultRef(journalNo)` → 审计 `TRANSFER_POSTED`。任一步失败全量回滚。事务内无远程调用。
- 明确区分错误：仅 `ledger_command.PRIMARY` 冲突进入幂等重放/冲突判定；其他 `DataIntegrityViolationException` → 422 `LEDGER_INTEGRITY_VIOLATION`（不重试、不误报幂等冲突）；`PessimisticLockingFailureException`（死锁 `CannotAcquireLockException`/`DeadlockLoserDataAccessException`、锁等待失败）→ 仅对完整事务有限重试，总尝试 **4 次（首次 + 最多 3 次重试）**，每次失败事务已完整回滚后整笔重做，退避 15/30/45 ms；耗尽返回 **409 `TRANSFER_BUSY`**（`retryable=true`，提示以原业务号查单或安全重试）。
- 结果不明（如客户端超时/连接中断导致未收到响应）：不得更换业务号重发；以原 `transferNo` + 原 `X-Client-Id` 调用 `GET /v1/transactions/{transferNo}?type=TRANSFER` 查单，或以原请求安全重试——首次已提交则返回原 `journalNo`（`replayed=true`），首次未提交（回滚）则执行一次。对应回归：故障/死锁耗尽后零副作用，原业务号重试成功；成功后原样重放返回原凭证。
- 未接入真实鉴权（A04）：付方授权目前仅以合成 `X-Client-Id` 标识，无法防冒用；同户/账户归属/状态/冻结/可用额/越界校验已实现。

### 3.3 查单精确隔离与大小写一致性

- `GET /v1/transactions/{bizNo}?type=...`（`X-Client-Id` 限定调用方）：`type` **必填**，仅支持 `CASH_DEPOSIT`、`CASH_WITHDRAWAL`、`TRANSFER`（缺省/非法 → 400 `INVALID_REQUEST`）；以 `ledger_command(client_id, action=type, biz_no=bizNo)` 为唯一入口精确匹配。不同调用方、不同业务类型或不存在一律 **404 `TRANSACTION_NOT_FOUND`**（不误查、不串单、不泄露存在性）。`CASH_DEPOSIT`/`CASH_WITHDRAWAL` 进一步校验 `cash_slip` 的单据类型与 `client_id`，并返回交付状态/差错/交付解释；`TRANSFER` 返回处理状态 `POSTED` 与原凭证 `journalNo`（`TransactionResponse` 新增 `originalJournalNo`/`reversalJournalNo`，当前均为 null，红字冲正引用留给 A10）。
- `GET /v1/cash-withdrawals/{slipNo}` 同步按 `X-Client-Id` 限定：非本调用方创建的支取单据返回 404 `SLIP_NOT_FOUND`。
- **大小写策略与数据库唯一键一致**：表排序规则 `utf8mb4_0900_ai_ci` 大小写不敏感，`ledger_command` 主键 `(client_id, action, biz_no)` 视 `T-CASE` 与 `t-case` 为同一键。新增 `Digests.canonicalKey`（大写规范化）用于**幂等指纹中的标识类字段**：转账（transferNo、payer、payee）、现金存取/交付确认（slipNo）、人工冻结/解冻（holdNo）；指令读写仍使用调用方原值（存储保留首次提交原文，DB 按 CI 比较命中同一行）。效果：业务号/调用方/账户 ID 仅大小写不同且内容相同 → 同一指令重放（`replayed=true` 返回原结果）；大小写变体 + 不同内容 → 409 `IDEMPOTENCY_CONFLICT`；查单大小写变体在同一调用方下命中同一结果。
- 账户流水分页（`GET /v1/accounts/{id}/entries`）：API 不变（`fromDate/toDate` 闭区间、`cursor` 不透明键集游标、`limit` 1..200 缺省 50），内部按 `(biz_date, journal_no, line_no)` 升序 + 三元组游标稳定分页；A03 新增并发插入期间的稳定性回归（见 6.3）。

## 4. 修改文件清单（A03）

修改（既有）：

- `bank-ledger/src/main/java/com/example/bank/ledger/support/Digests.java`（新增 `canonicalKey`）
- `bank-ledger/src/main/java/com/example/bank/ledger/service/CashService.java`（存入/支取/交付确认指纹对 slipNo 规范化；`getWithdrawalSlip` 按调用方范围校验）
- `bank-ledger/src/main/java/com/example/bank/ledger/service/HoldService.java`（冻结/解冻指纹对 holdNo 规范化）
- `bank-ledger/src/main/java/com/example/bank/ledger/api/CashController.java`（支取单据查询读取 `X-Client-Id` 并传调用方）
- `bank-ledger/src/main/java/com/example/bank/ledger/api/dto/CashDtos.java`（`TransactionResponse` 新增 `originalJournalNo`、`reversalJournalNo`，当前为 null）
- `bank-ledger/src/main/java/com/example/bank/ledger/service/LedgerQueryService.java`（交易查单改为 `ledger_command(client_id, action=type, biz_no)` 精确入口 + 类型/调用方校验；`ledger_command` Mapper 注入；`CASH_*`/`TRANSFER` 分支）
- `bank-ledger/src/main/java/com/example/bank/ledger/api/LedgerQueryController.java`（`type` 必填校验、读取 `X-Client-Id`）
- `bank-ledger/src/test/java/com/example/bank/ledger/support/ApiTestBase.java`（`get` 携带 `X-Client-Id: a02-client`；新增 `getAs(path, clientId)`）
- `bank-ledger/src/test/java/com/example/bank/ledger/TellerCashIntegrationTest.java`（2 处查单 URL 补 `?type=CASH_WITHDRAWAL` / `?type=TRANSFER`）
- `bank-ledger/src/test/java/com/example/bank/ledger/AccountLifecycleIntegrationTest.java`（3 处查单 URL 补 `?type=CASH_DEPOSIT`/`CASH_WITHDRAWAL`；404 用例补 `?type=CASH_DEPOSIT`）

新增：

- `bank-ledger/src/main/java/com/example/bank/ledger/api/dto/TransferDtos.java`
- `bank-ledger/src/main/java/com/example/bank/ledger/service/TransferService.java`
- `bank-ledger/src/main/java/com/example/bank/ledger/api/TransferController.java`
- `bank-ledger/src/test/java/com/example/bank/ledger/TransferIntegrationTest.java`（7）
- `bank-ledger/src/test/java/com/example/bank/ledger/A03ConsistencyAndPaginationTest.java`（2）
- `bank-ledger/src/test/java/com/example/bank/ledger/TransferFaultInjectionTest.java`（2）
- `docs/implementation/A03-report.md`（本报告）

共 16 个既有/新增代码测试文件 + 本报告；未新增迁移（无 DDL 变更）。未改动（保留）：根/模块 POM、`application*.yml`、`sql/mysql/ledger/**`、其他模块、全部设计/验收文档、A00–A02-R1 报告、Codex 写入的根 `README.md` 与 `docs/agents/A02-review.md`。

## 5. 先失败测试（实现前真实记录）

新增可编译测试（`TransferIntegrationTest` 7、`A03ConsistencyAndPaginationTest` 2），在未实现/未修改生产代码时运行：

```text
mvn.cmd -B -pl bank-ledger -am test '-Dtest=TransferIntegrationTest,A03ConsistencyAndPaginationTest' '-DfailIfNoSpecifiedTests=false'
退出码 1：Tests run: 9, Failures: 8, Errors: 0, Skipped: 0
- TransferIntegrationTest 7/7 失败：POST /v1/transfers → 404（§5 步骤 1–3、校验、大小写、三个 100 并发场景）；查单隔离用例在旧实现下泄露（GET /transactions 不按调用方/类型，`/v1/cash-withdrawals` 无调用方范围）；
- A03ConsistencyAndPaginationTest.independentSqlReplayAfterTransfersAndHoldsMatchesEveryAccountSnapshot 失败（转账 404）；
- A03ConsistencyAndPaginationTest.entryPaginationIsStableWhileNewEntriesAreInsertedConcurrently 在旧实现上通过（既有稳定键集分页正确）。
```

过程说明：首次编译因两个新测试类的 `private count(...)` 与基类 `protected count(...)` 冲突失败（测试代码问题，已改用基类辅助方法）；实现后 `TransferFaultInjectionTest` 首跑 2 个用例失败——`@MockitoSpyBean` 包装 Mapper 接口代理无法 `callRealMethod()`，改为经 `SqlSessionTemplate.getMapper(...)` 取得真实 Mapper 委托；随后 `verify` 计数把资金准备阶段的 2 条分录也计入（实际 6 期望 4），在 `postFunding` 后 `Mockito.clearInvocations` 精确断言（修复后 65/65）。

## 6. 测试与验证结果

### 6.1 命令与退出码

| 命令（仓库根 `D:\java--files\Bank`，OpenJDK 17.0.2 / Maven 3.9.16，隔离临时 MySQL 8.4.11） | 退出码 | 结果 |
| --- | ---: | --- |
| `test-mysql.ps1 -Action init`（归属标记/随机口令，仅自建实例） | 0 | `applied migrations: V1…V4`；`tables=16 subjects=5` |
| `mvn.cmd -B -pl bank-ledger -am test '-Dtest=TransferIntegrationTest,A03ConsistencyAndPaginationTest' '-DfailIfNoSpecifiedTests=false'`（实现前） | 1 | 9 个测试：8 失败、0 错误、1 通过 |
| `mvn.cmd -B -pl bank-ledger -am verify`（实现后，重置 schema） | 0 | `bank-ledger` **65/65** 通过（`ledger-verify-3.log`） |
| `mvn.cmd -B clean verify`（重置 schema，最终） | **0** | 8 项 SUCCESS，**75/75** 通过（ledger 65 + 其余 10），`Total time: 01:13 min`，`Finished at: 2027-01-01T15:03:04+08:00`，无 `[ERROR]`（`full-verify-a03.log`） |

最终全仓 Reactor 摘要：

```text
bank-parent SUCCESS [0.170 s]   bank-contracts SUCCESS [1.424 s]   bank-gateway SUCCESS [11.117 s]
bank-iam SUCCESS [7.742 s]      bank-ledger SUCCESS [31.198 s]      bank-payment SUCCESS [7.334 s]
bank-channel-mock SUCCESS [7.100 s]   bank-clearing SUCCESS [7.008 s]   BUILD SUCCESS
```

### 6.2 测试计数（全部 0 失败、0 错误、0 跳过）

| 模块 | 测试数 / 结果 |
| --- | --- |
| bank-gateway / bank-iam / bank-payment / bank-channel-mock / bank-clearing | 各 2，全过（共 10） |
| **bank-ledger** | **65 全过**（原 54 + A03 新增 11） |

`bank-ledger` 各类（最终全仓运行耗时）：`A02AppendOnlyAndConsistencyTest` 2（5.222 s）、**`A03ConsistencyAndPaginationTest` 2（4.567 s）**、`AccountClosureStandInTest` 2（1.449 s）、`AccountLifecycleIntegrationTest` 5（0.783 s）、`AccountOpeningIntegrationTest` 7（0.283 s）、`ClosureLocalEvidenceStandInTest` 3（0.900 s）、`CustomerReferenceAndAccountMaskingTest` 2（0.084 s）、`HoldConcurrencyTest` 1（0.084 s）、`InternalPostingServiceTest` 5（0.204 s）、`LedgerApplicationTests` 2（0.046 s）、`LedgerReplayAndPermissionTest` 3（0.060 s）、`PostingAvailableBalanceTest` 1（0.034 s）、`PostingInputSnapshotTest` 3（0.059 s）、`PostingIntegrityClassificationTest` 1（1.506 s）、`PostingRollbackTest` 2（1.060 s）、`SessionCloseAndDeliverySerializationTest` 4（1.303 s）、`StrictJsonAmountIntegrationTest` 4（0.818 s）、`TellerCashIntegrationTest` 7（1.150 s）、**`TransferFaultInjectionTest` 2（0.388 s）**、**`TransferIntegrationTest` 7（2.527 s）**。

### 6.3 A03 新增回归覆盖

- `TransferIntegrationTest`（7，真实 HTTP）：
  1. `sectionFiveStepsOneToThree…`：§5 步骤 1–3 全流程。存入 100000、转 30000、支取 10000 并交付 → A 70000 / B 20000 / 钱箱 90000；三张凭证（存款/转账/支取）各 2 行共 6 条分录；转账凭证 `TRANSFER` 借钱箱付款方 30000 / 贷收款方 30000；指令 `result_ref=journalNo`；原样重放支取（交付后重放仍 `DELIVERED`、`replayed=true`）与转账（`replayed=true` 同 `journalNo`）凭证/余额不变；同号改 101 元（支取与转账）409 `IDEMPOTENCY_CONFLICT` + 审计冲突各 1；冻结 50000 后 A 账面 70000/冻结 50000/可用 20000，转 20100 → 422 `INSUFFICIENT_FUNDS` 无凭证无指令，解冻后可用恢复 70000，同号重转成功（A 49900 / B 40100 / 钱箱 90000）；钱箱实盘 89900 vs 账面 90000 → `differenceFen=-100`、`discrepancyId`（`till_discrepancy COUNT_DIFF PENDING amount=-100`、`till_count` 1）；`GET /transactions/{transferNo}?type=TRANSFER` 返回 `POSTED` 与 `journalNo`。
  2. `validationRejectsSameAccountSameCustomerWrongAccountTypeRestrictionsAndBadInputs`：同账户 422 `TRANSFER_SAME_ACCOUNT`；同客户两户 422 `TRANSFER_SAME_CUSTOMER`；付款方/收款方为内部钱箱账户 422 `TRANSFER_ACCOUNT_NOT_ALLOWED`；未知账户 404 `ACCOUNT_NOT_FOUND`；`currency=USD` 400；金额 `-1/0/1000000000000000001/10.9/"10"/null/true` 均 400 零落库（无 `ledger_command`/`journal`）；重复 `transferNo` 字段 400；纠正为严格整数后同业务号成功；付款方 `DEBIT_BLOCK` → 422 `ACCOUNT_RESTRICTED`，收款方 `BLOCK_ALL` → 422 `ACCOUNT_BLOCKED`，收款方 `DEBIT_BLOCK` 允许收款（200）；`CLOSING`（无外部检查器销户 202）作为付款方或收款方均 422 `ACCOUNT_CLOSING`。
  3. `transactionQueryIsScopedByCallerAndBusinessTypeWithoutLeakage`：同调用方 + 正确类型 `CASH_DEPOSIT`/`CASH_WITHDRAWAL` 返回正确 `journalNo`/交付状态；类型不匹配 404；不同调用方 404 `TRANSACTION_NOT_FOUND`；缺 `type`/非法 `type` 400 `INVALID_REQUEST`；客户 1 的现金存款单号与客户 2 的转账业务号同为 `SHARED-…`：客户 1 查 `CASH_DEPOSIT` 得存款凭证、查 `TRANSFER` 404；客户 2 查 `TRANSFER` 得转账凭证、查 `CASH_DEPOSIT` 404；第三调用方两类均 404；`GET /v1/cash-withdrawals/{slipNo}`：创建调用方 200，其他调用方 404 `SLIP_NOT_FOUND`。
  4. `businessNumberCaseFollowsDatabaseCaseInsensitiveUniqueKey`：`Tr-Case-No-…`（原样）与 `tr-case-no-…`（小写）+ 调用方大小写变体、内容相同 → 200 `replayed=true` 同 `journalNo`，只 1 张凭证、余额只变一次；大小写变体 + 金额 3000 → 409 `IDEMPOTENCY_CONFLICT`，仍 1 张；大小写变体查单命中；现金存入 `slipNo` 大小写变体 + 调用方大写变体重放 → `replayed=true` 同 `journalNo`，只 1 张 `CASH_DEPOSIT` 凭证。
  5. `hundredConcurrentIdenticalTransfersCreateOnlyOneJournal`：100 线程同时提交同一 `transferNo`（2000 分）：全部 200、同一 `journalNo`、`created=1 / replayed=99`；`journal(TRANSFER)` 1 张、分录 2 条、`ledger_command(TRANSFER)` 1 条、`TRANSFER_POSTED` 审计 1 条；A=98000、B=2000。
  6. `hundredDistinctTwentyYuanTransfersCompeteForThousandYuanWithExactlyFiftySuccesses`：A 存入 100000 分后 100 个不同 `transferNo` 各 2000 分并发 A→B：**成功 50、422 `INSUFFICIENT_FUNDS` 50、其他 0**；A=0、B=100000；`journal(TRANSFER, 前缀)` 50、`ledger_command(TRANSFER, 前缀)` 50、对应分录 100 条；无负余额、全库凭证平衡 0 失衡。
  7. `bidirectionalConcurrentTransfersConserveTotalFunds`：A 60000 分、B 40000 分，50 笔 A→B + 50 笔 B→A 各 2000 分同时并发：每笔为 200 或 422 `INSUFFICIENT_FUNDS`（其余 0）；成功笔数 ≥1；`A=60000−2000·sAB+2000·sBA`、`B=40000+2000·sAB−2000·sBA` 与实测余额一致，A+B=100000 分守恒；成功笔数 = `journal(TRANSFER, 前缀)` = `ledger_command(TRANSFER, 前缀)`；无负余额、全库凭证失衡 0。
- `TransferFaultInjectionTest`（2，服务级 + 测试专用 `@MockitoSpyBean JournalEntryMapper`，真实 Mapper 经 `SqlSessionTemplate.getMapper` 委托）：
  1. `failureAfterPayerUpdatedBeforePayeeEntryRollsBackEverythingAndRetryWithSameNumberSucceeds`：第 1 条分录（借方：付款方/扣方）真实写入后，第 2 条（贷方：收款方）写入前抛异常 → 异常原文冒泡；双方余额/版本、凭证、分录、`ledger_command(TRANSFER 与 INTERNAL_POST)`、审计全部回滚（无变化）；`insert` 仅尝试 2 次；重置 spy 后同业务号同内容重试成功（`replayed=false`、新 `journalNo`、A 70000/B 30000、1 张凭证 2 条分录、指令 `result_ref` 匹配、`TRANSFER_POSTED` 1 条）；再次重放 `replayed=true` 同凭证、余额与凭证数不变。
  2. `deadlockIsRetriedFinitelyOnWholeTransactionAndExhaustionReturnsBusyWithoutSideEffects`：前两次整事务尝试在写分录时抛 `CannotAcquireLockException`、第 3 次成功 → 总写入调用 4 次（2 次失败尝试各 1 次 + 成功 2 条分录）、只 1 张凭证/2 条分录、余额只变一次、`ledger_command` 1、`TRANSFER_POSTED` 1；随后持续抛 `CannotAcquireLockException` → `TransferService` 总尝试 4 次（首次 + 3 次重试）后返回 `LedgerException` 409 `TRANSFER_BUSY`、`retryable=true`，写入调用恰 4 次，双方余额/凭证/指令/审计零变化；故障解除后以原业务号重试成功（`replayed=false`，A 28000/B 22000，1 张凭证）。
- `A03ConsistencyAndPaginationTest`（2）：
  1. `entryPaginationIsStableWhileNewEntriesAreInsertedConcurrently`：初始 12 条分录，取第一页（limit=3）后 4 线程并发各插入 5 条（共 20 条，全部 200），同时沿游标继续翻页至结束：本轮无重复、严格按 `(bizDate, journalNo, lineNo)` 升序、初始 12 条全部出现；新开一轮完整分页（limit=7）与数据库 `ORDER BY biz_date, journal_no, line_no` 的 32 条顺序**逐项完全一致**，再次读取第一页与上轮完全一致（确定性）。
  2. `independentSqlReplayAfterTransfersAndHoldsMatchesEveryAccountSnapshot`：A 存 100000 → 转 B 30000 → B 转回 A 5000 → 冻结 A 20000 并释放；期望 A=75000、B=25000；独立 SQL：全量从零重放与每个 `account.book_fen` 快照差异 0、按币种借贷失衡 0、少分录凭证 0、`frozen_fen` 与 ACTIVE 冻结合计不一致 0、非法余额 0、全库分币种借贷总额相等且为正、逐户重放（SQL 聚合 effect）A=75000/B=25000 且 A+B=100000 守恒、`ledger_command(TRANSFER, …)` 与 `journal(TRANSFER, …)` 各 2、冻结状态 RELEASED。

### 6.4 既有测试的适应性修改（未放宽断言）

- `ApiTestBase`：`get` 统一携带 `X-Client-Id: a02-client`（与写入调用方一致），新增 `getAs(path, clientId)`；`postRaw` 不变。
- `TellerCashIntegrationTest`（2 处）、`AccountLifecycleIntegrationTest`（3 处）：`GET /v1/transactions/...` 按新契约补 `?type=CASH_DEPOSIT`/`CASH_WITHDRAWAL`/`TRANSFER`；其余断言不变。无测试被跳过、禁用或删除。

## 7. 最终独立 SQL 证据与真实 EXPLAIN（终版全量测试后，运行账号 `bank_ledger_app@127.0.0.1` 直读）

```text
replay_mismatch = 0   unbalanced = 0   thin_journals = 0   frozen_mismatch = 0   invalid_balance = 0
closed_acct_unfinished_wd = 0   closed_acct_pending_dsp = 0   closed_sess_pending_slip = 0

transfer_commands = 162   transfer_journals = 162   transfer_journals_not_2_entries = 0
command_result_matched = 162   transfer_debit_fen = 444,100
CNY DEBIT total_fen = 4,611,400 (296 条)   CNY CREDIT total_fen = 4,611,400 (296 条)
accounts = 135   journals = 296   journal_entry = 592
```

（`transfer_commands` = `ledger_command` 中 `action='TRANSFER'` 的行数，仅包含成功提交的转账；失败/被拒事务已完整回滚，不留指令记录。）

真实 `EXPLAIN`（MySQL 8.4.11，测试库实际数据）：

1) 转账幂等查找 `ledger_command WHERE client_id=? AND action='TRANSFER' AND biz_no=?`

```text
id=1 SIMPLE ledger_command type=const possible_keys=PRIMARY key=PRIMARY key_len=646 ref=const,const,const rows=1 filtered=100.00 Extra=NULL
```

2) 账户锁读 `account WHERE account_id IN (?,?) ORDER BY account_id FOR UPDATE`

```text
id=1 SIMPLE account type=range possible_keys=PRIMARY key=PRIMARY key_len=258 rows=2 filtered=100.00 Extra=Using where
```

3) 转账结果凭证 `journal WHERE journal_no=?`

```text
id=1 SIMPLE journal type=const possible_keys=PRIMARY key=PRIMARY key_len=258 ref=const rows=1 filtered=100.00 Extra=NULL
```

4) 账户流水键集分页（`journal_entry e JOIN journal j JOIN account a WHERE e.account_id=? ORDER BY e.biz_date, e.journal_no, e.line_no LIMIT 51`）

```text
id=1 SIMPLE a type=const  key=PRIMARY          rows=1   filtered=100.00 Extra=NULL
id=1 SIMPLE e type=ref    key=idx_entry_account key_len=258 ref=const rows=101 filtered=100.00 Extra=NULL
id=1 SIMPLE j type=eq_ref key=PRIMARY          key_len=258 ref=bank_ledger_test.e.journal_no rows=1 filtered=100.00 Extra=NULL
```

（分页查询命中 `idx_entry_account` 且按索引顺序返回，无 `Using filesort`；本次最大账户 101 条分录，属小数据量结果，未做更大规模执行计划/扫描成本评估。）

## 8. 并发成功/失败/重试汇总

| 场景 | 结果（测试断言，真实 HTTP） |
| --- | --- |
| 100 并发同号同参转账（2000 分） | 全部 200；`created=1`、`replayed=99`；1 张凭证、2 条分录、1 条指令、1 条 `TRANSFER_POSTED` 审计；余额只变一次（A 98000、B 2000） |
| 100 个不同号各 20 元竞争 1000 元 | 200 成功 **50**、422 `INSUFFICIENT_FUNDS` **50**、其他 **0**；A=0、B=100000；50 张凭证/50 条指令/100 条分录；无负余额、失衡 0 |
| 双向并发（50 笔 A→B + 50 笔 B→A，各 20 元；A 起始 60000、B 40000） | 全部为 200 或 422 `INSUFFICIENT_FUNDS`；成功笔数 ≥1；实测 A、B 余额与 `60000−2000·sAB+2000·sBA`、`40000+2000·sAB−2000·sBA` 一致，A+B=100000 守恒；成功笔数=凭证数=指令数；无负余额、失衡 0（`sAB`/`sBA` 具体值未单独落盘打印，由公式与守恒断言覆盖） |
| 同号并发 100 次（A03） | 1 次执行、99 次幂等重放；无重复凭证/重复扣款 |
| 故障注入（扣方更新后贷方分录前） | 异常冒泡；全部回滚；`insert` 2 次；重置后同号重试成功；再重放 `replayed=true` |
| 死锁注入（前 2 次失败后成功） | 整事务重试成功；写入调用 4 次；1 张凭证、余额只变一次 |
| 死锁持续（耗尽） | 4 次尝试（首次+3 重试）后 409 `TRANSFER_BUSY`（retryable=true）；写入调用 4 次；余额/凭证/指令/审计零变化；故障解除后原业务号重试成功 |

## 9. 复现命令与清理

```powershell
Set-Location 'D:\java--files\Bank'
$env:JAVA_HOME = 'D:\soft\openjdk17'
$env:Path = "$env:JAVA_HOME\bin;D:\soft\Maven\apache-maven-3.9.16\bin;$env:Path"

powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action init    # 隔离临时 MySQL 8 + V1..V4（本轮未新增迁移）
Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-ledger-test-mysql\test-db.env.ps1")
mvn.cmd -B -pl bank-ledger -am verify
mvn.cmd -B clean verify
powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action stop
Remove-Item -Recurse -Force "$env:TEMP\bank-ledger-test-mysql"

# A03 新增回归（实现前用于复现失败）
mvn.cmd -B -pl bank-ledger -am test '-Dtest=TransferIntegrationTest,A03ConsistencyAndPaginationTest' '-DfailIfNoSpecifiedTests=false'
```

- 本轮日志（仓库外、非交付物）：`D:\DeepSeekWork\bank-a03-logs\a03-repro.log`、`compile-a03.log`、`ledger-verify-1.log`（仅故障注入用例 2 失败，其它 63 个通过）、`ledger-verify-2.log`、`ledger-verify-3.log`（65/65）、`full-verify-a03.log`（75/75）。
- 清理：临时 MySQL 实例已 `-Action stop` 停止并删除 `%TEMP%\bank-ledger-test-mysql`（含独立 datadir、归属标记与随机口令文件）；13306 无监听、临时 mysqld 进程 0、`java.exe` 进程 0；现有 3306 MySQL 服务 PID 仍为 6868/8212、状态 Running，全程未连接、未改动；未读取或输出任何密钥/口令/用户凭证（仅本轮自建临时实例的随机口令经子进程环境变量传入，未打印）。
- `git status --short --untracked-files=all`：本报告写入前 **178 条**未跟踪记录（写入后 179 条），其中 `target/` 条目 0；`git ls-files` 0、提交 0、远端 0。

## 10. 残余风险、局限与未验证项

1. **死锁重试为受控注入验证**：固定锁序（账户按 ID 升序）下双向并发未自然产生 InnoDB 死锁；`PessimisticLockingFailureException` 的整事务重试/耗尽路径通过测试用 Mapper spy 注入 `CannotAcquireLockException` 验证（真实 MySQL 死锁错误 1213 的翻译路径未在真实死锁下演练）。重试边界：仅完整事务重做，首次 + 3 次重试，耗尽返回 409 `TRANSFER_BUSY`（`retryable=true`）。
2. **结果不明策略为“原键查单/原请求安全重试”**：未模拟真实网络半开/响应丢失；已提交后重放返回原结果、回滚后原号重试执行一次均有回归覆盖；客户端超时后必须使用原 `transferNo` 与同一 `X-Client-Id` 查询 `GET /transactions/{transferNo}?type=TRANSFER`（换调用方或换号会查不到/无法防重）。
3. **无真实鉴权（A04）**：`X-Client-Id` 可被调用方自报，查单隔离与幂等作用域基于该声明值而非认证主体；“付方授权”尚未接入真实身份/权限，仅以合成调用方体现。不得视为已实现访问控制。
4. **交易查单范围**：`type` 目前仅支持 `CASH_DEPOSIT`、`CASH_WITHDRAWAL`、`TRANSFER`；其他指令类型（冻结、销户、限制、钱箱等）不通过 `/transactions` 查询；`TransactionResponse.originalJournalNo/reversalJournalNo` 预留为 null（红字冲正/冲正引用属 A10）。`/v1/tills`、`/v1/holds`、`/v1/accounts` 查询尚未按调用方隔离（不在 A03 查单范围，待 A04 鉴权统一处理）。
5. **payeeRef 语义**：为合成 `accountId`（`ACC-…`），不接收也不返回账号全号/卡号；外部按卡号/账号发起转账与账户解析留给后续渠道/鉴权任务。
6. **数据规模与执行计划**：最终数据集 135 账户、296 凭证、592 分录（最大账户 101 条分录），`EXPLAIN` 仅反映该小数据量；更大数据量下的扫描成本、索引维护成本、锁等待/吞吐未测。并发测试为单 JVM、Hikari 最大连接 16 下的 100 线程 HTTP 压力；未做多实例、长时间稳定性、>100 并发或锁等待超时压测。
7. **大小写规范化范围**：仅对幂等指纹中的业务号/账户标识（转账、现金单据、冻结）规范化，并以数据库 CI 唯一键为准；其他文本字段（如 reason、approvalRef、authorizationRef）保持原样大小写，不纳入业务号语义。
8. **环境**：仅 Windows 11 + JDK 17.0.2 + Maven 3.9.16 + 隔离 MySQL 8.4.11 实测；MySQL 8.0、Linux/macOS 未验证；本轮未单独 `java -jar` 启动打包产物复测 A03（真实 HTTP 测试通过嵌入式服务器与相同 MVC/Jackson 配置验证；全仓 verify 已生成可执行 jar）。
9. 未修改任何迁移/授权脚本：本轮无新迁移；`test-mysql.ps1` 仍按版本应用 V1–V4；未触碰 3306 实例、现有数据库、凭据或全局配置。

## 11. 停止点

A03 已按任务卡实施并自测，**等待 Codex 独立验收**；未进入 A04，未提交 git，未推送，未改动用户及其他人变更、设计文档、根工程、README、公共模块与历史迁移。
