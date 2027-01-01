# A02 柜面与账户生命周期实施报告

- 任务编号：A02（柜面与账户生命周期；只改 `bank-ledger`、`sql/mysql/ledger` 与 `docs/implementation/A02-report.md`）
- 实施角色：DeepSeek Harness（工程实施 Agent）
- 工程目录：`D:\java--files\Bank`
- 报告时间：2027-01-01（Asia/Shanghai）
- 状态：**待 Codex 独立验收**。未进入 A03，未提交、未推送。

## 1. 结论摘要

- 在 `bank-ledger` 与 `sql/mysql/ledger` 内完成 A02：柜员钱箱与班次、现金存入/支取、现金交付确认与交付不明查单、钱箱实盘差异待处理记录、个人与企业账户限制（止付/全部限制/解除）、人工冻结与解冻、销户（在途依赖检查默认不放行）及账务查询（流水分页、交易查单）。未开放任何任意记账、调账、改余额或录入凭证的 HTTP 接口。
- 资金变动全部复用 `InternalPostingService`（现金存入/支取在其上组装借贷分录），余额、冻结、凭证、分录、幂等指令、柜面单据、交付事件、盘点差异与审计在**同一本地事务**提交；任一步失败全量回滚。
- 新增 V3/V4 版本化迁移（未改 V1/V2），测试库由运行账号最小权限访问；新增追加型历史表对运行账号只授 `SELECT, INSERT`，实测 UPDATE/DELETE 被 MySQL 以 **1142** 拒绝。
- **先写失败测试再实现**：未改生产代码时运行 14 个新测试 **2 失败 + 12 错误（全部失败）**；实现后修复两处测试断言/夹具，最终全仓 `mvn.cmd -B clean verify` **退出码 0，8 项 SUCCESS，53 个测试全部通过（`bank-ledger` 43 个，其余 5 个模块 10 个），0 失败、0 错误、0 跳过**，总耗时 53.963 s。
- 最终一次全量测试后的独立 SQL（运行账号 `bank_ledger_app@127.0.0.1` 只读）：全量逐笔重放与账户账面快照差异 **0**、失衡凭证 **0**、少于两条分录的凭证 **0**、**账户冻结当前态与有效冻结明细合计不一致 0**、非法余额 0；CNY 借/贷各 **2,134,100 分（各 47 条分录）**。
- 未发现问题需要 Codex 裁决架构；已知限制与未验证项见第 11 节（无真实鉴权、销户依赖仅测试替身、未实现金库领现/缴现等）。

## 2. 基线、范围与外部改动

- 基线：A01 与 A01-R1 已通过 Codex 复验（记录见 [docs/agents/A01-review.md](../agents/A01-review.md)），仓库仍是 `main` 分支、**无提交、无远端**、全部文件未跟踪；A02 开始前无 `java.exe` 运行、13306 临时实例与目录均已不存在、现有 3306 MySQL 服务处于 Running（PID 6868/8212）。
- 外部同期变更（非本 Agent 改动，原样保留）：根 `README.md` 与 `docs/agents/A01-review.md`（2027-01-01 11:18，Codex 写入 A01 通过结论与 A02 派单）。
- 未改动：根 `pom.xml`（修改时间仍为 2026/12/31 23:59:51）、`bank-gateway`、`bank-iam`、`bank-payment`、`bank-channel-mock`、`bank-clearing`、`bank-contracts`、`docs/00–05*.md`、`docs/agents/*`、`docs/implementation/A00-*.md`、`docs/implementation/A01*.md`、`sql/mysql/ledger/V1__init_ledger_schema.sql`、`V2__seed_subjects.sql`（历史迁移保留原样）。
- 依赖：未新增任何 Maven 依赖，继续使用 A01 的 `mybatis-spring-boot-starter 3.0.5`（mybatis 3.5.19 / mybatis-spring 3.0.5 / spring-boot-starter-jdbc 3.5.16）与 `mysql-connector-j 9.7.0`；依赖树无 H2。工具链：OpenJDK 17.0.2（`D:\soft\openjdk17`）、Maven 3.9.16、隔离临时 MySQL 8.4.11（`D:\mysql\bin\mysqld.exe`）。

## 3. 数据库迁移（新增 V3/V4，未改历史迁移）

