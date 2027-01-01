# bank-ledger

账务服务的独立 Spring Boot 应用（Spring MVC + MyBatis 3.0.5 + MySQL 8），A01 交付**账务内核与开户**：客户、零余额开户、查户/查余额、科目、内部复式记账、幂等指令、基础审计与版本化迁移。不包含柜面现金、冻结、转账、销户、冲正、支付、对账或鉴权（后续任务）。

- 启动入口：`com.example.bank.ledger.LedgerApplication`
- 应用名：`bank-ledger`
- 默认监听：`127.0.0.1:18082`，可用环境变量 `BANK_LEDGER_PORT` 覆盖端口
- 健康检查：`GET http://127.0.0.1:18082/actuator/health`（只暴露 health；数据库不可用时状态不为 UP）

## 数据库与配置

迁移与测试库初始化见 [sql/mysql/ledger/README.md](../sql/mysql/ledger/README.md)。应用不保存任何口令，连接信息来自环境变量：

| 环境变量 | 说明 | 默认 |
| --- | --- | --- |
| `BANK_LEDGER_DB_URL` | JDBC URL（运行时账号） | `jdbc:mysql://127.0.0.1:3306/bank_ledger?...` |
| `BANK_LEDGER_DB_USER` | 最小权限运行时账号 | `bank_ledger_app` |
| `BANK_LEDGER_DB_PASSWORD` | 运行时账号口令 | 空 |

## A01 HTTP 接口（前缀 /v1）

| 方法与路径 | 请求体 | 说明 |
| --- | --- | --- |
| `POST /v1/customers` | `customerType`（PERSONAL/CORPORATE）、`credentialRef`（**明确的模拟引用**：`SIM-` + 4-60 位含字母的字母/数字/`._-`，拒绝裸数字与证件号形态，不落库不回显）、`requestNo` | 客户建档；同一 `requestNo` 同内容重放返回原客户（`replayed=true`），不同内容 409 `IDEMPOTENCY_CONFLICT` 并写审计；同类型同证件不同 `requestNo` 复用已有客户 |
| `GET /v1/customers/{customerId}` | — | 查询客户；不存在 404 `CUSTOMER_NOT_FOUND` |
| `POST /v1/accounts` | `customerId`、`productCode`（仅 `DEMAND_CNY`）、`currency`（仅 `CNY`）、`requestNo` | 零余额开户；个人 → 科目 `2001`，企业 → `2002`；幂等规则同上；写开户事件与审计；响应 `accountNo` 为**掩码** |
| `GET /v1/accounts/{accountId}` | — | 查户（账户当前态、余额、版本）；`accountNo` 为掩码 |
| `GET /v1/accounts/{accountId}/balance` | — | 查余额：`bookFen`、`frozenFen`、`availableFen`（= 账面 − 冻结）、带时区的 `queriedAt` |

请求头：`X-Client-Id`（缺省 `default-client`，参与幂等键；A04 接入鉴权后由身份替代）、`X-Trace-Id`（缺省自动生成）。

账号展示：开户、重放、查户（含查余额与后续按 `accountId` 的操作）中 `accountNo` **一律为掩码**（保留前 2 位与后 4 位，其余为 `*`，A01 的 18 位合成账号形如 `62************1234`）；完整合成账号只保存在 `account` 表内部，对外用 `accountId` 关联，任何 HTTP 响应都不包含完整账号。掩码实现见 `com.example.bank.ledger.support.AccountNumbers`。

错误响应统一为 `{code, message, traceId, bizNo, retryable}`：400 `INVALID_REQUEST` / `AMOUNT_OUT_OF_RANGE`，404 `CUSTOMER_NOT_FOUND` / `ACCOUNT_NOT_FOUND`，409 `IDEMPOTENCY_CONFLICT`，422 `JOURNAL_UNBALANCED` / `INSUFFICIENT_FUNDS` / `ACCOUNT_NOT_ACTIVE` / `CUSTOMER_NOT_ACTIVE` / `SUBJECT_NOT_AVAILABLE` / `BALANCE_OUT_OF_RANGE`。

