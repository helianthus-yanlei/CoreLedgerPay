# A06 批量代发受理与 RocketMQ 事务消息实施报告

- 任务编号：A06（前置 A05-R4 独立复验通过）。状态：**待 Codex 独立复验**。
- 授权范围：`bank-payment`、`bank-contracts` 代发协议、`bank-gateway` 对应路由；新增 payment 专属版本化迁移、测试、隔离环境说明与本报告。
- 未修改：根 `pom.xml`、`README.md`、`docs/agents/**`、根验收记录、IAM/ledger/channel-mock/clearing 源码、历史迁移。工作树保持未提交、未推送。
- 基线：A00–A03、A05-R4 通过；A04 已交付待独立验收。A06 实测全仓最终为 138 项测试，其中本次新增 36 项（contracts +3、gateway +1、payment +32）。

## 1. 结论摘要

- 实现批准且未付款的模拟上游 JSON 适配器、三个代发接口、严格金额/重复字段/总额校验、付款账户可信范围与账务币种核对、数据库唯一约束和完整经济指纹。
- 新库只存“批次受理、唯一待付款任务、分发进度、事务决议/回查证据、消费 inbox”。批次最远到 `PENDING_PAYMENT`；`paidCount=0`、任务状态只允许 `PENDING_PAYMENT`，没有冒充付款成功。
- 真实 Apache RocketMQ 5.3.2 Namesrv/Broker + `rocketmq-client 5.3.2`：半消息本地事务、Commit/Rollback/Unknown、主库回查、消费去重、进程中断续跑与超窗同业务键补投均已跑通。
- 最终 `mvn -B clean verify` 退出 0，9 个 reactor 项成功、**138/138** 测试，0 失败/0 错误/0 跳过。A06 隔离 E2E **50/50** 检查通过（退出 0）。A05 双进程 HTTPS 32 项回归仍通过。
- 本报告中的 MySQL/Redis/RocketMQ/应用进程均为本次创建的隔离实例；结束后已停止并移除临时数据目录，保留仓库外日志供复验。

## 2. A04 对接核对、复现证据与影响

### 2.1 已确认可复用的身份/授权协议

- 令牌仍为 A04 HS256 紧凑令牌；gateway 本地验签 + IAM `/internal/v1/authz/introspect`，只从可信令牌/IAM 结果推导租户，不信任外部 `X-Auth-*`、`X-Client-Id`、`X-Tenant-Id`。
- payment 对 `/v1/payroll-batches` 增加独立 servlet 过滤器，直连时同样验签、调 IAM、检查 `ENTERPRISE_OPERATOR`，从 introspection 取当前 `accountIds`；请求属性保存身份，不读取自报身份头。A05 的独立 `/v1/payments` 路径不在 A06 下游过滤范围，保持既有 A05 行为。
- 付款账户校验：先要求 `payerAccountId` 命中可信身份当前账户授权，再用调用方令牌只读调用 ledger `GET /v1/accounts/{id}/balance`，核对返回账户 ID 与币种；payment 不直接读 ledger 表、不查询余额来决定受理、也不冻结资金。

### 2.2 复现的 A04 → A06 路由缺陷（已在本轮授权路由内修复）

- **现象**：A06 前 `GatewayRoutesConfig` 把所有非 IAM 的 `/v1/**` 都路由到 ledger；`GatewaySecurityFilter` 的限流/防重 routeId 也硬编码为 `iam|ledger`。
- **红灯复现**：先加入 `A06GatewayPayrollRouteTest`，配置 ledger=`19991`、payment=`19992`，请求 `POST /v1/payroll-batches`。修复前退出 1：
  `expected: http://127.0.0.1:19992 but was: http://127.0.0.1:19991`
  （日志：`D:\DeepSeekWork\bank-a06-gateway-red.log`）。
