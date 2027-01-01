# A06-R1 付款状态冲突修复报告

- 任务：仅修复 [A06 首轮验收](../agents/A06-review.md) 的 **P0 已付款/状态不明批次仍生成待付款任务**。
- 状态：**待 Codex 独立复验**；未进入 A07。
- 边界：仅修改 `bank-payment` 实现/测试/E2E 与本报告。未改 contracts、gateway、IAM、ledger、根 POM、历史迁移、`docs/agents/**`、A06 原报告/验收记录；未提交、未推送。
- 结果：修复前单测 4 项、真实 MySQL 4 项红灯；修复后全仓 `clean verify` **160/160**（原 138 项全部保留，新增 22 项）、真实 Broker IT **2/2**、真实网关 E2E **64/64**、A05 回归 **32/32**。

## 1. 根因与复现

### 1.1 根因

`UpstreamPayrollAdapter.parse` 原先把顶层 `paymentStatus` 只当作明细缺省值：

- `topPayment` 来自显式字段或默认 `UNPAID`；
- 每笔 `state = optionalText(item, "paymentStatus", topPayment)`；明细显式 `UNPAID` 会覆盖/遮蔽顶层 `PAID` 或 `UNKNOWN`；
- `anyPaid/anyUnknown` 初值均为 `false`，只按明细的 `state` 更新；
- `aggregateState` 可由 `topPayment` 回填，但 `classification` 只依赖 `anyPaid/anyUnknown`，因此可产生 `aggregateState=PAID|UNKNOWN` 而 `classification=PAYABLE`。

`PayrollService.accept` 的校验顺序本身正确：解析后先按 `classification` 拒绝，再查账户/数据库/ledger，最后才调用 `transport.sendInTransaction`。P0 是适配器分类错误使服务放行；服务无需重排业务路径。

### 1.2 修复前红灯

先只新增测试，不修改实现：

```powershell
mvn.cmd -B -pl bank-payment -am test -Dtest=A06UpstreamPayrollAdapterTest -Dsurefire.failIfNoSpecifiedTests=false
# 退出码 1；Tests run: 35, Failures: 4
```

实际失败（`D:\DeepSeekWork\bank-a06-r1-adapter-red.log`）：

- `top=UNKNOWN,item=UNPAID classification expected PAYMENT_STATUS_UNCONFIRMED but was PAYABLE`
- `top=PAID,item=UNPAID classification expected ALREADY_PAID but was PAYABLE`
- `top=PAID,item=UNKNOWN aggregate state expected PAID but was UNKNOWN`
- 混合状态用例 `expected PAID but was UNKNOWN`

真实独立 MySQL 红灯（`bank-payment-r1-mysql`, 13307）：

```powershell
Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-payment-r1-mysql\test-db.env.ps1")
mvn.cmd -B -pl bank-payment -am test -Dtest=A06PayrollAcceptanceIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false
# 退出码 1；Tests run: 14, Failures: 4
```

实际失败（`D:\DeepSeekWork\bank-a06-r1-integration-red.log`）：

- 顶层 `PAID` + 明细显式 `UNPAID`：`Expected PaymentException but nothing was thrown`；
- 顶层 `UNKNOWN` + 明细显式 `UNPAID`：同样未拒绝；
- 顶层/明细混合状态优先级用例：`expected UPSTREAM_ALREADY_PAID but was UPSTREAM_PAYMENT_STATUS_UNCONFIRMED`；
- 两个“拒绝后同号纠正”用例均因第一步未拒绝而失败。

复用了 `A06PayrollAcceptanceIntegrationTest.body`：`bodyWithTopStatus` 在同一个 builder 产出的 JSON 顶层注入状态；`body` 支持每笔显式状态及 `OMIT`（省略明细字段）。三组核心输入与独立验收一致，每笔 133 分、明细显式 `UNPAID`，不同批次/明细号。

## 2. 修复内容

`bank-payment/.../UpstreamPayrollAdapter.java`：