**没有任何任意记账、调账、改余额或录入凭证的 HTTP 接口**（`POST /v1/journals`、`/v1/postings`、`/v1/accounts/{id}/entries`、`/v1/accounts/{id}/postings` 均不存在；`PUT /v1/accounts/{id}` 返回 405）。

## 内部记账能力（仅服务内调用，不经 HTTP 暴露）

- `com.example.bank.ledger.posting.InternalPostingService#postInternal(InternalPostingCommand)`：一次本地事务内完成幂等占位 → 按 `account_id` 升序锁定账户 → 校验状态/币种/余额 → 更新余额与版本 → 写 `journal`、`journal_entry` → 回填幂等结果 → 写审计；任一步失败全部回滚。分录至少 2 条、金额恒正、单条上限 `AmountLimits.MAX_AMOUNT_FEN`、借贷按币种合计相等（`Math.addExact` 防溢出）。**输入快照**：`InternalPostingCommand` 构造时对 `lines` 做防御性复制为不可变视图，服务入口再取一次不可变快照；校验、指纹、锁、余额、凭证、审计与重试只用这一份，调用方之后修改自己持有的原 `List`（包括在后续 `iterator()` 调用时替换元素）不会影响结果；`command == null`、`lines == null`、含 `null` 分录均按 400 `INVALID_REQUEST` 业务拒绝。
- `AccountService#openInternalAccount(OpenInternalAccountCommand)`：开立银行内部科目账户（如 `1002` 清算资金），仅服务内调用。
- 记账幂等键：`clientId + INTERNAL_POST + bizNo`，指纹覆盖 `bizDate`、`journalType` 与排序后的全部分录；同内容重放返回原凭证，不同内容 409 并写 `audit_log`。

## A02 柜面与账户生命周期（新增）

新增迁移 `V3__till_and_cash.sql`（钱箱/班次/现金单据/交付事件/盘点/待处理差错）与 `V4__holds.sql`（人工冻结/冻结事件），未改动 V1/V2。新增 HTTP 接口（前缀 `/v1`）：