- **影响范围**：代发 POST/GET 会进入 ledger，被 ledger 默认拒绝或返回非代发资源；即使只补 RouteLocator，gateway 的 Redis replay/rate key 仍会写 `...:ledger:...`，与 ledger 共用限流/防重桶，无法形成 payment 专属短路保护。
- **修复**：`GatewayProperties.paymentUri`（`BANK_PAYMENT_URI`，默认 `127.0.0.1:18083`）；RouteLocator 在 ledger 通配前增加 payment 路由；过滤器 routeId 对 `/v1/payroll-batches[/**]` 取 `payment`。修复后网关路由测试通过，真实 E2E 202/查询/重放均经 gateway → payment。

### 2.3 IAM 默认受众的对接约束（未越权改 IAM）

- A04 `IamProperties`/`application.yml` 默认受众仍是 `bank-gateway,bank-ledger,bank-iam`，尚不含 A06 新受众 `bank-payment`。payment 独立过滤器按 `BANK_PAYMENT_AUTH_AUDIENCE`（默认 `bank-payment`）验受众；若 IAM 不签发该受众，token 到 payment 会 `401 INVALID_AUDIENCE`。
- 本轮未修改 IAM（不在 A06 授权目录）；隔离联调通过 IAM 运行环境变量显式设置
  `BANK_AUTH_AUDIENCE=bank-gateway,bank-ledger,bank-payment,bank-iam`，真实链路通过。独立验收/部署必须保留该运行配置。此为 A04/A06 部署兼容缺口，不是令牌伪造绕过；无 token、错受众、错签名仍拒绝。
- 另：ledger 当前模型没有 tenant 列，租户内付款账户“归属”由 IAM 当前账户 grant + ledger 用调用方 token 的资源授权共同证明；未改 ledger 表。A04 仍待独立验收。

## 3. 接口、状态与错误语义

| 方法与路径 | 行为 |
| --- | --- |
| `POST /v1/payroll-batches` | 认证企业操作员；严格解析上游 JSON、校验批准/未付款、账户授权与币种、笔数/逐笔/总额、溢出与重复；成功后发送 RocketMQ 事务半消息，本地事务同写批次/明细/决议；新受理与原样重放均返回 **202** |
| `GET /v1/payroll-batches/{batchNo}` | 仅当前 IAM 租户可见；从 `payroll_item` 聚合笔数/金额/待分发，从唯一 `payroll_payment_task` 聚合分发数/待付款；返回 `status`、`distributionStatus`、`acceptedCount`、`distributedCount`、`pendingDistributionCount`、`pendingPaymentCount`、`paidCount`、`failedCount`、`unknownCount` |
| `GET /v1/payroll-batches/{batchNo}/items` | `cursor`（不透明 Base64URL）+ `limit=1..200` + `status=ACCEPTED|PENDING_PAYMENT`；只回 `payeeRefMask`、金额、状态、原因/凭证引用（A06 为空），不回明文 |

请求契约：`clientBatchNo`、`payerAccountId`、`currency=CNY`、`totalCount`、`totalFen`、`items[{clientItemNo,payeeRef,amountFen,paymentStatus?}]`；顶层 `approvalStatus` 缺省 `APPROVED`，逐笔 `paymentStatus` 缺省 `UNPAID`。`nonce`、`timestamp`、`traceId` 可带但不进业务指纹。未知经济字段、重复 JSON 字段、小数/`10.0`/`1e2`/字符串/布尔/null/数组/对象、非正数、超过业务上限或累加溢出均 400；总额/笔数不符 400。

明确结果：

