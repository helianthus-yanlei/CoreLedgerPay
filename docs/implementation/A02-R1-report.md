# A02-R1 缺陷修复报告

- 任务编号：A02-R1（只修 Codex 指出的 A02 三项缺陷并补回归；不进入 A03）
- 实施角色：DeepSeek Harness（工程实施 Agent）
- 工程目录：`D:\java--files\Bank`
- 报告时间：2027-01-01（Asia/Shanghai）
- 状态：**待 Codex 复验**。未提交、未推送。

## 1. 结论摘要

- 三项缺陷均**先复现、再修复**：在未改生产代码时运行 11 个新回归测试，结果 **8 失败 + 0 错误（退出码 1）**；真实 MySQL 中复现了 `10.9` 分存入落为 10 分、`10.9` 分支取落为 10 分、`2.9` 分冻结落为 2 分、`100.9` 分盘点返回 200 关班；外部依赖替身 CLEAR 时 PENDING/UNKNOWN 取款与受限账户销户均返回 200 并落库 CLOSED；支取仍 PENDING 时关班返回 200 CLOSED 且关班后首次交付确认返回 200 DELIVERED。
- 修复后：`bank-ledger` 全模块 `mvn.cmd -B -pl bank-ledger -am verify` **退出码 0，54/54 通过**（原 43 + 新增 11）；最终全仓 `mvn.cmd -B clean verify` **退出码 0，8 个 reactor 项全部 SUCCESS，64 个测试全部通过（`bank-ledger` 54 个，其余 5 个模块 10 个），0 失败、0 错误、0 跳过**，总耗时 1:03 min。
- 最终全量测试后的独立 SQL（运行账号 `bank_ledger_app@127.0.0.1`）：重放差异 0、失衡凭证 0、少分录凭证 0、冻结不一致 0、非法余额 0；**已销户账户存在未交付取款 0、已销户账户存在关联待处理差错 0、已关闭班次存在 PENDING 单据 0**；CNY 借/贷各 **3,236,100 分（各 84 条）**。
- 仅修改 `bank-ledger`（代码、测试、模块 README）并新增本报告；**未改数据库迁移**（三项修复不需要 DDL 变更，V1–V4、`sql/mysql/ledger` 脚本与授权均保持原样）；未触碰 Codex 写入的根 `README.md` 与 `docs/agents/A02-review.md`（2027-01-01 14:32，原样保留）。

## 2. 基线、范围与外部改动

- 基线：A02 首轮交付（Commit 前全部未跟踪文件；8 项 reactor、53 测试全过）已由 Codex 独立复跑并退回修复（记录见 [docs/agents/A02-review.md](../agents/A02-review.md)）。A02-R1 开始前无 `java.exe` 运行、临时 MySQL 实例与目录不存在，现有 3306 MySQL 服务 Running（PID 6868/8212）。
- 外部同期变更（非本 Agent 改动，原样保留）：根 `README.md` 与 `docs/agents/A02-review.md`（14:32，Codex）。
- 未改动：根 `pom.xml`、`bank-ledger/pom.xml`（无新依赖）、`sql/mysql/ledger/**`（V1–V4、`runtime-grants.sql`、`test-mysql.ps1`、`mysql-owner-check.ps1`、README 本轮未改）、`bank-ledger/src/main/resources/application.yml`、其余 6 个模块、设计/验收文档、A00/A01/A01-R1/A02 历史报告。
- 本轮变更文件（A02-R1 涉及 19 个既有/新增文件 + 本报告）：见第 8 节。

## 3. 缺陷复现（修复前真实执行）

新建测试：`StrictJsonAmountIntegrationTest`（4）、`ClosureLocalEvidenceStandInTest`（3）、`SessionCloseAndDeliverySerializationTest`（4）。在未改生产代码时运行：