| 文件 | 新增表与关键约束 |
| --- | --- |
| `sql/mysql/ledger/V3__till_and_cash.sql` | `teller_till`（till_id PK、teller_ref、currency=CNY、cash_account_id UNIQUE FK account、status）；`till_session`（session_id PK、till_id FK、teller_ref、biz_date、status OPEN/CLOSED、opened_at/closed_at/counted_fen/book_fen_at_close/difference_fen；生成列 `active_till_id = CASE WHEN status='OPEN' THEN till_id END` + UNIQUE 保证**同一钱箱仅一个活动班次**；CHECK 保证 OPEN/CLOSED 字段一致）；`cash_slip`（slip_no PK、slip_type DEPOSIT/WITHDRAWAL、session/till/account FK、amount_fen>0、currency=CNY、biz_date、authorization_ref、status POSTED、delivery_state、delivery_confirmed_ref、journal_no UNIQUE FK journal、discrepancy_id、client_id；CHECK：存款 RECEIVED、取款 PENDING/DELIVERED/UNKNOWN，RECEIVED/DELIVERED 必有确认引用、PENDING/UNKNOWN 必无）；`cash_delivery_event`（自增 PK、slip_no+seq UNIQUE FK、outcome DELIVERED/UNKNOWN、confirmation_ref、request_no、actor、trace_id、occurred_at；只追加）；`till_count`（count_id PK、session_id UNIQUE FK、till_id、counted_fen>=0、book_fen>=0、difference_fen 带符号、request_no；只追加）；`till_discrepancy`（discrepancy_id PK、kind COUNT_DIFF/DELIVERY_UNKNOWN、status PENDING、till/session FK、slip_no UNIQUE/count_id UNIQUE、amount_fen、detail；CHECK 按 kind 约束主题字段；只追加）。 |
| `sql/mysql/ledger/V4__holds.sql` | `fund_hold`（hold_no PK、account_id FK、amount_fen>0、currency=CNY、hold_type 仅 MANUAL、reason、approval_ref、state ACTIVE/RELEASED/CONSUMED、version、时间；索引 account_id+state）；`hold_event`（自增 PK、hold_no+seq UNIQUE FK、event_type CREATED/RELEASED/CONSUMED、before/after_state、actor、trace_id、detail、occurred_at；只追加）。 |
| `sql/mysql/ledger/runtime-grants.sql` | 追加 A02 最小权限：`teller_till`、`till_session`、`cash_slip`、`fund_hold` → `SELECT, INSERT, UPDATE`；`cash_delivery_event`、`till_count`、`till_discrepancy`、`hold_event` → 仅 `SELECT, INSERT`。不含口令，账号仍为 `bank_ledger_app@127.0.0.1`。 |
| `sql/mysql/ledger/test-mysql.ps1` | `Reset-Schema` 改为按版本顺序应用全部 `V*.sql`（输出 `applied migrations: V1…, V2…, V3__till_and_cash.sql, V4__holds.sql`），其余归属校验/拒绝逻辑保持不变（A01-R1 修复保留）。 |
| `sql/mysql/ledger/README.md`、`bank-ledger/README.md` | 更新迁移清单、接口表、错误码、合成身份限制与测试清单。 |

实测：`test-mysql.ps1 -Action reset` → `schema bank_ledger_test reset: tables=16 subjects=5`（原 8 表 + A02 新增 8 表）；新表授权经 `SHOW GRANTS` 核实（例如 `GRANT SELECT, INSERT ON bank_ledger_test.cash_delivery_event`、`GRANT SELECT, INSERT, UPDATE ON bank_ledger_test.fund_hold`）。

## 4. 接口与契约（A02 新增，前缀 /v1）

完整字段与错误码见 `bank-ledger/README.md`「A02 柜面与账户生命周期」；摘要：

| 方法与路径 | 作用 |
| --- | --- |
| `POST /v1/tills`、`GET /v1/tills/{tillId}` | 开立零余额钱箱（同时开立 1001 库存现金明细科目账户；`cashAccountNo` 掩码）；查钱箱（现金科目账面/冻结/可用、活动班次） |
| `POST /v1/tills/{tillId}/sessions` | 开班：核对钱箱归属柜员（403 `TELLER_MISMATCH`）；同钱箱已有 OPEN 班次 409 `SESSION_ALREADY_OPEN` |
| `POST /v1/tills/{tillId}/closures` | 关班盘点：实盘 − 账面 = 差额，写 `till_count`，差额≠0 生成 `till_discrepancy(COUNT_DIFF, PENDING)`；重放同结果；已关闭新单号 409 |
| `POST /v1/cash-deposits` | 现金存入：借 1001 钱箱现金 / 贷客户存款；`deliveryState=RECEIVED`；止付账户允许存入，全部限制/待销户/已销户拒绝 |
| `POST /v1/cash-withdrawals` | 现金支取：借客户存款 / 贷 1001 钱箱现金；显式校验可用余额（不得侵占冻结）与钱箱现金；`deliveryState=PENDING` |
| `POST /v1/cash-withdrawals/{slipNo}/delivery` | 交付确认：`DELIVERED`→已交付；`UNKNOWN`→交付不明并生成 `till_discrepancy(DELIVERY_UNKNOWN, PENDING)`；UNKNOWN 后禁止自动再次交付（422 `DELIVERY_UNKNOWN_MANUAL_REVIEW`）；重复交付 409 `DELIVERY_ALREADY_CONFIRMED` |
| `GET /v1/cash-withdrawals/{slipNo}`、`GET /v1/transactions/{bizNo}` | 查单：凭证号、业务日、`deliveryState`、`manualReviewRequired`、`discrepancyId`、`deliveryExplanation`；非现金业务按凭证查询；不存在 404 `TRANSACTION_NOT_FOUND` |
| `POST /v1/holds`、`POST /v1/holds/{holdNo}/releases`、`GET /v1/holds/{holdNo}` | 人工冻结/解冻/查询：仅 ACTIVE 客户账户可新冻结；冻结超额 422 `HOLD_EXCEEDS_BOOK`；重复解冻 409 `HOLD_ALREADY_RELEASED`；`fund_hold` 当前态 + `hold_event` 只追加 |
| `POST /v1/accounts/{id}/restrictions` | `DEBIT_BLOCK`（ACTIVE→DEBIT_BLOCKED）、`BLOCK_ALL`（ACTIVE/DEBIT_BLOCKED→BLOCKED）、`RELEASE`（DEBIT_BLOCKED/BLOCKED→ACTIVE）；个人与企业账户均适用；写 `account_event` 返回事件号；非法迁移 409 `ACCOUNT_STATE_CONFLICT` |
| `POST /v1/accounts/{id}/closures` | 销户：零余额/零冻结校验（422 `ACCOUNT_NOT_EMPTY`/`ACCOUNT_HAS_FROZEN`）→ 置 CLOSING 并写事件 → 事务外依赖检查 → 全部 CLEAR 才 CLOSED（200）；未决/不可查保持 CLOSING（**202**，`PENDING_DEPENDENCIES`/`PENDING_VERIFICATION`）；已销户新申请号 409 `ACCOUNT_ALREADY_CLOSED` |
| `GET /v1/accounts/{id}/entries` | 账户流水分页：`fromDate`/`toDate` 闭区间、`cursor` 不透明游标（base64url 的 `bizDate｜journalNo｜lineNo`）、`limit` 1..200（缺省 50）；条目含凭证号、行号、业务日、凭证类型、业务号、摘要、借贷方向、金额、sign、币种、`effectFen`（对账面余额的有符号影响）、记账时间；非法游标 400 `INVALID_CURSOR` |