1. 顶层显式付款状态作为指令级事实参与聚合：`anyPaid` 初值包含 `topPayment==PAID`，`anyUnknown` 初值包含 `topPayment==UNKNOWN`。
2. 明细显式状态仍按原规则；明细省略时继承顶层，顶层省略默认 `UNPAID`，保留文档缺省模拟请求兼容性。
3. 有效状态中任一 `PAID` → `aggregateState=PAID`、`classification=ALREADY_PAID`；任一 `UNKNOWN` 且无 `PAID` → `UNKNOWN/PAYMENT_STATUS_UNCONFIRMED`；全部有效状态为 `UNPAID` 才可能 `UNPAID/PAYABLE`。
4. `classification` 直接从同一个 `aggregateState` 派生；未批准仍优先为 `NOT_APPROVED`，但不会成为 `PAYABLE`。`PAID` 优先于 `UNKNOWN`。
5. `PayrollService.accept` 在分类为 `ALREADY_PAID/PAYMENT_STATUS_UNCONFIRMED` 时立即抛 409；此分支在账户查询、数据库查询和 `transport.sendInTransaction` 之前。

`bank-payment/.../RocketMqPayrollTransport.java`：

- 仅在真正进入半消息发送前增加脱敏证据日志 `PAYROLL_HALF_SEND clientBatchNo=... businessKey=... traceId=...`；不含收款引用/金额/令牌。用于真实 HTTP 场景核对拒绝为 0 次、合法纠正为 1 次发送；未改变发送/事务逻辑。

未新增或修改迁移；持久化结构、唯一约束和消息协议保持 A06 原样。

## 3. 回归矩阵与结果

### 3.1 适配器单测（`A06UpstreamPayrollAdapterTest`，35 项）

- 新增 4×4 状态矩阵（顶层/明细分别为省略、`UNPAID`、`PAID`、`UNKNOWN`；17 个参数化/用例计入测试数）：顶层/明细显式与继承、默认省略、所有组合均断言 `paymentStatus` 与 `classification` 一致。
- 新增多笔混合：顶层 `PAID` + 明细 `UNKNOWN/UNPAID`；顶层 `UNKNOWN` + 明细 `PAID`；顶层 `UNPAID` + 明细 `UNKNOWN/PAID`；顶层 `UNPAID` + 明细 `UNKNOWN/UNPAID`；全 `UNPAID` 对照。
- 原金额严格类型/重复字段/边界/文档缺省示例测试全部保留；文档缺省示例增加 `aggregateState=UNPAID` 断言。

修复后：`Tests run: 35, Failures: 0, Errors: 0, Skipped: 0`。

### 3.2 独立 MySQL 集成测试（`A06PayrollAcceptanceIntegrationTest`，14 项）

新增 5 项，复用真实 Spring/JDBC/FakeTransport 与真实 MySQL：

- 顶层 `PAID` + 明细 `UNPAID`、顶层 `UNKNOWN` + 明细 `UNPAID`、顶层 `UNPAID` + 明细 `PAID/UNKNOWN`：分别 409 正确码；`FakeTransport.sent` 0；按 `T-ENT-A#clientBatchNo` 查询 `payroll_batch`、`payroll_item`、`payroll_tx_decision`、`payroll_payment_task`、`payroll_inbox`（另含 `payroll_tx_check_log`）均为 0。
- 多笔混合及明细省略继承：任一非 `UNPAID` 整批拒绝；`PAID+UNKNOWN` 聚合/分类为 paid；只有 `UNKNOWN` 为 unconfirmed；全部 `UNPAID` 才可受理。
- 顶层 `PAID` 拒绝后，用同一 `clientBatchNo/clientItemNo` 改为顶层/明细 `UNPAID`：202 ACCEPTED、仅 1 次 transport 发送；重试 `replayed=true` 不增发送；分发两次仍 1 批/1 明细/1 任务/1 inbox/1 COMMIT、0 ROLLBACK。
- 顶层 `UNKNOWN` 拒绝后，用相同业务号改为文档缺省（顶层与明细均省略）：202 受理、重试与重复消费仍仅一套任务。
- 合法对照：顶层 `UNPAID`+明细 `UNPAID`、顶层 `UNPAID`+明细省略、顶层/明细均省略；三者均受理，重试不增半消息，各重复分发两次仍恰好 3 批/3 任务/3 inbox。