- 新受理：`202`，`status=ACCEPTED`，`distributionStatus=PENDING`，`pendingDistributionCount=totalCount`，`paidCount=0`；此时仅落批次/明细，无付款任务。
- 原样重试：同经济字段、换 `Idempotency-Key`/nonce/timestamp/traceId，返回原 `batchNo`、`replayed=true`；不重复插批次/明细，不重新发半消息。若已分发，查询返回当前进度而非冻结快照。
- 同号异内容：409 `IDEMPOTENCY_CONFLICT`；同租户某明细换批次：409 `ITEM_ALREADY_USED`。
- 上游已付款：409 `UPSTREAM_ALREADY_PAID`，只做适配器分类/核对拒绝，不入库、不发消息、不生成任务；未批准 422 `UPSTREAM_NOT_APPROVED`；付款状态不明 409。
- 本地事务明确冲突：写 `ROLLBACK` 决议并返回 409；结果未定/发送异常/DB 不可用：503 `ACCEPTANCE_RESULT_UNKNOWN`（`retryable=true`），客户端保留原 `clientBatchNo` 安全重试/查询。
- 分发完成：`status=PENDING_PAYMENT`、`distributionStatus=DISTRIBUTED`、`pendingPaymentCount=taskCount=totalCount`，仍 `paidCount=0`。

## 4. 迁移、表与依赖

### 4.1 payment 专属迁移

`sql/mysql/payment/V1__payroll_acceptance.sql`（MySQL 8/InnoDB/utf8mb4）：

- `payroll_batch`：`UNIQUE(batch_no)`、`UNIQUE(tenant_id,client_batch_no)`、`UNIQUE(business_key)`；状态仅 `ACCEPTED|DISTRIBUTING|PENDING_PAYMENT`，分发仅 `PENDING|DISTRIBUTING|DISTRIBUTED`，进度/笔数 CHECK。
- `payroll_item`：`UNIQUE(tenant_id,client_item_no)` 跨批唯一、`UNIQUE(batch_id,client_item_no)`；状态仅 `ACCEPTED|PENDING_PAYMENT`；保存合成 `payee_ref` 与预计算掩码，API/MQ 不返回明文。
- `payroll_payment_task`：`UNIQUE(task_no)`、`UNIQUE(item_id)`、批次/明细外键；状态 CHECK 只允许 `PENDING_PAYMENT`（A07 再扩展）。
- `payroll_tx_decision`：`UNIQUE(transaction_id,producer_group)`，`state=COMMIT` 必有 batchNo、`ROLLBACK` batchNo 为空；保存业务键与经济指纹。
- `payroll_tx_check_log`：只追加回查证据（transactionId、businessKey、observed/result、reason、时间），不含报文/收款引用。
- `payroll_inbox`：`UNIQUE(consumer_group,business_key)` 持久消费去重，`attempts` 记录重复投递次数；末态整批完成后才写入。

`runtime-grants.sql`：`bank_payment_app` 仅 SELECT/INSERT/UPDATE 必要表，**无 DELETE/DDL**。`sql/mysql/payment/test-mysql.ps1` 沿用 ledger 所有权校验脚本模式（独立 marker、路径/端口/进程命令行精确核对），只初始化 payment 临时库。

### 4.2 依赖实际解析

- `bank-payment/pom.xml` 新增 `bank-contracts`、`spring-boot-starter-jdbc:3.5.16`、`mysql-connector-j:9.7.0 (runtime)`、`org.apache.rocketmq:rocketmq-client:5.3.2`。
- Maven tree 实际：`rocketmq-client:5.3.2 → rocketmq-remoting:5.3.2 → rocketmq-common:5.3.2 → rocketmq-rocksdb:1.0.2`。
- RocketMQ 实跑组合：官方二进制 `rocketmq-all-5.3.2-bin-release.zip` 的 Broker/Nameserver 5.3.2 + 上述 classic remoting client；JDK 17.0.2、Spring Boot 3.5.16、代理 Bean 名/事务半消息发送与回查均实际执行。未升级 gateway 的既有 Spring Cloud 版本。

## 5. 本质变更文件