- 错误响应继续使用统一 `{code, message, traceId, bizNo, retryable}`；无权限/柜员不匹配 403，状态竞争/幂等内容冲突 409，余额不足等业务拒绝 422，依赖未完成 202。**没有任何通用记账/改余额/录入凭证的 HTTP 入口**（`POST /v1/journals`、`/v1/postings`、`/v1/accounts/{id}/postings` 不存在 404；`PUT /v1/accounts/{id}` 与 `POST /v1/accounts/{id}/entries` 均 405 Method Not Allowed，后者仅映射 GET 流水查询）。
- **本地合成身份与授权（限制）**：A04 之前没有登录/角色/令牌。`tellerId`（`TELLER-…`）、`approvalNo/approvalRef`（`APR-…`）、`authorizationRef`（`AUTH-…`）、`confirmationRef`（`CONF-…`）仅为格式校验的合成引用；柜员权限仅核对“班次柜员 == 钱箱归属柜员”；`X-Client-Id` 仍由调用方自报并只用于幂等键作用域。不能视为已实现真实鉴权或授权隔离。

## 5. 关键实现说明

- **复用内部复式记账**：`CashService` 的存入/支取在同一 `TransactionTemplate` 事务中完成“业务校验 → 调用 `InternalPostingService.postInternal`（参与同一事务，借贷分录：存入 借 1001 钱箱现金/贷客户存款；支取 借客户存款/贷 1001 钱箱现金）→ 写 `cash_slip` → 审计 → 回填幂等结果”；任一步失败整体回滚。
- **锁顺序**：所有涉及钱箱的写路径固定为 **till → session → account（按 account_id 升序）**（开班/关班/现金存取一致）；冻结/解冻为 hold（解冻时）→ account；限制/销户为 account。余额/冻结/状态更新均带 `version` 条件（断言影响 1 行）。
- **可用余额与冻结**：`InternalPostingService.doPost` 显式校验 `newBook < 0` 或 `newBook < frozen_fen` 均抛 422 `INSUFFICIENT_FUNDS`（不依赖数据库 CHECK 兜底）；止付 `DEBIT_BLOCKED` 只允许不减少其余额的分录（止付反例：取款 422 `ACCOUNT_RESTRICTED`、存款允许）。冻结：`frozen + amount > book` → 422 `HOLD_EXCEEDS_BOOK`；解冻归还可用额度；`account.frozen_fen == Σ ACTIVE fund_hold.amount_fen` 由测试与独立 SQL 验证。
- **完整性错误分类**：`postInternal`/`CustomerService`/`AccountService` 仅当 `DataIntegrityViolationException` 的约束为 `ledger_command.PRIMARY`（幂等键竞争）才走重放/冲突判定；其他完整性错误（如余额/金额 CHECK）返回 422 `LEDGER_INTEGRITY_VIOLATION`、`retryable=false`、不重试（spy 注入 `ck_entry_amount` 违反验证：分录写入仅尝试 1 次、不误报 `IDEMPOTENCY_CONFLICT`/`IDEMPOTENCY_CONTENTION`）。
- **幂等**：所有新命令写入 `ledger_command(client_id, action, biz_no, request_digest)`：`TILL_OPEN`、`SESSION_OPEN`、`TILL_CLOSE`、`CASH_DEPOSIT`、`CASH_WITHDRAWAL`、`CASH_DELIVERY_CONFIRM`（biz=requestNo）、`HOLD_CREATE`、`HOLD_RELEASE`（biz=requestNo）、`ACCOUNT_RESTRICTION`、`ACCOUNT_CLOSE`；指纹为业务字段的 SHA-256（忽略 traceId）。相同指纹重放返回原结果（`replayed=true`，读取当前状态，例如交付后重发支取单据返回 `DELIVERED/UNKNOWN` 且不重复入账/交付）；不同指纹 409 `IDEMPOTENCY_CONFLICT` 并写审计留痕。并发的同号重复依赖数据库唯一键阻塞+回滚后重读已提交指令。
- **交付状态机**：存款 `RECEIVED`；取款 `PENDING` → 交付确认 `DELIVERED` 或 `UNKNOWN`；`UNKNOWN` 创建 `till_discrepancy(kind=DELIVERY_UNKNOWN,status=PENDING)`，此后任何再次交付确认均 422 `DELIVERY_UNKNOWN_MANUAL_REVIEW`（转人工，禁止二次交付现金）。
- **销户两段式与 fail-closed**：`ClosureDependencyChecker` 端口 + `ClosureDependencyPolicy`（必需依赖 `payment-in-flight`、`clearing-exceptions`）。生产上下文未配置任何实现 → 每项 `UNAVAILABLE` → 账户保持 `CLOSING` 并返回 202；检查器抛异常/空结果同样按 `UNAVAILABLE`；只有全部 `CLEAR` 才在第二事务再次锁定账户复查（零余额、零冻结、无 ACTIVE 冻结）并置 `CLOSED`；`CLOSING/CLOSED` 账户拒绝现金存取、新冻结、限制。测试用隔离替身 `ClosureStandInConfig`（仅测试类路径）演示 PENDING → UNAVAILABLE → CLEAR。**未接入支付/差错检查时销户不会默认放行。**
- **账务查询**：流水按 `(biz_date, journal_no, line_no)` 升序、加入 `journal` 取类型/业务号/记账时间、按账户科目余额方向计算 `effectFen`；游标无效 400 `INVALID_CURSOR`；交易查单优先返回现金单据（含交付解释），否则按凭证返回。
- **保留 A01/A01-R1 保护**：账号掩码（`AccountNumbers.mask`，前 2 后 4）在新接口（钱箱 `cashAccountNo`）沿用；凭证/分录/冻结事件/交付事件/盘点/差错/审计只追加；`InternalPostingCommand` 的防御性复制与入口不可变快照保持；`SIM-` 引用格式校验保持。