| 方法与路径 | 请求体/参数 | 说明 |
| --- | --- | --- |
| `POST /v1/tills` | `tellerId`（合成 `TELLER-…`）、`currency`（仅 CNY）、`requestNo` | 开立零余额钱箱及其 `1001` 库存现金明细科目账户；响应 `cashAccountNo` 为掩码 |
| `GET /v1/tills/{tillId}` | — | 钱箱当前态：现金科目账面/冻结/可用、活动班次 |
| `POST /v1/tills/{tillId}/sessions` | `tellerId`、`bizDate`、`requestNo` | 开班；核对钱箱归属柜员（不匹配 403 `TELLER_MISMATCH`）；同一钱箱仅允许一个 OPEN 班次（409 `SESSION_ALREADY_OPEN`） |
| `POST /v1/tills/{tillId}/closures` | `sessionId`、`countedFen`、`requestNo` | 关班盘点：实盘 − 账面生成 `till_count`；差额 ≠ 0 生成 `till_discrepancy`（`COUNT_DIFF`，PENDING）；禁止改余额；重放返回同结果。**A02-R1**：存在未完成交付的 `PENDING` 支取单据时 422 `SESSION_HAS_PENDING_DELIVERY` 阻断关班（无副作用）；`UNKNOWN` 已移交人工并保留待处理差错追溯，不阻断关班；锁序 `till → session → slip → account` |
| `POST /v1/cash-deposits` | `slipNo`、`accountId`、`amountFen`、`sessionId`、`authorizationRef`（`AUTH-…`） | 现金存入：借 `1001` 钱箱现金 / 贷客户存款；`deliveryState=RECEIVED`；止付账户允许存入 |
| `POST /v1/cash-withdrawals` | 同上 | 现金支取：借客户存款 / 贷 `1001` 钱箱现金；校验可用余额（不得侵占冻结）与钱箱现金；`deliveryState=PENDING` |
| `POST /v1/cash-withdrawals/{slipNo}/delivery` | `requestNo`、`outcome`（`DELIVERED`/`UNKNOWN`）、`confirmationRef`（`CONF-…`） | 交付确认：`DELIVERED→DELIVERED`；`UNKNOWN→UNKNOWN` 并创建 `DELIVERY_UNKNOWN` 待处理记录；已 `UNKNOWN` 禁止自动再次交付（422 `DELIVERY_UNKNOWN_MANUAL_REVIEW`）；重复确认 409 `DELIVERY_ALREADY_CONFIRMED`；**A02-R1**：首次确认要求班次 `OPEN`（已关班后首次确认 422 `SESSION_CLOSED`，零副作用），已完成确认的原请求号在关班后仍可幂等重放（`replayed=true` 返回原结果）；锁序 `till → session → slip` 与关班串行 |
| `GET /v1/cash-withdrawals/{slipNo}` | — | 支取单据与交付状态（含 `deliveryExplanation`、`manualReviewRequired`、`discrepancyId`） |
| `POST /v1/holds` | `holdNo`、`accountId`、`amountFen`、`currency`、`reason`、`approvalRef`（`APR-…`） | 人工冻结：仅 ACTIVE 客户存款账户；冻结后 `frozen_fen` 增加、账面不变；超额 422 `HOLD_EXCEEDS_BOOK` |
| `POST /v1/holds/{holdNo}/releases` | `requestNo`、`reason`、`approvalRef` | 解冻：归还可用额度；重复解冻 409 `HOLD_ALREADY_RELEASED` |
| `GET /v1/holds/{holdNo}` | — | 冻结状态 |
| `POST /v1/accounts/{id}/restrictions` | `requestNo`、`action`（`DEBIT_BLOCK`/`BLOCK_ALL`/`RELEASE`）、`reason`、`approvalNo` | 个人/企业客户账户止付、全部限制、解除；写 `account_event`；非法迁移 409 `ACCOUNT_STATE_CONFLICT` |
| `POST /v1/accounts/{id}/closures` | `requestNo`、`approvalNo` | 销户：非零余额 422 `ACCOUNT_NOT_EMPTY`、有冻结 422 `ACCOUNT_HAS_FROZEN`；**A02-R1**：仅 `ACTIVE` 账户可申请（`DEBIT_BLOCKED`/`BLOCKED` 返回 409 `ACCOUNT_STATE_CONFLICT`，须先 `RELEASE`）；申请与最终完成事务均在账户锁内锁定该账户全部 `cash_slip` 并核对本地证据——`PENDING` 取款 422 `ACCOUNT_HAS_PENDING_WITHDRAWAL`、`UNKNOWN` 交付 422 `ACCOUNT_HAS_UNKNOWN_DELIVERY`、关联 `PENDING` 待处理差错 422 `ACCOUNT_HAS_PENDING_DISCREPANCY`（外部依赖 CLEAR 不能替代本地核对）；先置 `CLOSING` 关闭新业务入口，再执行在途依赖检查；全部 CLEAR 且本地证据满足才 `CLOSED`（200），否则保持 `CLOSING` 返回 **202**（`PENDING_DEPENDENCIES`/`PENDING_VERIFICATION`） |
| `GET /v1/accounts/{id}/entries` | `fromDate`、`toDate`、`cursor`、`limit`（1..200，缺省 50） | 账户流水分页（按 `biz_date, journal_no, line_no` 升序、不透明游标）；含 `effectFen`（对账面余额的有符号影响）、摘要、凭证号 |
| `GET /v1/transactions/{bizNo}` | 可选 `type` | 交易查单：现金单据解释交付状态/人工处理；其他业务按凭证查询；不存在 404 `TRANSACTION_NOT_FOUND` |