原跨批防重、同号异内容、数据库唯一约束、并发同内容/异内容、分页脱敏、跨租户、恢复扫描、中断续跑测试全部保留通过。修复后该类 `14/14`。

### 3.3 真实网关 HTTP / 真实 RocketMQ E2E（run `97aba331c1`）

最终脚本 `a06-e2e.ps1` 走真实 Gateway → IAM introspection → Payment → MySQL／RocketMQ。R1 新增 14 项检查，合计 **passes=64 failures=0**，退出码 0。

| HTTP 场景（每笔 133 分） | 实际 HTTP/业务码 | 按业务键 DB 行数（batch,item,decision,task,inbox,check） | `PAYROLL_HALF_SEND` 次数 |
| --- | --- | --- | ---: |
| 顶层 PAID + 明细显式 UNPAID | 409 `UPSTREAM_ALREADY_PAID` | 0,0,0,0,0,0 | 0 |
| 顶层 UNKNOWN + 明细显式 UNPAID | 409 `UPSTREAM_PAYMENT_STATUS_UNCONFIRMED` | 0,0,0,0,0,0 | 0 |
| 顶层 UNPAID + 明细 PAID | 409 `UPSTREAM_ALREADY_PAID` | 0,0,0,0,0,0 | 0 |
| 顶层 UNPAID + 明细 UNKNOWN | 409 `UPSTREAM_PAYMENT_STATUS_UNCONFIRMED` | 0,0,0,0,0,0 | 0 |
| 顶层省略 + 混合 UNPAID/PAID | 409 `UPSTREAM_ALREADY_PAID` | 0,0,0,0,0,0 | 0 |
| 顶层 UNPAID + 混合 UNKNOWN/PAID | 409 `UPSTREAM_ALREADY_PAID`（paid 优先） | 0,0,0,0,0,0 | 0 |
| 顶层 UNPAID + 混合 UNKNOWN/UNPAID | 409 `UPSTREAM_PAYMENT_STATUS_UNCONFIRMED` | 0,0,0,0,0,0 | 0 |
| 顶层 PAID + 明细 UNKNOWN | 409 `UPSTREAM_ALREADY_PAID` | 0,0,0,0,0,0 | 0 |
| 顶层 UNKNOWN + 明细 PAID | 409 `UPSTREAM_ALREADY_PAID` | 0,0,0,0,0,0 | 0 |
| 顶层 PAID + 明细省略（继承） | 409 `UPSTREAM_ALREADY_PAID` | 0,0,0,0,0,0 | 0 |
| 顶层 UNKNOWN + 明细省略（继承） | 409 `UPSTREAM_PAYMENT_STATUS_UNCONFIRMED` | 0,0,0,0,0,0 | 0 |
| 顶层/明细 PAID 冲突纠正为全 UNPAID，复用原批次号/明细号 | 202 ACCEPTED，随后重试 202 `replayed=true` | 1,1,1,1,1,0 | 1（仅纠正后首次） |
| 顶层 UNKNOWN 冲突纠正为文档缺省（两处省略），复用原批次号/明细号 | 202 ACCEPTED，随后重试 202 `replayed=true` | 1,1,1,1,1,0 | 1（仅纠正后首次） |
| 顶层 UNPAID + 明细 UNPAID 合法对照 | 202 ACCEPTED，随后重试 202 `replayed=true` | 1,1,1,1,1,0 | 1 |