## 6. 先失败的测试（实现前真实记录）

新增 14 个可编译测试（`PostingAvailableBalanceTest` 1、`PostingIntegrityClassificationTest` 1、`TellerCashIntegrationTest` 7、`AccountLifecycleIntegrationTest` 5），在未改生产代码时运行：

```text
mvn.cmd -B -pl bank-ledger -am test '-Dtest=PostingAvailableBalanceTest,PostingIntegrityClassificationTest,TellerCashIntegrationTest,AccountLifecycleIntegrationTest' '-DfailIfNoSpecifiedTests=false'
退出码 1：Tests run: 14, Failures: 2, Errors: 12, Skipped: 0
- AccountLifecycleIntegrationTest（5 errors）：newTill -> till create failed: 404 NOT_FOUND /v1/tills
- TellerCashIntegrationTest（1 failure + 6 errors）：till create failed: 404 /v1/tills；happy path 在 till 创建断言失败（404）
- PostingAvailableBalanceTest（1 error，第 65 行）：借记 201 侵占冻结 500 时未返回业务拒绝，而是抛 UncategorizedSQLException（数据库 ck_account_frozen 约束兜底：newBook 499 < frozen 500）
- PostingIntegrityClassificationTest（1 failure，第 74 行）：注入 ck_entry_amount 完整性错误被误报为 IDEMPOTENCY_CONTENTION（重试 3 次），而非非幂等失败
```

实现后依次：
1. `ledger-verify-1`：38 个测试中 36 通过、2 失败（均为测试自身问题：既有 `AccountOpeningIntegrationTest.noArbitraryPostingHttpEndpointIsExposed` 对 `POST /v1/accounts/{id}/entries` 原断言 404，因新增 GET 流水端点后 Spring 返回 405（仍无 POST 处理器，其余 `/v1/journals`、`/v1/postings`、`/v1/accounts/{id}/postings` 仍断言 404）；`PostingAvailableBalanceTest` 中我把入金 700 后的清算资金余额误写为 0/200，实为 700/500）。修正这两处测试断言后 `ledger-verify-2`：38/38。
2. 补充 `AccountClosureStandInTest`（2）、`HoldConcurrencyTest`（1）、`A02AppendOnlyAndConsistencyTest`（2）后 `ledger-verify-3`：43/43。
3. `full-verify-a02`（`mvn.cmd -B clean verify`）：退出码 0，53/53。
4. **独立 SQL 发现测试夹具污染**：`full-verify-a02` 后全库 `frozen_mismatch_accounts = 1` —— 来源是 `PostingAvailableBalanceTest` 在 A02 冻结实现前用裸 SQL 直接把 `account.frozen_fen` 改为 500（无对应有效冻结明细）。改为通过真实 `HoldService.createHold` 写入 ACTIVE 冻结（保持不变量）后重新全新初始化临时实例并重跑 `mvn.cmd -B clean verify`（`full-verify-a02-final.log`）：退出码 0、53/53，最终 SQL 全部不变量为 0（见第 8 节）。
5. 未跳过、未禁用、未删除任何测试；仅对两处测试断言做了与新增功能一致的修正（405 与余额笔误）。

## 7. 最终构建与测试结果

最终命令（仓库根 `D:\java--files\Bank`，OpenJDK 17.0.2 / Maven 3.9.16，隔离临时 MySQL 8.4.11）：

```powershell
powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action init    # 新临时实例 + 应用 V1..V4
Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-ledger-test-mysql\test-db.env.ps1")
mvn.cmd -B clean verify
```

- `test-mysql.ps1 -Action init` 退出码 0（`applied migrations: V1…, V2…, V3__till_and_cash.sql, V4__holds.sql`；`schema bank_ledger_test reset: tables=16 subjects=5`）。
- `mvn.cmd -B clean verify` **退出码 0**；`BUILD SUCCESS`；`Total time: 53.963 s`；`Finished at: 2027-01-01T11:33:25+08:00`；日志无 `[ERROR]`。

Reactor 摘要（`full-verify-a02-final.log`）：

```text
[INFO] bank-parent ........................................ SUCCESS [  0.138 s]
[INFO] bank-contracts ..................................... SUCCESS [  1.193 s]
[INFO] bank-gateway ....................................... SUCCESS [  9.239 s]
[INFO] bank-iam ........................................... SUCCESS [  6.227 s]
[INFO] bank-ledger ........................................ SUCCESS [ 19.047 s]
[INFO] bank-payment ....................................... SUCCESS [  5.967 s]
[INFO] bank-channel-mock .................................. SUCCESS [  6.167 s]
[INFO] bank-clearing ...................................... SUCCESS [  5.633 s]
[INFO] BUILD SUCCESS
```