```text
mvn.cmd -B -pl bank-ledger -am test '-Dtest=StrictJsonAmountIntegrationTest,ClosureLocalEvidenceStandInTest,SessionCloseAndDeliverySerializationTest' '-DfailIfNoSpecifiedTests=false'
退出码 1：Tests run: 11, Failures: 8, Errors: 0, Skipped: 0
```

| 缺陷 | 复现断言（修复前失败原文） | 数据库/运行证据 |
| --- | --- | --- |
| P0-01 金额被截断 | `[amountFen=10.9 must be rejected] expected: 400 but was: 200`（存入、支取）；`[amountFen=2.9 must be rejected] expected: 400 but was: 200`（冻结）；`[countedFen=100.9 must be rejected] expected: 400 but was: 200`（盘点关班） | 修复前测试库 `cash_slip` 落库 `SLIP-STRICT-D-… amount_fen=10 RECEIVED`、`SLIP-STRICT-W-… amount_fen=10 PENDING`；`fund_hold HLD-STRICT-… amount_fen=2 ACTIVE`；关班会话已被置为 CLOSED（counted 100） |
| P0-02 未决现金业务仍可销户 | `ClosureLocalEvidenceStandInTest.closureRejects…:53 expected: 422 but was: 200`（外部两项替身均 CLEAR，存入 100 分再取尽，取款 PENDING 即返回 200 并入 CLOSED）；`restrictedAccountsCannotBypassReleaseToClose:129 expected: 409 but was: 200`（DEBIT_BLOCKED 账户直接销户成功） | 修复前该场景账户被写成 `CLOSED`（无本地证据核对） |
| P1-03 交付与关班不互斥 | `SessionCloseAndDeliverySerializationTest.closeSessionIsBlocked…:38 expected: 422 but was: 200`（PENDING 时关班成功）；`firstTimeConfirmationAfterClosedSession…:157 expected: 422 but was: 200`（已关班后首次交付确认成功） | 修复前 PENDING 单据所属班次可被置 CLOSED，且关班后仍能首次 DELIVERED |

（3 个并发/人工队列用例在旧代码下偶然通过：并发确认与关班、并发交付与销户、UNKNOWN 关班；修复后它们与其余用例全部通过，见第 6 节。）

## 4. 修复内容

### 4.1 P0-01 · JSON 分金额严格整数（禁止先截断再校验）

- 新增 `bank-ledger/src/main/java/com/example/bank/ledger/support/StrictFenDeserializer.java`（`JsonDeserializer<Long>`）：仅接受 `JsonToken.VALUE_NUMBER_INT` 且数值类型为 `INT/LONG/BIG_INTEGER`；用 `BigInteger` 校验 `Long.MIN_VALUE..Long.MAX_VALUE` 范围后返回 `longValue()`。小数（`10.9`、`10.0`、`1e2` 均为 `VALUE_NUMBER_FLOAT`）、字符串（`"10"`）、布尔、`null`、数组、对象、超出 long 的大整数一律抛 `JsonMappingException` → Spring `HttpMessageNotReadableException` → 统一 **400 `INVALID_REQUEST`**，在任何业务代码执行之前拒绝。
- 在三个请求记录的分金额字段上启用：`CashDtos.CashSlipRequest.amountFen`（存入/支取共用）、`HoldDtos.CreateHoldRequest.amountFen`、`TellerDtos.CloseSessionRequest.countedFen`，注解 `@JsonDeserialize(using = StrictFenDeserializer.class)`。服务层原有 `amountFen == null / <=0 / > AmountLimits.MAX_AMOUNT_FEN` 与 `countedFen < 0 / > MAX` 校验保留（超业务上限 400 `AMOUNT_OUT_OF_RANGE` / `INVALID_REQUEST`）。
- 新增 `bank-ledger/src/main/java/com/example/bank/ledger/config/JacksonStrictConfiguration.java`：通过 `Jackson2ObjectMapperBuilderCustomizer` 为 Mvc 的 ObjectMapper 开启 `JsonParser.Feature.STRICT_DUPLICATE_DETECTION`，同一对象内同名字段重复（例如 `"amountFen":10,"amountFen":11`）解析即失败 → 400 `INVALID_REQUEST`。
- 反例均零副作用：解析失败发生在 Controller/Service 之前，不写 `ledger_command`/`cash_slip`/`fund_hold`/`till_count`/凭证，不改余额/冻结/班次；随后用**原业务号**（同一 slipNo/holdNo/requestNo）以严格整数纠正提交成功（测试断言 `replayed=false`、金额与余额精确匹配）。