- bank-contracts（新增）：`PayrollProtocol.java`、`PayrollBatchEvent.java`、`PayrollProtocolTest.java`。
- bank-gateway：修改 `GatewayProperties.java`、`GatewayRoutesConfig.java`、`GatewaySecurityFilter.java`、`application.yml`；新增 `A06GatewayPayrollRouteTest.java`。
- bank-payment 修改：`pom.xml`、`src/main/resources/application.yml`、`PaymentExceptionHandler.java`、`README.md`。
- bank-payment 新增主代码（23）：`PayrollProperties.java`、`PayrollConfiguration.java`、`PayrollDtos.java`、`PayrollIdentity.java`、`PayrollTxOutcome.java`、`PayrollAcceptanceContext.java`、`PayrollTransport.java`、`LedgerAccountClient.java`、`HttpLedgerAccountClient.java`、`UpstreamPayrollAdapter.java`、`PayrollFingerprint.java`、`PayrollRepository.java`、`PayrollService.java`、`PayrollAcceptanceTxHandler.java`、`PayrollDistributionService.java`、`PayrollRecoveryService.java`、`PayrollRecoveryScheduler.java`、`RocketMqPayrollTransport.java`、`UnavailablePayrollTransport.java`、`PayrollAuthProperties.java`、`PayrollAuthFilter.java`、`PayrollAuthConfiguration.java`、`PayrollController.java`。
- bank-payment 新增测试/运行说明：`A06UpstreamPayrollAdapterTest.java`、`A06PayrollFingerprintTest.java`、`A06PayrollAcceptanceIntegrationTest.java`、`A06PayrollCheckbackIntegrationTest.java`、`A06RealBrokerIT.java`、`A06TestDb.java`、`src/test/resources/application-test.yml`、`e2e/a06-e2e.ps1`、`e2e/README.md`。
- sql/mysql/payment（新增）：`V1__payroll_acceptance.sql`、`runtime-grants.sql`、`test-mysql.ps1`、`mysql-owner-check.ps1`、`README.md`。
- docs：`docs/implementation/A06-report.md`（本报告）。

## 6. 测试优先、命令、退出码与测试数

### 6.1 实现前红灯

- 先写 `PayrollProtocolTest`，运行 `mvn -B -pl bank-contracts test`：退出 1，`找不到符号 PayrollProtocol/PayrollBatchEvent`（`bank-a06-contracts-red.log`）。
- 先写严格 JSON/金额/指纹测试，运行 `mvn -B -pl bank-payment -am test`：退出 1，`找不到符号 UpstreamPayrollAdapter/PayrollFingerprint`（`bank-a06-payment-red.log`）。
- 先写真实 MySQL 受理/回查测试，`test-compile` 退出 1，缺少新服务/仓储类型（`bank-a06-service-red.log`）。
- 先写网关路由契约测试，在未改 gateway 前退出 1，实际错误路由 `19991(ledger)` 而非 `19992(payment)`（`bank-a06-gateway-red.log`）。

### 6.2 最终验证（全部实际执行）

环境：JDK **17.0.2**、Maven **3.9.16**、Spring Boot **3.5.16**、MySQL **8.4.11**、Redis **5.0.14.1**、RocketMQ **5.3.2**。数据库每次用本次自建临时实例，凭据只在仓库外临时环境文件。

```powershell
# payment 专用临时库（本次自建，13307，独立 marker；全仓另起 13306 ledger 专用实例）
powershell -NoProfile -ExecutionPolicy Bypass -File sql\mysql\payment\test-mysql.ps1 -Action init
Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-payment-test-mysql\test-db.env.ps1")
# 全仓还需加载本次自建 ledger 专用环境
Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-a06-ledger-mysql\test-db.env.ps1")
$env:JAVA_HOME='D:\soft\openjdk17'; $env:Path="$env:JAVA_HOME\bin;D:\soft\Maven\apache-maven-3.9.16\bin;$env:Path"

mvn.cmd -B -pl bank-payment,bank-gateway -am verify
mvn.cmd -B clean verify

# 真实 Broker IT（默认 surefire 不匹配 *IT，需显式运行；需隔离 DB env + namesrv 127.0.0.1:19876）
mvn.cmd -B -pl bank-payment -am test -Dtest=A06RealBrokerIT -Dsurefire.failIfNoSpecifiedTests=false

# 真实全链路 E2E（脚本自起 MySQL/Redis/RocketMQ/IAM/Ledger/Gateway/Payment，详见 e2e/README.md）
powershell -NoProfile -ExecutionPolicy Bypass -File bank-payment\src\test\resources\e2e\a06-e2e.ps1
```