测试计数（全部 0 失败、0 错误、0 跳过）：

| 模块 | 测试类（数量 / 耗时） | 合计 |
| --- | --- | ---: |
| bank-gateway | `GatewayApplicationTests`（2） | 2 |
| bank-iam | `IamApplicationTests`（2） | 2 |
| **bank-ledger** | `A02AppendOnlyAndConsistencyTest` 2（4.353 s）、`AccountClosureStandInTest` 2（3.155 s）、`AccountLifecycleIntegrationTest` 5（1.358 s）、`AccountOpeningIntegrationTest` 7（0.239 s）、`CustomerReferenceAndAccountMaskingTest` 2（0.065 s）、`HoldConcurrencyTest` 1（0.071 s）、`InternalPostingServiceTest` 5（0.147 s）、`LedgerApplicationTests` 2（0.043 s）、`LedgerReplayAndPermissionTest` 3（0.051 s）、`PostingAvailableBalanceTest` 1（0.035 s）、`PostingInputSnapshotTest` 3（0.060 s）、`PostingIntegrityClassificationTest` 1（1.236 s）、`PostingRollbackTest` 2（0.832 s）、`TellerCashIntegrationTest` 7（1.425 s） | **43** |
| bank-payment | `PaymentApplicationTests`（2） | 2 |
| bank-channel-mock | `ChannelMockApplicationTests`（2） | 2 |
| bank-clearing | `ClearingApplicationTests`（2） | 2 |
| **合计** | | **53** |

### 7.1 A02 新增测试覆盖点（真实 HTTP/服务 + 真实 MySQL 8，无 H2）