### 4.2 P0-02 · 销户锁定并核对本地未完结现金证据、受限状态须先解除

- `AccountLifecycleService` 注入 `CashSlipMapper` 与 `TillDiscrepancyMapper`：
  - **销户申请事务**（`doRequestClosure`，已持账户 `FOR UPDATE` 锁）：`CLOSED` → 409 `ACCOUNT_ALREADY_CLOSED`；`DEBIT_BLOCKED`/`BLOCKED` → **409 `ACCOUNT_STATE_CONFLICT`**（“账户处于受限状态，须先解除限制后才能销户”，不写事件、不建指令）；`CLOSING` → 回填指令并进入依赖检查；仅 `ACTIVE` 可继续，并调用 `assertNoLocalUnfinishedCashBusiness`。
  - **最终完成事务**（`doCompleteClosure`，再次 `FOR UPDATE` 锁账户）：复查 `CLOSING` 后再次调用 `assertNoLocalUnfinishedCashBusiness`，然后核对冻结/余额并置 `CLOSED`。
  - `assertNoLocalUnfinishedCashBusiness(accountId, bizNo)`：`cash_slipMapper.lockByAccountId(accountId)`（`SELECT … WHERE account_id = ? ORDER BY slip_no FOR UPDATE`，以统一锁序锁住该账户全部现金单据）；存在 `WITHDRAWAL` 且 `delivery_state = 'PENDING'` → 422 `ACCOUNT_HAS_PENDING_WITHDRAWAL`；存在 `WITHDRAWAL` 且 `UNKNOWN` → 422 `ACCOUNT_HAS_UNKNOWN_DELIVERY`；再查询与这些单据关联的 `till_discrepancy(status='PENDING')`（`findPendingByAccountId`，JOIN `cash_slip`）非空 → 422 `ACCOUNT_HAS_PENDING_DISCREPANCY`。只有取款全部 `DELIVERED`（存款 `RECEIVED`）、无关联待处理差错才允许继续。
  - 外部依赖策略未变：`payment-in-flight` 与 `clearing-exceptions` 无检查器/异常/空结果仍为 `UNAVAILABLE` → 保持 `CLOSING`（202），不默认放行；被测替身 CLEAR 时也**不能**替代上述本地核对（本地核对发生在事务一与事务二内，依赖检查在事务外，二者同时满足才 `CLOSED`）。
- 新增 Mapper 查询：`CashSlipMapper.lockByAccountId`、`CashSlipMapper.lockBySessionId`、`TillDiscrepancyMapper.findPendingByAccountId`（均新增 XML `<select>`，不涉及表结构变更）。
- **实现中发现的权限约束与处理**：首次实现时对 `till_discrepancy` 使用 `SELECT … FOR UPDATE`，运行账号仅有该追加表的 `SELECT, INSERT`，MySQL 返回 `SELECT with locking clause command denied … table 'till_discrepancy'`，销户接口 500（`ledger-verify-1` 中 7 个失败均由此引起）。**未扩大运行账号权限**（保持只追加表无 UPDATE/LOCK），改为在已持有该账户全部 `cash_slip` 行锁之后以普通 SELECT 读取 `till_discrepancy`：`DELIVERY_UNKNOWN` 差错只能由 `CashService.confirmDelivery` 在锁住对应 `cash_slip` 的同一事务内插入，故销户锁定单据行后读到的待处理差错是串行一致、无遗漏的。修正后销户相关测试全部通过（`ledger-verify-2`）。