纠正/合法对照均在分发完成后（任务 1、inbox 1）再次以新 `Idempotency-Key` 重试；响应 `replayed=true`、半消息发送日志仍只有 1 次。拒绝请求在真实 gateway 响应 409，发送侧日志精确按 `clientBatchNo=` 匹配为 0；不存在半消息/事务决议/inbox。

原 A06 E2E 检查全部保留并通过：上游明细 PAID、未批准、金额/重复字段、同号异内容、同明细换批次、跨租户、伪造身份头、并发 5 同内容全 202 且 1 批、3 异内容 1 成功 + 2 回滚且赢家仅 2 任务、真实 Broker 回查/主库停机恢复、进程 kill/restart、扫描补投、重复消费、Redis 故障恢复。

脱敏证据文件：

- `D:\DeepSeekWork\bank-a06-logs\97aba331c1\r1-redacted-evidence.log`：上述 14 项 HTTP 结果、3 条合法发送日志及回查/恢复摘要。
- `D:\DeepSeekWork\bank-a06-logs\97aba331c1\broker-transactioncheck-redacted.log`：真实 Broker `fromTransactionCheck=true` 摘录 13 行。
- 根日志：`D:\DeepSeekWork\bank-a06-r1-e2e-final.log`。

## 4. 最终验证、命令、退出码与计数

环境（实际）：JDK **17.0.2**（`D:\soft\openjdk17`）、Maven **3.9.16**（`D:\soft\Maven\apache-maven-3.9.16`）、Spring Boot **3.5.16**、MySQL **8.4.11**（`D:\mysql\bin\mysqld.exe`）、Redis **5.0.14.1**、RocketMQ **5.3.2**。

实际依赖位置/来源：

- RocketMQ 测试期间解压到 `D:\DeepSeekWork\bank-a06-tools\rocketmq-5.3.2\rocketmq-all-5.3.2-bin-release`；压缩包来自 `https://mirrors.aliyun.com/apache/rocketmq/5.3.2/rocketmq-all-5.3.2-bin-release.zip`（本次下载 90,960,302 字节）；运行时 jar 为 `rocketmq-broker/namesrv/common/client 5.3.2`。client Maven 坐标仍为 `org.apache.rocketmq:rocketmq-client:5.3.2`，本地仓库 `%USERPROFILE%\.m2\repository\org\apache\rocketmq\...`。
- Redis 测试期间复制到 `D:\DeepSeekWork\bank-a06-tools\redis-5.0.14.1`（只读复制本机既有 `bank-codex-redis-757oyg9qki\bin\redis-server.exe/redis-cli.exe`，未改原目录）。
- 以上工具目录均在测试后清理；复跑 E2E 按 [e2e/README](../../bank-payment/src/test/resources/e2e/README.md) 重新准备 `ToolsDir`。临时数据库由 `sql/mysql/payment/test-mysql.ps1` 和 ledger 脚本分别创建，marker 核对后删除。

```powershell
$env:JAVA_HOME='D:\soft\openjdk17'; $env:Path="$env:JAVA_HOME\bin;D:\soft\Maven\apache-maven-3.9.16\bin;$env:Path"

# 隔离 payment/ledger DB（R1 本次使用独立 BaseDir，避免旧目录；先 init）
powershell -NoProfile -ExecutionPolicy Bypass -File sql\mysql\payment\test-mysql.ps1 -Action init -Port 13307 -BaseDir "$env:TEMP\bank-payment-r1-mysql" -Schema bank_payment_test
powershell -NoProfile -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action init -Port 13306 -BaseDir "$env:TEMP\bank-a06-r1-ledger-mysql" -Schema bank_ledger_test
Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-payment-r1-mysql\test-db.env.ps1")
Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-a06-r1-ledger-mysql\test-db.env.ps1")

mvn.cmd -B -pl bank-payment -am verify
mvn.cmd -B clean verify

# 真实 Broker 19876/10911 上显式运行、不匹配默认 surefire 的 IT
$env:BANK_ROCKETMQ_NAMESRV='127.0.0.1:19876'
mvn.cmd -B -pl bank-payment -am test -Dtest=A06RealBrokerIT -Dsurefire.failIfNoSpecifiedTests=false

powershell -NoProfile -ExecutionPolicy Bypass -File bank-payment\src\test\resources\e2e\a06-e2e.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File bank-crypto\src\test\resources\e2e\a05-e2e.ps1
```