| 检查 | 退出码/结果 |
| --- | --- |
| 模块 verify：`bank-payment,bank-gateway -am` | **0**；contracts 8、crypto 11、gateway 3、payment 35，合计 **57/57**，0 失败/错误/跳过（`bank-a06-module-verify-final.log`） |
| 全仓 `mvn -B clean verify`（最终） | **0**；9 个 reactor 项 SUCCESS；**138/138**：contracts 8、crypto 11、gateway 3、iam 2、ledger 74、payment 35、channel-mock 3、clearing 2；0 失败/错误/跳过；`bank-a06-full-verify-final.log` |
| 真实 Broker `A06RealBrokerIT` | **0**；2/2 通过：真实回查后 Commit/重试、真实并发异内容半消息 Rollback；0 跳过（`bank-a06-realbroker-it1.log`） |
| A06 全链路 E2E（最终构建复跑） | **0**；**passes=50 failures=0**，run=`ab5d722a8e`（`bank-a06-e2e-final2.log`，日志目录见下） |
| A05 双进程 HTTPS 回归 | **0**；passes=32 failures=0，storedResults=7/脱敏命中0（`bank-a06-a05-e2e-regression.log`） |

默认 Maven 生命周期统计 **138**；`A06RealBrokerIT` 因 `*IT` 不匹配默认 surefire，单独执行 2 项且无 skip。E2E 是 PowerShell 真实进程检查，不计入 JUnit 138。最终无失败/跳过的默认测试。

## 7. 真实 Broker 回查证据（run `ab5d722a8e`）

Broker 日志由 RocketMQ 5.3.2 实际进程产生；“Check transaction / fromTransactionCheck=true” 是 Broker 发起回查，不是测试直接调用监听器。摘录已保存到仓库外脱敏文件
`D:\DeepSeekWork\bank-a06-logs\ab5d722a8e\broker-transactioncheck-redacted.log`（21 行，仅 topic/事务号/offset/处理结果，无载荷）。

- 正常回查收敛（业务键 `T-ENT-A#TXCHECK-RECOVER1-ab5d722a8e`，事务号 `C6120001A0047E6CBB7A04D1F5C70008`）：

```text
22:27:48 Broker: end transaction ... pending status ... msgId/transactionId=C6120001A0047E6CBB7A04D1F5C70008
22:27:55 Broker: Check transaction ... uniqKey=C6120001A0047E6CBB7A04D1F5C70008
22:27:55 Broker: Check producer[...] transaction state, the producer commit the message ... fromTransactionCheck=true ... commitOrRollback=8
22:27:55 Payment: PAYROLL_CHECKBACK transactionId=C6120001A0047E6CBB7A04D1F5C70008 businessKey=T-ENT-A#TXCHECK-RECOVER1-ab5d722a8e decision=COMMIT reason=COMMITTED_BATCH_VERIFIED
```

- 主库不可用 → Unknown → 恢复后真实决议收敛（业务键 `T-ENT-A#TXCHECK-DBDOWN-ab5d722a8e`，事务号 `C6120001A0047E6CBB7A04D2183F0009`）：