### 4.3 P1-03 · 交付确认与关班统一锁序串行；PENDING 阻断关班；UNKNOWN 可关班保留追溯；已关班不得首次确认但重放可用

- 统一锁序：**till → session → slip → account（升序）**。
  - `TellerService.doCloseSession`（关班）：锁 `teller_till` → 锁 `till_session` → 校验 OPEN/归属 → `cashSlipMapper.lockBySessionId(sessionId)` 锁定该班次全部 `cash_slip`：若存在 `delivery_state = 'PENDING'` → **422 `SESSION_HAS_PENDING_DELIVERY`**（整事务回滚：无 `till_count`/无 `till_discrepancy`/无 `TILL_CLOSE` 指令/班次仍 OPEN）；`UNKNOWN` 已移交人工且 `till_discrepancy(DELIVERY_UNKNOWN,PENDING)` + `cash_delivery_event` 保留追溯，**不阻断关班**；`DELIVERED`/`RECEIVED` 正常；之后才锁钱箱现金科目账户并写盘点/关班。
  - `CashService.doConfirmDelivery`（交付确认）：先通过 `ledger_command`（唯一键 `CASH_DELIVERY_CONFIRM + requestNo`）占位；非锁定读取单据取得 till/session 后按 **till → session → slip** 依次加锁，再复核单据状态：`UNKNOWN` → 422 `DELIVERY_UNKNOWN_MANUAL_REVIEW`；`DELIVERED` → 409 `DELIVERY_ALREADY_CONFIRMED`；`PENDING` 且班次非 `OPEN` → **422 `SESSION_CLOSED`**（“班次已关闭，不能首次确认交付”，零副作用：单据仍 PENDING、无交付事件、无幂等指令保留）。仅在班次 `OPEN` 时才允许 `PENDING → DELIVERED/UNKNOWN`。
  - **幂等重放**：相同 `requestNo` 的重复交付确认在 `ledger_command` 主键冲突后走 `resolveDeliveryReplay`，直接读取已提交指令与当前单据返回原结果（`replayed=true`），**不经过**班次 OPEN 检查：已关班后重放原 `DELIVERED` / 原 `UNKNOWN` 确认均返回 200 + 原状态，不新增交付事件。
  - 关班与现金存取/销户的锁序关系：现金存取 `till → session → account`（与关班共享 till/session 前缀）；销户为 `account → slip`（交付确认不申请账户锁），无环路；测试并发运行未出现死锁/锁等待失败。
- 测试夹具修正（仅测试代码）：`AccountClosureStandInTest.zeroedAccountWithOpenSession` 与 `AccountLifecycleIntegrationTest.closureWithoutDependencyCheckersFailsClosed…` 在原取款后补一次 `DELIVERED` 交付确认（新规则下 PENDING 取款会正确阻断销户）；`SessionCloseAndDeliverySerializationTest.firstTimeConfirmationAfterClosedSession…` 用裸 SQL 制造的“旧版本异常遗留状态”在断言后恢复班次为 `OPEN`，避免污染全库不变量（首次独立 SQL 检查曾发现 `closed_session_pending_slip = 1` 即来自该夹具；还原后终版为 0）。未删除、未跳过、未放宽任何既有断言。

## 5. 修改文件清单

修改（既有）：