- `PostingAvailableBalanceTest`：客户存款 700、人工冻结 500 → 可用 200；借记 201 被拒 422 `INSUFFICIENT_FUNDS`（无凭证/分录/指令、余额冻结版本不变），借记恰好 200 成功 → 账面 500 == 冻结 500、可用 0。
- `PostingIntegrityClassificationTest`：spy 注入 `ck_entry_amount` 完整性错误 → 422 `LEDGER_INTEGRITY_VIOLATION`、`retryable=false`、分录写入仅 1 次、不出现 `IDEMPOTENCY_*`、事务全回滚。
- `TellerCashIntegrationTest`（7）：①钱箱创建/重放/现金账号掩码/查钱箱；错柜员开班 403 `TELLER_MISMATCH`；开班/重放/同钱箱二次开班 409 `SESSION_ALREADY_OPEN`；现金存入 1000.00 元（重放同号、同号不同额 409 + 审计、凭证 2 行 借钱箱现金/贷客户存款）；支取 300.00 元（`PENDING`、重放不重复入账）；交付确认 `DELIVERED`（重放、新单号重复交付 409、重发支取仍返回原凭证与 `DELIVERED`、交付事件 1 条）；查钱箱与实盘相符关班（无差错、重放、已关闭新号 409、已关闭班次再存款 422 `SESSION_CLOSED`）。②现金不足（空钱箱支取 422）、客户余额不足（500.01 元 422）、冻结 300.00 后支取 200.01 元 422（不侵占冻结）、恰取可用 200.00 元成功（可用 0）、解冻后恢复；以上被拒均无单据/凭证/指令残留。③个人与企业账户：止付取款 422 `ACCOUNT_RESTRICTED`、存款允许；全部限制存款 422 `ACCOUNT_BLOCKED`、取款 422 `ACCOUNT_RESTRICTED`；解除恢复；事件 3 条。④限制幂等重放/同号不同内容 409/非法动作 400/非法审批号 400/非法迁移 409 + `account_event` 只增 1 条。⑤交付不明（`UNKNOWN`）：`manualReviewRequired=true`、`discrepancyId`、查单与交易查单解释一致、再次 `DELIVERED` 422 `DELIVERY_UNKNOWN_MANUAL_REVIEW`、重发原支取不重复入账/交付（凭证 1、交付事件 1）、`till_discrepancy(DELIVERY_UNKNOWN,PENDING)` 1 条、未知交易 404。⑥实盘 999.99 元 vs 账面 1000.00 元 → `differenceFen=-1`、`till_count` 1 条、`till_discrepancy(COUNT_DIFF,PENDING,amount=-1)` 1 条、余额不变、重放同结果不重复建单、新号再盘点 409、负数实盘 400。⑦8 线程并发同号支取：全部 200、同一 `journalNo`、创建 1/重放 7、`journal` 1 张、分录 2 条、余额只变一次；8 线程并发同号交付确认：全部 200 `DELIVERED`、创建 1/重放 7、`cash_delivery_event` 1 条。
- `AccountLifecycleIntegrationTest`（5）：①人工冻结 600.00 元（重放、改额 409 + 审计、超额 400.01 元 422 `HOLD_EXCEEDS_BOOK` 无残留、恰好 400.00 元成功、零额 400、坏审批 400、坏币种 400、未知账户 404、银行内部账户 422 `HOLD_NOT_ALLOWED`）；解冻（重放、新号重复解冻 409 `HOLD_ALREADY_RELEASED`、冻结事件 2 条、缺失冻结 404、`frozen == Σ ACTIVE hold`、止付后新冻结 422）。②2 线程不同冻结号各 300.00 元并发：恰 1 成功 1 拒绝、冻结 300.00 元、ACTIVE 冻结 1 条；8 线程同号冻结 200.00 元：全部 200、创建 1/重放 7、`fund_hold` 1、`hold_event` 1、冻结 500.00 元且与有效明细一致。③非零余额销户 422 `ACCOUNT_NOT_EMPTY`、有冻结销户 422 `ACCOUNT_HAS_FROZEN`（均保持 ACTIVE 无指令残留）；非法审批号 400；未知账户 404；ACTIVE 解除限制 409 `ACCOUNT_STATE_CONFLICT`。④无检查器的生产上下文：零余额销户 → **202 CLOSING / `PENDING_VERIFICATION`**，两项依赖均 `UNAVAILABLE` 且带说明，`CLOSING_REQUESTED` 事件 1、无 `CLOSED` 事件；同号重试仍 202 `replayed=true`；待销户后存款/取款 422 `ACCOUNT_CLOSING`、冻结 422 `HOLD_NOT_ALLOWED`、限制 409、查询仍可用。⑤流水：三笔（存 1000.00/取 300.00/存 200.00）→ limit=2 第一页 2 条 `hasMore=true` + `nextCursor`，第二页 1 条 `hasMore=false`、无重复无遗漏、3 条 `effectFen` = +100000/-30000/+20000 合计 90000 == 账面；日期闭区间过滤、越界为空；非法游标 400 `INVALID_CURSOR`、limit=0/201 400、未知账户 404；交易查单存款单 `RECEIVED`/支取单 `PENDING` 与对应 `journalNo` 一致、未知交易 404。
- `AccountClosureStandInTest`（2，`@Import(ClosureStandInConfig)`）：①真实扫描顺序：支付 `PENDING` → 202 CLOSING/`PENDING_DEPENDENCIES`（依赖状态可见，重放 `replayed=true`）；差错 `UNAVAILABLE` → 202 CLOSING/`PENDING_VERIFICATION`；两项 `CLEAR` → 200 CLOSED/`COMPLETED`，`account_event(CLOSING_REQUESTED)`=1、`account_event(CLOSED)`=1、`audit(CLOSURE_COMPLETED)`=1；新申请号再销户 409 `ACCOUNT_ALREADY_CLOSED`；销户后存款/取款 422 `ACCOUNT_CLOSED`、冻结 422 `HOLD_NOT_ALLOWED`、限制 409，查询/历史流水仍可读。②8 线程并发同号销户：全部 200 CLOSED/COMPLETED，创建 1/重放 7，`CLOSED` 事件 1、`CLOSURE_COMPLETED` 审计 1、`ACCOUNT_CLOSE` 指令 1。
- `HoldConcurrencyTest`（1）：同一冻结号 2 个不同申请号并发解冻 → 恰 1 成功 200 `RELEASED`、1 个 409 `HOLD_ALREADY_RELEASED`；冻结归零、`hold_event` 2 条（RELEASED 仅 1）、未释放的指令行回滚。
- `A02AppendOnlyAndConsistencyTest`（2）：①运行账号对 `hold_event`、`cash_delivery_event`、`till_count`、`till_discrepancy` 各 UPDATE/DELETE 共 8 条语句全部被 MySQL 以 **1142** 拒绝；`teller_till` UPDATE 权限保留（`WHERE 1=0` 影响 0 行）。②通过服务完成钱箱/班次/存款/两笔支取（一笔 `DELIVERED`、一笔 `UNKNOWN`）/冻结/解冻/关班后，独立 SQL：重放差异 0、失衡凭证 0、单条分录凭证 0、`account.frozen_fen == Σ ACTIVE hold` 不一致 0、非法余额 0、各币种借贷总额相等且为正；本用例余额 60000 分、钱箱现金 60000 分、3 张现金单据/3 张凭证、`DELIVERY_UNKNOWN` 待处理 1 条、无盘点差异、`hold_event` 2 条。

## 8. 最终独立 SQL 证据（终版全量测试后，运行账号直读测试库）

身份：`CURRENT_USER() = bank_ledger_app@127.0.0.1`，`DATABASE() = bank_ledger_test`。

```text
replay_mismatch_accounts = 0     -- 从零重放全部 journal_entry 与每个 account.book_fen 快照不一致的账户数
unbalanced_journals      = 0     -- 按 (journal_no,currency) 借贷合计不等或 <=0 的凭证数
thin_journals            = 0     -- 分录数 < 2 的凭证数
frozen_mismatch_accounts = 0     -- account.frozen_fen 与 Σ ACTIVE fund_hold.amount_fen 不一致的账户数
invalid_balance_accounts = 0     -- book_fen<0 或 frozen_fen<0 或 frozen_fen>book_fen 的账户数
CNY DEBIT  total_fen = 2,134,100 (47 条)
CNY CREDIT total_fen = 2,134,100 (47 条)
```

A02 新表行数与状态分布（同一库）：

| 表 | 行数 / 状态 |
| --- | --- |
| teller_till | 16 |
| till_session | 16 |
| cash_slip | 32（RECEIVED 20、PENDING 7、DELIVERED 3、UNKNOWN 2；32 张单据对应 32 个不同凭证号） |
| cash_delivery_event | 5 |
| till_count | 3 |
| till_discrepancy | 3（COUNT_DIFF/PENDING 1、DELIVERY_UNKNOWN/PENDING 2） |
| fund_hold | 9（ACTIVE 5、RELEASED 4、CONSUMED 0） |
| hold_event | 13 |

运行账号对 A02 追加型表的写权限实测（MySQL 客户端原文，另一轮同一实例）：