```text
22:28:08 Broker: Check producer transaction state, but it's pending status ... fromTransactionCheck=true
22:28:08 Payment: PAYROLL_CHECKBACK transactionId=C6120001A0047E6CBB7A04D2183F0009 businessKey=T-ENT-A#TXCHECK-DBDOWN-ab5d722a8e decision=UNKNOWN reason=DB_UNAVAILABLE cause=CannotGetJdbcConnectionException
22:28:10/13 Payment: same key decision=UNKNOWN reason=DB_UNAVAILABLE
22:28:15 Broker: Check producer transaction state, the producer commit the message ... fromTransactionCheck=true
22:28:15 Payment: PAYROLL_CHECKBACK ... decision=COMMIT reason=COMMITTED_BATCH_VERIFIED
22:28:17 Broker/Payment: 后续 Checkback 仍收敛 COMMIT（DB 只生成 1 个任务）
```

- 扫描补投 + 重复投递（业务键 `T-ENT-A#TXCHECK-RECOVER2-ab5d722a8e`，事务号 `C6120001A4E87E6CBB7A04D299D50000`）：

```text
22:28:31 Broker: end transaction ... pending status ... transactionId=C6120001A4E87E6CBB7A04D299D50000
22:28:33 Payment scheduler: PAYROLL_REDELIVER batchNo=PB-CB25F3B9F3385D12104767A9 businessKey=T-ENT-A#TXCHECK-RECOVER2-ab5d722a8e attempt=1 traceId=recover-d436fe71-0dba-4c20-afef-51ab1f8edbee
22:28:33 Payment scheduler: PAYROLL_RECOVERY_SCAN redelivered=1
22:28:37 Broker: Check transaction ... uniqKey=C6120001A4E87E6CBB7A04D299D50000
22:28:37 Broker/Payment: fromTransactionCheck=true → decision=COMMIT reason=COMMITTED_BATCH_VERIFIED
```

最终 SQL/脚本断言：该恢复批次 `redelivery_count>=1`、`distribution_status=DISTRIBUTED`、唯一任务 2；inbox `attempts>=2` 而任务仍 2（扫描副本 + 事务回查副本各投递一次，无重复业务效果）。回查/恢复日志只含事务号、业务键、批次号、traceId 与决议，不含收款引用/令牌/个人信息。

半消息回滚证据：真实 `A06RealBrokerIT` 并发 3 个同号异内容请求，结果为 1 个 202 + 2 个 409；DB `payroll_tx_decision` 存在至少 1 条 `ROLLBACK`（真实 E2E 最终汇总是 `rollbacks=2`），只有赢家 1 个批次、2 条明细/任务，输家未生成任务。提交后响应丢失：测试钩子只让 Broker 收到 `UNKNOW`，本地 COMMIT 决议已落库；真实 Broker 回查后消息可见，随后用原 `clientBatchNo` 重试返回 `replayed=true` 原 `batchNo`，任务数不增。该 `TXCHECK-` 前缀钩子默认空值、仅在显式环境配置时生效；生产路径默认不注入。

## 8. 数据库核验 SQL 与结果

以下都在真实隔离 MySQL 上由 `a06-e2e.ps1` 用 `bank_payment_app` 只读查询（最终 run `ab5d722a8e`）。临时实例按约束在结束后停止并删除，结果保存在 `bank-a06-e2e-final2.log` 与运行日志中。

```sql
SELECT CONCAT(
  'batches=',(SELECT COUNT(*) FROM payroll_batch),
  ';items=',(SELECT COUNT(*) FROM payroll_item),
  ';tasks=',(SELECT COUNT(*) FROM payroll_payment_task),
  ';pending=',(SELECT COUNT(*) FROM payroll_payment_task WHERE status='PENDING_PAYMENT'),
  ';paid_tasks=',(SELECT COUNT(*) FROM payroll_payment_task WHERE status='PAID'),
  ';paid_batches=',(SELECT COUNT(*) FROM payroll_batch WHERE status='PAID'),
  ';commits=',(SELECT COUNT(*) FROM payroll_tx_decision WHERE state='COMMIT'),
  ';rollbacks=',(SELECT COUNT(*) FROM payroll_tx_decision WHERE state='ROLLBACK'),
  ';check_commit=',(SELECT COUNT(*) FROM payroll_tx_check_log WHERE observed_state='COMMIT'),
  ';inboxes=',(SELECT COUNT(*) FROM payroll_inbox));
-- 实际：batches=9;items=18;tasks=18;pending=18;paid_tasks=0;paid_batches=0;
--       commits=11;rollbacks=2;check_commit=5;inboxes=9
```