- `bank-ledger/src/main/java/com/example/bank/ledger/api/dto/CashDtos.java`、`HoldDtos.java`、`TellerDtos.java`（分金额字段严格反序列化注解）
- `bank-ledger/src/main/java/com/example/bank/ledger/repository/CashSlipMapper.java`、`TillDiscrepancyMapper.java` 及 `bank-ledger/src/main/resources/mapper/CashSlipMapper.xml`、`TillDiscrepancyMapper.xml`（`lockBySessionId`、`lockByAccountId`、`findPendingByAccountId`）
- `bank-ledger/src/main/java/com/example/bank/ledger/service/AccountLifecycleService.java`（受限状态阻断、申请/完成两处本地证据核对）
- `bank-ledger/src/main/java/com/example/bank/ledger/service/CashService.java`（交付确认锁序 till→session→slip；首次确认班次须 OPEN）
- `bank-ledger/src/main/java/com/example/bank/ledger/service/TellerService.java`（关班锁班次单据、PENDING 阻断、UNKNOWN 可关班）
- `bank-ledger/src/test/java/com/example/bank/ledger/AccountClosureStandInTest.java`、`AccountLifecycleIntegrationTest.java`（夹具前置交付确认）
- `bank-ledger/src/test/java/com/example/bank/ledger/support/ApiTestBase.java`（`postRaw` 原始 JSON 请求辅助）
- `bank-ledger/README.md`（A02-R1 规则、错误码、测试清单 54 个）

新增：

- `bank-ledger/src/main/java/com/example/bank/ledger/support/StrictFenDeserializer.java`
- `bank-ledger/src/main/java/com/example/bank/ledger/config/JacksonStrictConfiguration.java`
- `bank-ledger/src/test/java/com/example/bank/ledger/StrictJsonAmountIntegrationTest.java`（4）
- `bank-ledger/src/test/java/com/example/bank/ledger/ClosureLocalEvidenceStandInTest.java`（3）
- `bank-ledger/src/test/java/com/example/bank/ledger/SessionCloseAndDeliverySerializationTest.java`（4）
- `docs/implementation/A02-R1-report.md`（本报告）

未改动（保留）：根 `pom.xml`、`bank-ledger/pom.xml`、`application*.yml`、`sql/mysql/ledger/**`（V1–V4、`runtime-grants.sql`、`test-mysql.ps1`、`mysql-owner-check.ps1`、README）、其他模块、全部设计/验收文档、A00/A01/A01-R1/A02 历史报告、Codex 写入的根 `README.md` 与 `docs/agents/A02-review.md`。**本轮未新增迁移**：三项修复只涉及输入绑定、业务校验与锁定查询，无表结构变更。

## 6. 测试与验证结果

### 6.1 先失败（实现前）

- `StrictJsonAmountIntegrationTest`：4 个测试全部失败（见第 3 节）。
- `ClosureLocalEvidenceStandInTest`：2 失败（PENDING 销户 200 而非 422；受限销户 200 而非 409），1 通过（并发用例）。
- `SessionCloseAndDeliverySerializationTest`：2 失败（PENDING 关班 200 而非 422；已关班首次确认 200 而非 422），2 通过（UNKNOWN 关班、并发用例）。
- 合计 **11 个测试，8 失败、0 错误、3 通过，退出码 1**（`a02r1-repro.log`）。

### 6.2 修复后迭代

1. `ledger-verify-1`（`mvn.cmd -B -pl bank-ledger -am verify`）：54 个测试中 47 通过、**7 失败**——全部为销户路径 500，根因 `SELECT with locking clause command denied … till_discrepancy`（对只追加表使用 `FOR UPDATE`）。未扩权，改为在持有 `cash_slip` 行锁后普通 SELECT 读取 `till_discrepancy`（见 4.2）。
2. `ledger-verify-2`：重置 schema 后 **54/54 通过，退出码 0**（`ledger-verify-2.log`）。
3. 全仓 `full-verify-a02r1.log`：退出码 0，64/64 通过；随后独立 SQL 发现 `closed_session_pending_slip = 1`，定位为本轮测试夹具（异常遗留状态）未还原。
4. 修正夹具还原逻辑（测试代码）后，以**全新**临时实例重新初始化并最终重跑：`full-verify-a02r1-final.log` **退出码 0，8 项 SUCCESS，64/64 通过**，`Finished at 2027-01-01T14:42:23+08:00`，`Total time: 1:03 min`，日志无 `[ERROR]`。

### 6.3 最终结果