| 检查 | 退出码/结果 |
| --- | --- |
| R1 适配器红灯（修复前） | **1**；35 项中 4 失败（`bank-a06-r1-adapter-red.log`） |
| R1 MySQL 红灯（修复前） | **1**；14 项中 4 失败，冲突未被拒绝（`bank-a06-r1-integration-red.log`） |
| R1 适配器+MySQL 定向修复后 | **0**；adapter 35 + integration 14 = 49/49（`bank-a06-r1-unit-mysql-green.log`） |
| `bank-payment -am verify` 最终 | **0**；contracts 8、crypto 11、payment 57，合计 **76/76**，0 失败/错误/跳过（`bank-a06-r1-module-verify.log`） |
| 全仓 `mvn -B clean verify` 最终 | **0**；9 reactor SUCCESS；**160/160**：contracts 8、crypto 11、gateway 3、iam 2、ledger 74、payment 57、channel-mock 3、clearing 2；0 失败/错误/跳过（`bank-a06-r1-full-verify.log`） |
| 真实 Broker IT | **0**；**2/2**，0 跳过（`bank-a06-r1-realbroker-it.log`） |
| 真实网关/Broker E2E | **0**；**passes=64 failures=0**，run=`97aba331c1`（`bank-a06-r1-e2e-final.log`） |
| A05 双进程 HTTPS | **0**；**passes=32 failures=0**（`bank-a06-r1-a05-e2e-regression.log`） |

测试数说明：原 138 项全部保留；新增 adapter +17（16 单状态矩阵参数 + 1 混合优先级）与 MySQL integration +5，共 **+22**，故默认全仓为 160。真实 Broker IT 2 项因类名 `*IT` 不在默认 surefire 中，单独执行且无 skip；E2E 64 项为真实进程检查，不计入 JUnit。

## 5. 真实 Broker 回查 / 数据库恢复 / 进程重启 / 重复消费 / 补投复跑

最终 E2E run `97aba331c1`，真实 Broker transaction.log 与 Payment 日志的实际摘录：

```text
22:51:38 Broker: end transaction ... pending ... transactionId=C612000177D47E6CBB7A04E7C6F8000A
22:51:45 Broker: Check transaction ... uniqKey=C612000177D47E6CBB7A04E7C6F8000A
22:51:45 Broker: Check producer transaction state, the producer commit ... fromTransactionCheck=true ... commitOrRollback=8
22:51:45 Payment: PAYROLL_CHECKBACK transactionId=C612000177D47E6CBB7A04E7C6F8000A businessKey=T-ENT-A#TXCHECK-RECOVER1-97aba331c1 decision=COMMIT reason=COMMITTED_BATCH_VERIFIED

22:51:54 Broker: Check producer ... pending ... transactionId=C612000177D47E6CBB7A04E7EB4B000B
22:51:54 Payment: PAYROLL_CHECKBACK transactionId=C612000177D47E6CBB7A04E7EB4B000B businessKey=T-ENT-A#TXCHECK-DBDOWN-97aba331c1 decision=UNKNOWN reason=DB_UNAVAILABLE cause=RecoverableDataAccessException
22:51:58 Payment: same key decision=UNKNOWN reason=DB_UNAVAILABLE cause=CannotGetJdbcConnectionException
22:51:59 Broker: Check producer ... commit ... fromTransactionCheck=true ... commitOrRollback=8
22:51:59 Payment: PAYROLL_CHECKBACK ... decision=COMMIT reason=COMMITTED_BATCH_VERIFIED

22:52:15 Payment scheduler: PAYROLL_REDELIVER batchNo=PB-877E4654175BD1B7BED636D9 businessKey=T-ENT-A#TXCHECK-RECOVER2-97aba331c1 attempt=1 traceId=recover-c5198659-7221-4517-b6f6-1a999cc049fd
22:52:19 Broker/Payment: fromTransactionCheck=true → COMMIT
```