```sql
SELECT COUNT(*) FROM payroll_payment_task t LEFT JOIN payroll_item i ON i.id=t.item_id
 WHERE i.id IS NULL OR t.amount_fen<>i.amount_fen OR t.tenant_id<>i.tenant_id;
-- 实际：0

SELECT COUNT(*) FROM payroll_item i WHERE i.status='PENDING_PAYMENT'
  AND NOT EXISTS (SELECT 1 FROM payroll_payment_task t WHERE t.item_id=i.id);
-- 实际：0

SELECT COUNT(*) FROM payroll_tx_check_log
 WHERE CONCAT(transaction_id,business_key,reason) REGEXP 'BEN-A06|Bearer|eyJ';
-- 实际：0
```

其他实际断言（同一次 E2E）：受理后首次 GET `status=ACCEPTED`，分发后 `PENDING_PAYMENT/DISTRIBUTED/acceptedCount=2/pendingPaymentCount=2/pendingDistributionCount=0/paidCount=0/unknownCount=0/failedCount=0`；明细分页 `1+1`、仅掩码；上游已付/未批准批次 0、任务 0；非法 HTTP 请求批次 0；Redis down 写被 gateway 拒绝且 DB 批次数 0；进程 kill 后由 `1/5` 续到 `5/5/1`、任务 5 个 item_id 去重后仍 5；任务/明细总额/租户关联不一致 0；日志/回查表敏感扫描 0。

## 9. 实施中暴露的问题与修正

- 严格解析器加入后需避免 Spring 先绑定再校验：payroll 控制器读取原始字节，自有 strict `ObjectMapper` 开启重复字段检测与尾随 token 检查；金额在 `JsonNode` 上先验 `isIntegralNumber`/`long`/业务上限，再累加 `Math.addExact`，不接受 `10.0` 被截断。
- 初版 `PayrollService` 多构造器导致 Spring 报 “No default constructor found”；给公开构造器加 `@Autowired` 后真实上下文通过。
- MySQL JDBC 时间初版用 JVM 时区 `Timestamp` 转换导致恢复 cutoff 偏差；改为 `LocalDateTime` UTC 绑定/读取后 stale 扫描测试由失败转通过。这是真实回归测试发现的缺陷，不是放宽断言。
- 真实 MySQL 测试需要清理数据但运行账号**没有 DELETE**。保留最小权限，不改授权：测试清理使用仓库外临时环境里的 migrator 凭据（`A06TestDb`），业务断言仍用 `bank_payment_app`。首次运行出现 `DELETE command denied`，修正后通过，反向证明运行账号无删除权。
- A06 E2E 首轮因脚本变量 `$gw` 与 `$GW` 大小写不敏感冲突、未初始化 ledger A05 敏感字段运行密钥失败；随后修正变量名并在独立临时目录执行 `KeyTool init`。又修正测试脚本内 SQL 引号/动态明细号单引号未插值。以上为联调脚本/环境问题，非放宽产品校验；最终 50/50。
- 最终全仓首次复跑退出 1：ledger 历史测试的固定客户/账户数据不能在同一 schema 跨轮复用，未 reset 时 `A03ConsistencyAndPaginationTest`/`SensitiveFieldLedgerIntegrationTest` 因既存数据失败（本轮工具输出；该中间失败日志随后被最终成功日志覆盖）。按脚本要求 `-Action reset` 重建本次专用 ledger 测试库后，重跑全仓退出 0、138/138；未改 ledger 测试或历史迁移。