- 模块：`mvn.cmd -B -pl bank-ledger -am verify` → 退出码 0，`bank-ledger` **54 个测试全部通过**。
- 全仓：`mvn.cmd -B clean verify` → 退出码 0；Reactor：`bank-parent 0.138s`、`bank-contracts 1.338s`、`bank-gateway 10.466s`、`bank-iam 6.767s`、`bank-ledger 24.053s`、`bank-payment 6.695s`、`bank-channel-mock 6.516s`、`bank-clearing 6.902s` 均 SUCCESS；测试数：gateway 2、iam 2、**ledger 54**、payment 2、channel-mock 2、clearing 2 = **64**，失败 0、错误 0、跳过 0（`full-verify-a02r1-final.log`）。
- 新增/调整的回归覆盖：
  - `StrictJsonAmountIntegrationTest`（4）：①存入 `amountFen`：`10.9`、`10.0`、`1e2`、`"10"`、`true`、`null`、`[10]`、`{"v":10}`、`9223372036854775808`、`99999999999999999999999999`、`1000000000000000001`、`-1` 与重复字段 `10/11` 均 400（`INVALID_REQUEST`/`AMOUNT_OUT_OF_RANGE`），零副作用（无 `ledger_command`/`cash_slip`/`journal`，双方余额 0），纠正为严格整数 100 分后同 `slipNo` 成功、`replayed=false`、客户与钱箱各 100 分。②支取同类反例（客户与钱箱保持 100000 分），纠正 100 分后成功、双方 99900 分、`deliveryState=PENDING`。③冻结同类反例（冻结 0、无 `fund_hold`/`hold_event`/指令），纠正 200 分后 `ACTIVE`、可用 9800 分。④盘点 `countedFen` 同类反例（班次仍 OPEN、无 `till_count`/`till_discrepancy`/`TILL_CLOSE` 指令），纠正 10000 分后同 `requestNo` 关班成功、差额 0。
  - `ClosureLocalEvidenceStandInTest`（3，`@Import(ClosureStandInConfig)` 外部两项均 CLEAR）：①取款 PENDING → 销户 422 `ACCOUNT_HAS_PENDING_WITHDRAWAL`、账户仍 ACTIVE、无 `ACCOUNT_CLOSE` 指令/无 `CLOSING_REQUESTED` 事件；改为 UNKNOWN → 422 `ACCOUNT_HAS_UNKNOWN_DELIVERY`；对照账户取款 DELIVERED → 200 CLOSED；已 DELIVERED 但注入关联 PENDING 差错（异常遗留状态）→ 422 `ACCOUNT_HAS_PENDING_DISCREPANCY`。②`DEBIT_BLOCK` 与 `BLOCK_ALL` 账户（零余额、取款已 DELIVERED）销户 → 409 `ACCOUNT_STATE_CONFLICT`，状态保持受限、无 `CLOSING_REQUESTED`/`CLOSED` 事件、无指令；先 `RELEASE` 回 ACTIVE 后销户 200 CLOSED。③并发（4 轮）交付确认与销户同时发出：确认恒 200 DELIVERED；销户要么 200 CLOSED，要么 422 `ACCOUNT_HAS_PENDING_WITHDRAWAL`（随后重试销户 200 CLOSED）；最终账户 CLOSED 时不存在未 DELIVERED 的取款、`CLOSED` 事件与交付事件各 1 条。
  - `SessionCloseAndDeliverySerializationTest`（4）：①PENDING 时关班 422 `SESSION_HAS_PENDING_DELIVERY`，无 `till_count`/无差错/无 `TILL_CLOSE` 指令/班次仍 OPEN/`activeSessionId` 不变；交付 DELIVERED 后（含开放班次内重放 `replayed=true`）关班 200 CLOSED、差额 0、`activeSessionId=null`；关班后重放原交付确认 200 `replayed=true`、DELIVERED、原 `confirmationRef`、交付事件仍 1；关班后新请求号确认 409 `DELIVERY_ALREADY_CONFIRMED`（不新增事件）；关班后同班次再存款 422 `SESSION_CLOSED`。②UNKNOWN 确认后可关班（200 CLOSED、差额 0），`till_count` 1、`till_discrepancy(DELIVERY_UNKNOWN,PENDING,slip_no,session_id)` 1、`cash_slip(UNKNOWN,discrepancy_id)` 关联保留、交付事件 1（UNKNOWN）；关班后重放原 UNKNOWN 请求 200 `replayed=true` UNKNOWN、同一 `discrepancyId`、事件仍 1；新请求号 DELIVERED 422 `DELIVERY_UNKNOWN_MANUAL_REVIEW`。③裸 SQL 模拟旧版本“已关班 + PENDING 单据”遗留状态：首次确认 422 `SESSION_CLOSED`，单据仍 PENDING、`delivery_confirmed_ref` 为空、交付事件 0、无 `CASH_DELIVERY_CONFIRM` 指令残留、版本仍 0；测试结束还原班次为 OPEN。④并发（4 轮）交付确认与关班同时发出：确认恒 200 DELIVERED；关班要么 200 CLOSED（差 0），要么 422 `SESSION_HAS_PENDING_DELIVERY`（无 `till_count`、班次仍 OPEN，重试关班 200）；最终班次 CLOSED 且单据 DELIVERED、交付事件 1、不存在“已关班且 PENDING”的单据。