- **仍然没有任何任意记账/调账/改余额/录入凭证的 HTTP 接口**；记账只能经 `InternalPostingService`（现金存取在其上复用，同一本地事务提交余额/冻结、凭证、分录、幂等指令、柜面单据与审计）。
- **A02-R1 · JSON 分金额严格整数**：`amountFen`（现金存入/支取/人工冻结）与 `countedFen`（关班盘点）只接受 JSON 整数字面量并校验 long 范围（`StrictFenDeserializer`）：`10.9`、`10.0`、`1e2`、`"10"`、`true`、`null`、数组/对象、超出 long 的大整数一律 400 `INVALID_REQUEST`（`countedFen<0` 或超过业务上限为 400 `INVALID_REQUEST`/`AMOUNT_OUT_OF_RANGE`），在产生任何业务副作用之前拒绝，绝不截断；同一对象内同名字段重复出现由 `JacksonStrictConfiguration` 开启的 `STRICT_DUPLICATE_DETECTION` 拒绝为 400。纠正后同一业务号可正常提交。
- **A02-R1 · 交付与关班互斥**：关班与交付确认统一按 `till → session → slip`（关班随后再锁 `account`）加锁串行；`PENDING` 未交付阻断关班；`UNKNOWN` 已转人工（`till_discrepancy` PENDING + `cash_delivery_event`）保留追溯并可关班；已关班后新请求号不能首次确认交付（422 `SESSION_CLOSED`），原确认请求号重放返回原结果。
- **记账内核 A02 增强**：扣账显式校验 `newBook >= frozen_fen`（可用余额 = 账面 − 冻结，不依赖数据库 CHECK 兜底）；只有 `ledger_command` 主键冲突才走幂等重放/冲突判定，其他完整性错误返回 422 `LEDGER_INTEGRITY_VIOLATION` 且不重试；止付（`DEBIT_BLOCKED`）账户只允许不减少余额的记账（如现金存入）。
- **销户在途依赖**：`com.example.bank.ledger.closure.ClosureDependencyChecker` 是留给支付/差错的检查端口；必需依赖为 `payment-in-flight` 与 `clearing-exceptions`。生产上下文未配置任何检查器时返回 `UNAVAILABLE`，账户保持 `CLOSING`，**不默认放行**；测试用隔离替身（`ClosureStandInConfig`，仅测试类路径）演示 CLEAR/PENDING/UNAVAILABLE。
- **本地合成身份与授权（限制说明）**：A02 尚未接入 IAM/鉴权（A04）。`tellerId`、`approvalNo/approvalRef`、`authorizationRef`、`confirmationRef` 仅为格式校验的合成引用（`TELLER-`/`APR-`/`AUTH-`/`CONF-`）；柜员权限仅核对“班次柜员 == 钱箱归属柜员”，不校验调用方真实身份或角色；`X-Client-Id` 仍可被调用方自报。不得把本轮视为已具备真实鉴权或权限隔离。
- **校验错误码（新增）**：403 `TELLER_MISMATCH`；404 `TILL_NOT_FOUND`/`SESSION_NOT_FOUND`/`SLIP_NOT_FOUND`/`HOLD_NOT_FOUND`/`TRANSACTION_NOT_FOUND`；409 `SESSION_ALREADY_OPEN`/`SESSION_ALREADY_CLOSED`/`HOLD_ALREADY_RELEASED`/`HOLD_NOT_ACTIVE`/`DELIVERY_ALREADY_CONFIRMED`/`ACCOUNT_STATE_CONFLICT`/`ACCOUNT_ALREADY_CLOSED`；422 `TILL_NOT_ACTIVE`/`SESSION_CLOSED`/`SESSION_TILL_MISMATCH`/`SESSION_HAS_PENDING_DELIVERY`/`ACCOUNT_RESTRICTED`/`ACCOUNT_BLOCKED`/`ACCOUNT_CLOSING`/`ACCOUNT_CLOSED`/`ACCOUNT_NOT_ALLOWED`/`ACCOUNT_NOT_EMPTY`/`ACCOUNT_HAS_FROZEN`/`ACCOUNT_HAS_PENDING_WITHDRAWAL`/`ACCOUNT_HAS_UNKNOWN_DELIVERY`/`ACCOUNT_HAS_PENDING_DISCREPANCY`/`HOLD_NOT_ALLOWED`/`HOLD_EXCEEDS_BOOK`/`DELIVERY_NOT_ALLOWED`/`DELIVERY_UNKNOWN_MANUAL_REVIEW`/`LEDGER_INTEGRITY_VIOLATION`。