## 10. 边界、限制与未验证项

- **A07 未做**：没有逐笔冻结、实际支付、渠道调用、明确成功/失败终态、解冻/核销、渠道回调/查单或渠道故障恢复；A06 不产生凭证/资金变动。批次/任务停在 `PENDING_PAYMENT` 是设计终点。
- 未改 IAM 默认受众；部署必须把 `bank-payment` 加入 IAM 受众环境变量，否则按受众 fail-closed 401。payment MQ 主配置默认 `enabled=false`（兼容 A05 仅 HTTPS 独立进程）；A06 运行必须显式 `BANK_PAYROLL_MQ_ENABLED=true`，否则受理 503、不会内存假装受理。
- 真实 Broker 验证为单机单 Namesrv/Broker（回查定时调小到 transactionTimeOut=6000/checkInterval=2000 便于复验）；未做 Broker HA、跨机部署、TLS/ACL、容量压测、长期回查耗尽死信处理。客户端为 classic remoting `rocketmq-client 5.3.2`，未引入 gRPC 新客户端。
- 付款账户归属以 IAM introspection 的当前账户 grant 为准，ledger 账户模型无 tenant 列；若管理员错误跨企业授权，A06 不会在 ledger 层独立发现。A06 只核对账户存在/币种/调用方授权，余额不足留给 A07 逐笔冻结。
- 测试故障钩子（`TXCHECK-` 前缀、发送前延迟、逐笔延迟、到期模拟中断）均由 `bank.payroll.test.*` 环境变量控制，缺省空/0；不是生产功能。真实 E2E 仅 Windows PowerShell 5.1、本机回环、单实例。未做性能指标。
- E2E 的临时 DB 已在断言后清理，最终表状态证据来自脚本 SQL 输出与保留日志，不是仍可连接的数据库；如需重查可按 runbook 重建并重跑。仓库外日志目录不属于仓库交付，可按需保留或删除。

## 11. 清理与终检

- 本次自建 payment MySQL（`%TEMP%\bank-payment-test-mysql`, 13307）和 ledger 全仓验证 MySQL（`%TEMP%\bank-a06-ledger-mysql`, 13306）均用各自所有权脚本 stop，核对 marker 的 `data_dir` 后移除；E2E 每次 GUID 工作目录通过 marker 清理成功（最终 `cleanup owned workdir=True`）。
- 本次下载/复制到 `D:\DeepSeekWork\bank-a06-tools` 的 RocketMQ/Redis 工具和手工冒烟目录已删除；未删除任何用户工具或旧资源。自建 IAM/Ledger/Gateway/Payment/Redis/RocketMQ E2E 进程已停止（最终 `stopped own processes=9`），A05 回归也报告 tracked remaining=0。
- 终检：13306/13307/13317/16389/19876/19877/10911/10921/18110–18113/18093/18094 无监听；java 残留 0；mysqld 仅剩原有 PID 6868/8212（`D:\Mysql\bin\mysqld.exe --defaults-file=D:\Mysql\my.ini MySQL`），全程未连接/修改。已有 3306 实例、用户数据目录、历史迁移与验收记录保留。
- 保留证据：`D:\DeepSeekWork\bank-a06-e2e-final2.log`、`D:\DeepSeekWork\bank-a06-full-verify-final.log`、`D:\DeepSeekWork\bank-a06-module-verify-final.log`、`D:\DeepSeekWork\bank-a06-realbroker-it1.log`，以及 `D:\DeepSeekWork\bank-a06-logs\ab5d722a8e\`（含 Broker 脱敏回查摘录和 Payment/IAM/Ledger/Gateway/Redis 日志）。未提交、未推送，等待独立复验。