```text
ERROR 1142 (42000) at line 1: UPDATE command denied to user 'bank_ledger_app'@'localhost' for table 'hold_event'
ERROR 1142 (42000) at line 1: UPDATE command denied to user 'bank_ledger_app'@'localhost' for table 'cash_delivery_event'
ERROR 1142 (42000) at line 1: UPDATE command denied to user 'bank_ledger_app'@'localhost' for table 'till_count'
```

## 9. 变更文件清单（A02）

本 Agent 修改（既有文件）：

- `bank-ledger/src/main/java/com/example/bank/ledger/api/AccountController.java`（新增 `GET /v1/accounts/{id}/entries`）
- `bank-ledger/src/main/java/com/example/bank/ledger/domain/LedgerException.java`（新增 `forbidden` 403 工厂）
- `bank-ledger/src/main/java/com/example/bank/ledger/posting/InternalPostingService.java`（显式可用余额/冻结校验、止付仅允许增加余额的记账、仅主键冲突走幂等、其他完整性错误 422 `LEDGER_INTEGRITY_VIOLATION`）
- `bank-ledger/src/main/java/com/example/bank/ledger/service/AccountService.java`、`CustomerService.java`（完整性错误分类收紧）
- `bank-ledger/src/main/java/com/example/bank/ledger/repository/AccountMapper.java`、`AccountEventMapper.java`、`JournalMapper.java`、`JournalEntryMapper.java` 及对应 4 个 XML（`updateFrozen`、`updateStatus`、事件回填主键与按 id 查询、按业务号查凭证、账户流水分页）
- `bank-ledger/src/main/java/com/example/bank/ledger/support/JdbcErrors.java`（`isLedgerCommandDuplicate`）、`RequestIds.java`（`TELLER-`/`APR-`/`AUTH-`/`CONF-` 合成引用、`sessionId`/`tillId`/`holdNo`/`requireField`）
- `bank-ledger/src/test/java/com/example/bank/ledger/AccountOpeningIntegrationTest.java`（仅 1 处：`POST /v1/accounts/ACC-x/entries` 断言由 404 改为 405，原因见 6.1）
- `bank-ledger/README.md`、`sql/mysql/ledger/README.md`、`sql/mysql/ledger/runtime-grants.sql`、`sql/mysql/ledger/test-mysql.ps1`（迁移循环）

本 Agent 新增：

- 迁移：`sql/mysql/ledger/V3__till_and_cash.sql`、`sql/mysql/ledger/V4__holds.sql`
- 主代码：`api/TellerController.java`、`api/CashController.java`、`api/HoldController.java`、`api/AccountLifecycleController.java`、`api/LedgerQueryController.java`；`api/dto/TellerDtos.java`、`CashDtos.java`、`HoldDtos.java`、`LifecycleDtos.java`、`EntriesDtos.java`；`closure/ClosureDependencyChecker.java`、`ClosureDependencyResult.java`、`ClosureDependencyPolicy.java`；`repository/TellerTillMapper.java`、`TillSessionMapper.java`、`CashSlipMapper.java`、`CashDeliveryEventMapper.java`、`TillCountMapper.java`、`TillDiscrepancyMapper.java`、`FundHoldMapper.java`、`HoldEventMapper.java` 及对应 8 个 XML；`service/TellerService.java`、`CashService.java`、`HoldService.java`、`AccountLifecycleService.java`、`LedgerQueryService.java`；`support/JdbcValues.java`
- 测试：`PostingAvailableBalanceTest.java`、`PostingIntegrityClassificationTest.java`、`TellerCashIntegrationTest.java`、`AccountLifecycleIntegrationTest.java`、`AccountClosureStandInTest.java`、`HoldConcurrencyTest.java`、`A02AppendOnlyAndConsistencyTest.java`、`support/ApiTestBase.java`、`support/ClosureStandInConfig.java`
- 文档：`docs/implementation/A02-report.md`（本报告）

未改动（保留）：根 `pom.xml`、各其他模块、`V1`/`V2` 迁移、`bank-ledger/pom.xml`（无新依赖）、`application*.yml`（连接与端口配置未变）、A00/A01/A01-R1 报告与全部设计/验收文档。Codex 写入的根 `README.md` 与 `docs/agents/A01-review.md` 原样保留。

`git status --short --untracked-files=all`：本报告写入前 164 条未跟踪记录（写入后 165 条），其中 `target/` 条目 0；`git ls-files` 0、提交 0、远端 0。

## 10. 复现命令与清理

```powershell
Set-Location 'D:\java--files\Bank'
$env:JAVA_HOME = 'D:\soft\openjdk17'
$env:Path = "$env:JAVA_HOME\bin;D:\soft\Maven\apache-maven-3.9.16\bin;$env:Path"

# 1) 隔离临时 MySQL 8（归属标记/随机口令/只管理自己的实例，仓库外 %TEMP%\bank-ledger-test-mysql）
powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action init
#    init 会应用 V1..V4 并重置 bank_ledger_test（16 张表），应用 runtime-grants.sql

# 2) 加载测试连接环境变量（执行策略禁止点源时用 Invoke-Expression）
Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-ledger-test-mysql\test-db.env.ps1")

# 3) 模块 verify 与全仓回归（JDK 17）
mvn.cmd -B -pl bank-ledger -am verify
mvn.cmd -B clean verify

# 4) 停止并手工删除自己的临时目录
powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action stop
Remove-Item -Recurse -Force "$env:TEMP\bank-ledger-test-mysql"
```