- 原有 43 个 A02/A01 测试全部保留并通过（仅上述测试夹具适配两处 + 夹具还原一处，无断言放宽）。

## 7. 最终独立 SQL 证据（终版全量测试后，运行账号直读测试库）

```text
CURRENT_USER() = bank_ledger_app@127.0.0.1 ; DATABASE() = bank_ledger_test

replay_mismatch = 0            unbalanced = 0          thin_journals = 0
frozen_mismatch = 0            invalid_balance = 0
closed_acct_unfinished_withdrawal = 0   closed_acct_pending_discrepancy = 0   closed_session_pending_slip = 0

CNY DEBIT  total_fen = 3,236,100 (84 条)
CNY CREDIT total_fen = 3,236,100 (84 条)

cash_slip 69 张：RECEIVED 40、PENDING 6、DELIVERED 19、UNKNOWN 4
till_discrepancy：COUNT_DIFF/PENDING 1、DELIVERY_UNKNOWN/PENDING 5
closed_accounts = 9 ; closed_sessions = 10 ; till_session = 33
```

- 说明：PENDING 单据只存在于仍为 OPEN 的班次（被允许）；已关闭班次不存在 PENDING 单据；已销户账户不存在未交付取款或关联待处理差错。
- 运行账号对只追加表 `till_discrepancy` 的 UPDATE 仍被 MySQL 拒绝（未扩权）：`ERROR 1142 (42000) … UPDATE command denied … table 'till_discrepancy'`。
- 夹具还原前后：首次全仓运行后曾查到 `closed_session_pending_slip = 1`（来自测试 ③ 的异常遗留状态夹具），还原夹具并重新初始化全新实例后为 **0**。

## 8. 复现命令与清理

```powershell
Set-Location 'D:\java--files\Bank'
$env:JAVA_HOME = 'D:\soft\openjdk17'
$env:Path = "$env:JAVA_HOME\bin;D:\soft\Maven\apache-maven-3.9.16\bin;$env:Path"

powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action init    # 隔离临时 MySQL 8 + V1..V4
Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-ledger-test-mysql\test-db.env.ps1")
mvn.cmd -B -pl bank-ledger -am verify
mvn.cmd -B clean verify
powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action stop
Remove-Item -Recurse -Force "$env:TEMP\bank-ledger-test-mysql"

# 仅运行 A02-R1 回归
mvn.cmd -B -pl bank-ledger -am test '-Dtest=StrictJsonAmountIntegrationTest,ClosureLocalEvidenceStandInTest,SessionCloseAndDeliverySerializationTest' '-DfailIfNoSpecifiedTests=false'
```