## 构建与测试

```powershell
# JDK 17
$env:JAVA_HOME = 'D:\soft\openjdk17'
$env:Path = "$env:JAVA_HOME\bin;D:\soft\Maven\apache-maven-3.9.16\bin;$env:Path"

# 1) 启动隔离临时 MySQL 8 测试库（127.0.0.1:13306，独立 datadir，随机口令写在仓库外）
powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action init

# 2) 加载测试连接环境变量（执行策略禁止点源脚本时用 Invoke-Expression 等价加载，不改系统策略）
Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-ledger-test-mysql\test-db.env.ps1")

# 3) 单模块 verify / 全仓回归
mvn.cmd -B -pl bank-ledger -am verify
mvn.cmd -B clean verify

# 4) 停止临时实例
powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action stop
```

测试（54 个，全部依赖真实 MySQL 8，不使用 H2）：`LedgerApplicationTests`（健康 2）、`AccountOpeningIntegrationTest`（真实 HTTP 开户/查户/幂等/并发 7，账号断言为掩码）、`InternalPostingServiceTest`（复式记账/金额边界/余额不足/幂等冲突/并发同号 5）、`PostingRollbackTest`（中途失败全量回滚 2）、`LedgerReplayAndPermissionTest`（科目种子、独立重放、历史表 UPDATE/DELETE 被 MySQL 拒绝 3）、`PostingInputSnapshotTest`（A01-R1 输入快照 3）、`CustomerReferenceAndAccountMaskingTest`（A01-R1 引用/掩码 2）、**A02 新增**：`PostingAvailableBalanceTest`（扣账不得侵占冻结 1）、`PostingIntegrityClassificationTest`（完整性错误不误判幂等 1）、`TellerCashIntegrationTest`（钱箱/班次/现金存取/交付不明/盘点差异/反例/并发单据与交付 7）、`AccountLifecycleIntegrationTest`（人工冻结解冻/冻结超额/并发冻结/限制/销户守卫/无检查器 fail closed/流水与查单 5）、`AccountClosureStandInTest`（隔离替身演示 PENDING/UNAVAILABLE/CLEAR 与并发销户 2）、`HoldConcurrencyTest`（并发解冻仅一次成功 1）、`A02AppendOnlyAndConsistencyTest`（A02 追加表权限 + 独立 SQL 重放/冻结一致性 2）、**A02-R1 新增**：`StrictJsonAmountIntegrationTest`（存/取/冻结/盘点小数、错误类型、越界、重复字段 400 且零副作用，原业务号纠正后成功 4）、`ClosureLocalEvidenceStandInTest`（外部 CLEAR 下 PENDING/UNKNOWN/待处理差错/受限账户阻断销户、仅 DELIVERED 可完成、并发交付与销户不变量 3）、`SessionCloseAndDeliverySerializationTest`（PENDING 阻断关班、UNKNOWN 可关班保留人工证据、已关班拒绝首次确认且幂等重放可用、并发确认与关班串行 4）。