- 本轮原始日志（仓库外、非交付物）：`D:\DeepSeekWork\bank-a02-logs\a02-repro-posting.log`、`a02-repro-all-new-tests.log`、`ledger-verify-1..3.log`、`full-verify-a02.log`、`full-verify-a02-final.log`、`compile-a02.log`。
- 清理：临时 MySQL 8 实例已 `-Action stop` 停止，`%TEMP%\bank-ledger-test-mysql`（含独立 datadir、归属标记与随机口令文件）已删除；13306/13311/13313 无监听；临时 mysqld 进程 0；本轮 `java.exe` 进程 0；现有 3306 MySQL 服务 PID 仍为 6868/8212、状态 Running，全程未连接、未改动；未读取或改动任何用户凭证、系统环境变量、`settings.xml` 或全局 MySQL 配置。

## 11. 偏离项、已知风险与未验证项

### 偏离项

- 无架构/范围偏离。实现取舍：
  1. 钱箱创建使用 `POST /v1/tills`（00-core 表格未列出但“开一只零余额柜员钱箱”需要入口）；`teller_till` 与班次分表，同一钱箱活动班次由生成列唯一约束保证。
  2. 现金存入/支取在单次请求内“受理并记账”，存入 `deliveryState=RECEIVED`、支取 `PENDING` 后由交付确认接口置 `DELIVERED/UNKNOWN`；受理与记账之间没有可观察的中间 `ACCEPTED` 状态（失败整笔回滚）。
  3. 销户未完成时返回 HTTP **202** + 响应体（`CLOSING` / `PENDING_DEPENDENCIES` / `PENDING_VERIFICATION`）；同申请号重试会重新评估依赖（依赖变为 CLEAR 时可完成，返回 200 `replayed=true`）。新申请号在账户已 `CLOSED` 后 409 `ACCOUNT_ALREADY_CLOSED`。
  4. 人工解冻仅支持全额解冻；不支持部分解冻或部分核销（交易冻结/核销留给 A07/A10）。
  5. `A01` 既有测试 `noArbitraryPostingHttpEndpointIsExposed` 的一行断言由 404 改为 405（原因：新增 GET 流水端点，同一路径 POST 不被允许为 405）；其余记账路径仍断言 404。

### 已知风险 / 未验证项

1. **无真实鉴权**：A02 未接入 IAM/登录/角色/令牌（A04）。合成 `TELLER-`/`APR-`/`AUTH-`/`CONF-` 引用仅格式校验，`X-Client-Id` 可由调用方自报；柜员一致性只核对班次与钱箱归属。**不具备真实权限隔离，不得对外暴露。**
2. **销户依赖**：`payment-in-flight` 与 `clearing-exceptions` 在生产上下文没有实现（都按 `UNAVAILABLE` 保持 `CLOSING`），即默认无法完成销户（符合“缺失检查不得放行”）；仅以测试替身演示 PENDING/CLEAR/UNAVAILABLE。`posting_control`（结算占用）表尚未引入（A10），因此“无结算占用”目前没有独立本地检查，接入支付/差错/结算时需扩展必需依赖清单并补测试。销户依赖的“账户在途支付/差错”查证未对接真实（或模拟）payment/clearing 服务。
3. **未实现柜员领现/缴现（钱箱 ↔ 金库）**：不在 A02 卡列出的实现项内；A02 的钱箱现金仅来自客户现金存入、支出于客户现金支取。00-core 矩阵中的金库交易留给后续任务。
4. **冻结类型**：仅人工冻结 `MANUAL`；交易冻结、核销（CONSUMED）、部分解冻/核销、支付/差错关联未实现（A07/A10）。`fund_hold` 的 `item_no` 等后续字段未预置，迁移留待后续新增 `V5+`。
5. **并发与性能**：并发测试为 2–8 线程（同号单据/交付、并发冻结、并发解冻、并发销户、并发同号开班等）；未做 100 并发、异号竞争、反向并发死锁重试、锁等待/执行计划/吞吐（A03 范围）。未对 `teller_till/till_session/cash_slip/hold_event` 做 `EXPLAIN` 或数据量评估。
6. **环境**：仅在 Windows 11 + JDK 17.0.2 + Maven 3.9.16 + MySQL 8.4.11 隔离临时实例实测；MySQL 8.0、Linux/macOS 未验证；未单独 `java -jar` 启动打包产物做 A02 接口冒烟（HTTP 测试使用随机端口真实 Spring 上下文；全仓 verify 已生成可执行 jar）。
7. **A01 验收记录中的后续设计事项本轮未处理**：幂等主键 `utf8mb4_0900_ai_ci` 对业务号大小写不敏感的问题；A03 并发压测与执行计划。按 A02 指令未改这些内容。
8. **金额/字段边界**：`countedFen` 上限复用 `AmountLimits.MAX_AMOUNT_FEN`（10^18 分），负数拒绝；`reason` ≤128、`detail` ≤256 字符；超长会导致 422/400 而非静默截断。
9. **掩码**：`cashAccountNo` 与既有一致使用前 2 后 4 掩码；账号全号仅存 `account` 表。`cashAccountId`（accountId）按设计对外可用；不对 `cashAccountId` 再做隐藏。
10. **202 与错误语义**：销户未完成使用 202 表示“已受理未完成”，客户端应以查询账户状态/流水确认，不应重试新申请号；同号重试安全。

### 未解决问题

- 无阻塞问题、无需 Codex 裁决的架构调整。

## 12. 停止点

A02 已按任务卡实施并自测，**等待 Codex 独立验收**；未开始 A03，未提交 git，未推送，未改动设计文档、根工程与历史迁移。
