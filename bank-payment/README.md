# bank-payment

代发与支付编排服务的独立 Spring Boot 应用，Spring MVC + MySQL + RocketMQ。A06 已实现批量代发受理、
严格上游 JSON 适配、跨批幂等、RocketMQ 事务消息/生产者回查、消费去重、持久化待付款任务和超窗扫描补投。
逐笔冻结、渠道支付、成功/拒绝终态与渠道故障恢复属于 A07；A06 的批次/任务最远只到 `PENDING_PAYMENT`，不会把受理或分发说成 `PAID`。

- 启动入口：`com.example.bank.payment.PaymentApplication`
- 默认监听：`127.0.0.1:18083`，`BANK_PAYMENT_PORT` 可覆盖。
- 健康检查：`GET /actuator/health`，期望 HTTP 200 与 `{"status":"UP"}`；DB/MQ 业务不可用由业务接口明确返回，不用健康状态冒充业务成功。
- 支付专属迁移：`sql/mysql/payment/V1__payroll_acceptance.sql`、`runtime-grants.sql`（运行账号无 DELETE）。
- 测试库：`powershell -ExecutionPolicy Bypass -File sql\mysql\payment\test-mysql.ps1 -Action init`；按提示加载仓库外临时环境文件后执行 `mvn.cmd -B -pl bank-payment -am verify`。

## A06 接口

| 方法与路径 | 语义 |
| --- | --- |
| `POST /v1/payroll-batches` | 仅 `ENTERPRISE_OPERATOR`；批准且未付款的合成上游 JSON；成功/原样重放均 202，明确区分 `ACCEPTED` 与 `PENDING_PAYMENT` |
| `GET /v1/payroll-batches/{batchNo}` | 当前租户内查询；从唯一明细/任务核算受理、分发、待付款、已付款、失败和未知数量 |
| `GET /v1/payroll-batches/{batchNo}/items` | 按 `cursor`、`limit`、`status` 分页；只返回脱敏收款引用，不返回明文 |

受理请求的 `approvalStatus` 缺省 `APPROVED`，逐笔 `paymentStatus` 缺省 `UNPAID`；`PAID` 返回
`409 UPSTREAM_ALREADY_PAID` 且不落批次/任务，未批准返回 `422 UPSTREAM_NOT_APPROVED`。金额只接受 JSON
整数分；重复字段、小数、字符串、越界、累加溢出、笔数/总额不符均在副作用前拒绝。业务指纹覆盖全部经济字段，
忽略 nonce/timestamp/traceId。`(tenant_id, client_batch_no)` 与 `(tenant_id, client_item_no)` 由数据库唯一约束保证。

## 运行配置

主配置不包含任何口令、令牌密钥或测试故障开关。关键环境变量：

- `BANK_PAYMENT_DB_URL/USER/PASSWORD`：payment 独立 schema 与最小权限账号。
- `BANK_AUTH_TOKEN_SECRET`、`BANK_AUTH_INTERNAL_SECRET`、`BANK_AUTH_ISSUER`、`BANK_IAM_INTROSPECT_URL`：
  payment 本地验签 + IAM introspection；`BANK_PAYMENT_AUTH_AUDIENCE` 默认 `bank-payment`。
- `BANK_LEDGER_URI`：用调用方令牌只读核对付款账户存在、归属授权和币种，不跨库读账务表。
- `BANK_ROCKETMQ_NAMESRV`、`BANK_PAYROLL_MQ_ENABLED=true`：启用真实事务生产者与幂等消费者；未启用时受理 fail-closed 503。
- `BANK_PAYROLL_RECOVERY_ENABLED=true`、`BANK_PAYROLL_RECOVERY_STALE_SECONDS`：扫描超窗未完成分发批次并按原业务键补投。
- IAM 签发令牌的 `BANK_AUTH_AUDIENCE` 必须包含 `bank-payment`（例如
  `bank-gateway,bank-ledger,bank-payment,bank-iam`）；否则 payment 按 A04 受众校验返回 `401 INVALID_AUDIENCE`。

真实账号只从部署环境注入。A06 完整隔离联调说明见
`bank-payment/src/test/resources/e2e/README.md`，实现与证据见 `docs/implementation/A06-report.md`。