- 本轮日志（仓库外、非交付物）：`D:\DeepSeekWork\bank-a02r1-logs\a02r1-repro.log`、`compile-a02r1.log`、`ledger-verify-1.log`、`ledger-verify-2.log`、`full-verify-a02r1.log`、`full-verify-a02r1-final.log`。
- 清理：临时 MySQL 实例已 `-Action stop` 停止并删除 `%TEMP%\bank-ledger-test-mysql`（含独立 datadir、归属标记与随机口令文件）；13306 无监听、临时 mysqld 进程 0、`java.exe` 进程 0；现有 3306 MySQL 服务 PID 6868/8212、Running，全程未连接未改动；未读取/改动任何用户凭证、系统环境变量、`settings.xml` 或全局 MySQL 配置。
- `git status --short --untracked-files=all`：本报告写入前 171 条未跟踪记录（写入后 172 条），其中 `target/` 条目 0；`git ls-files` 0、提交 0、远端 0。

## 9. 局限与未验证项

1. **金额严格绑定范围**：`StrictFenDeserializer` 只作用于四个分金额字段（现金存入/支取的 `amountFen`、人工冻结的 `amountFen`、关班盘点的 `countedFen`）；其他字符串/日期/枚举字段仍使用 Jackson 默认绑定（例如数字到字符串的默认强转未收紧），不属于本轮缺陷范围。金额解析失败的 400 响应 `code=INVALID_REQUEST`、`bizNo=null`（在进入 Controller 前拒绝），未带业务号；纠正后以原业务号提交正常。
2. **`till_discrepancy` 无行锁**：因保持只追加表仅 `SELECT, INSERT` 权限，销户中的关联差错核对通过“已锁定该账户全部 `cash_slip` 行 + 普通 SELECT”保证一致（`DELIVERY_UNKNOWN` 差错只在交付确认锁住对应 `cash_slip` 后插入）。若未来出现不经 `cash_slip` 锁直接写 `till_discrepancy` 的新路径，需重新评估该并发假设或通过版本化迁移另行设计。
3. **销户与交付确认的并发语义**：销户先锁定账户再锁单据，交付确认锁 `till → session → slip` 而不申请账户锁；并发测试（4 轮×2 场景）未出现死锁，但本轮未做更大规模/多账户交叉压力测试（A03 范围）。销户遇到 PENDING 取款时返回 422 并回滚（账户保持 ACTIVE），客户端需在交付完成后再申请销户（新申请号）。
4. **关班规则**：仅 `PENDING` 阻断关班；`UNKNOWN` 视为已移交人工（差错/交付事件保留追溯）允许关班，这是本项目约定；若业务要求 UNKNOWN 必须人工清零后才允许关班，需要新任务明确后调整。
5. **依赖检查仍为测试替身**：`payment-in-flight`/`clearing-exceptions` 生产上下文无实现（`UNAVAILABLE` → 保持 `CLOSING`，不默认放行）；本地证据核对不能替代后续真实支付/差错/结算占用接口（A07/A10）。无真实鉴权（A04）不变。
6. **环境**：仅 Windows 11 + JDK 17.0.2 + Maven 3.9.16 + 隔离 MySQL 8.4.11 实测；MySQL 8.0、Linux/macOS 未验证；本轮未单独 `java -jar` 启动打包产物复测（严格 JSON 绑定通过嵌入服务器真实 HTTP 验证，与 jar 运行同一 MVC/Jackson 配置）。
7. 未改动迁移与授权脚本：本轮无新迁移；`test-mysql.ps1` 仍按版本应用 V1–V4；未触碰 3306 实例、现有库与全局配置。

## 10. 停止点

A02-R1 三项缺陷已修复并完成模块与全仓回归，**等待 Codex 复验**；未进入 A03，未提交 git，未推送，未改动用户及其他人变更、设计文档、根工程与历史迁移。