实际断言/DB 最终状态（同一次 run，查询后已清理）：

- 真实 Broker 事务回查正常 Commit；主库不可用期间返回并记录 UNKNOWN，恢复后同一事务号提交 COMMIT，最终只生成 1 个任务。
- 进程在分发 1/5 后被杀，重启消费者后到达 `distributed_count=5`、任务 5、inbox 1，`item_id` 去重后仍 5；无丢失/重复。
- 超窗批次 `redelivery_count>=1`、`distribution_status=DISTRIBUTED`、任务 2；扫描副本与 Broker 回查副本均投递，inbox `attempts>=2` 而任务仍 2，证明重复消费幂等。
- R1 合法对照重试 `replayed=true` 且半消息日志 1 次；11 个冲突业务键的 batch/item/decision/task/inbox/check 行数均为 `0,0,0,0,0,0`、半消息日志 0 次；纠正/合法 3 个业务键最终均为 `1,1,1,1,1,0`（check 0，未产生事务决议之外的额外记录）且半消息日志 1 次。
- E2E 最终汇总 SQL：`batches=12;items=21;tasks=21;pending=21;paid_tasks=0;paid_batches=0;commits=14;rollbacks=1;check_commit=3;inboxes=12`。任务金额/租户与明细不一致 0；`PENDING_PAYMENT` 明细无唯一任务 0；回查表/应用日志敏感扫描 0。

## 6. 边界与未验证项

- 本次只修 P0；A07 逐笔冻结、实际支付、渠道结果与故障恢复仍未开始。
- 沿用 A06 的 A04 约束：IAM 运行受众需含 `bank-payment`；payment MQ 主配置默认关闭，需显式启用。未改 IAM/ledger/contracts/gateway 或历史迁移。
- 测试故障钩子仍默认 inert；本轮新增的 `PAYROLL_HALF_SEND` 仅记录批次号/业务键/traceId，不记录载荷或敏感字段。真实环境仍为单机单 Broker、本机回环；未做 HA/性能压测。
- 本轮无环境阻塞；原 A06 报告中 A07 未实现、A04 待独立验收等边界保持。

## 7. 清理与终检

- 本次自建 `%TEMP%\bank-payment-r1-mysql`（13307）与 `%TEMP%\bank-a06-r1-ledger-mysql`（13306）均按所有权 marker 核实后停止/删除。
- 本次重新准备的 `D:\DeepSeekWork\bank-a06-tools`、`D:\DeepSeekWork\bank-a06-r1-mq` 与 E2E GUID 工作目录已清理（最终 E2E `cleanup owned workdir=True`、`stopped own processes=9`）；A05 回归 tracked remaining=0。
- 终检端口 13306/13307/13317/16389/19876/19877/10911/10921/18110–18113/18093/18094 无监听，java 残留 0；mysqld 仅原有 PID 6868/8212（`D:\Mysql\bin\mysqld.exe --defaults-file=D:\Mysql\my.ini MySQL`），未连接/修改 3306。
- 保留仓库外证据：`D:\DeepSeekWork\bank-a06-r1-e2e-final.log`、`bank-a06-r1-full-verify.log`、`bank-a06-r1-module-verify.log`、`bank-a06-r1-realbroker-it.log`、`bank-a06-r1-adapter-red.log`、`bank-a06-r1-integration-red.log`，以及 `D:\DeepSeekWork\bank-a06-logs\97aba331c1\`（含 `r1-redacted-evidence.log` 与 Broker 脱敏回查摘录）。未提交、未推送，等待独立复验。
