# CoreLedgerPay · 分布式银行核心交易与清算系统

A core banking platform for account management, deposits, withdrawals, transfers, clearing, daily reconciliation, and error reversal.

**当前状态：A00 工程骨架已通过独立验收，A01 账务内核与开户经修复后复验通过，A02 柜面与账户生命周期复验通过，A03 行内转账与并发复验通过，A04 身份、授权与网关已交付，待独立验收。A05 经 R4 复验通过，A06 经 R1 复验通过，下一轮为 A07 逐笔支付与故障恢复。** 这是一个使用合成数据和模拟渠道的学习项目。目标是用可重复的资金核验、故障恢复和日终报告展示完整业务，不接真实资金或生产银行网络。

> 工程协作分工：DeepSeek Harness 负责按任务卡实施和自测，Codex 负责设计、拆单、独立审查和验收。每批完成后先停下，保留本地文件和复现证据。详情见 [A00 工程骨架指令](docs/agents/A00-bootstrap.md) 与 [八周任务书](docs/agents/plan.md)。

## 阅读顺序

| 文档 | 先回答的问题 |
| --- | --- |
| [通用核心业务](docs/00-core.md) | 谁能开户和动账，现金去哪了，账户什么时候可以关闭 |
| [账务与冲正](docs/01-ledger.md) | 如何保证每张凭证借贷相等，同一笔钱只扣一次 |
| [三方对账与结算](docs/02-clearing.md) | 如何找到漏单，如何证明清算金额正确 |
| [服务与一致性](docs/03-services.md) | 什么时候用本地事务、事务消息、TCC，超时怎么恢复 |
| [安全、分库与 Oracle](docs/04-platform.md) | 密钥、读写路由、分片和 PL/SQL 怎么验收 |
| [运营后台与演示](docs/05-operations.md) | 运营如何查账、复核、补跑和定位故障 |
| [八周任务书与 Agent 提示词](docs/agents/plan.md) | 每轮谁写、改哪里、怎么验收、何时可以继续 |
| [A00 运行手册](docs/implementation/A00-runbook.md) | 如何切换 JDK 17、构建、单模块启动、停止和排障 |
| [A00 实施报告](docs/implementation/A00-report.md) | A00 骨架的构建、测试、启动健康检查与未验证项 |

## 本期边界

* **核心定位**：聚焦人民币个人及企业活期账户、复式记账与日终清算，属于底层核心交易与对账系统（与独立的薪酬核算系统明确区隔）。
* **核心功能**：开户与销户、模拟柜员存取款、冻结解冻、行内转账、批量付款（含行内/跨行代发示例）、外部清算、T+1 三方对账、差错双人复核、红字冲正，以及一个简洁运营后台。
* **上游适配**：外部批量付款指令（如已审批、尚未划款的发薪批次）通过模拟适配器隔离差异；已有付款结果仅用于核对。
* **明确不做**：首期不含贷款理财、存款计息、外汇、多分行生产部署、真实跨行直连和完整网银。Seata 跨分支练习在独立实验目录运行。

## 架构与模块

```mermaid
flowchart LR
    U[柜面 API / 运营后台 / 上游批量指令] --> G[bank-gateway]
    G --> I[bank-iam]
    G --> L[bank-ledger]
    G --> P[bank-payment]
    G --> C[bank-clearing]
    P -->|冻结 / 核销 / 解冻| L
    P -->|事务消息 / 明细分发| MQ[RocketMQ]
    MQ --> P
    P -->|付款与查单| M[bank-channel-mock]
    M -->|签名账单| C
    P -->|交易快照| C
    L -->|账务快照| C
    J[XXL-Job] --> C
    C -->|结算 / 冲正| L
    C -->|结算指令与查单| M
```

| 模块 | 类型 | 默认端口 | 覆盖环境变量 | 用途（后续任务承载） |
| --- | --- | ---: | --- | --- |
| `bank-contracts` | 普通 jar | — | — | 跨服务边界协议，非可执行应用 |
| `bank-gateway` | WebFlux | 18080 | `BANK_GATEWAY_PORT` | 统一接入网关、路由、限流与防重放 |
| `bank-iam` | Spring MVC | 18081 | `BANK_IAM_PORT` | 登录主体、角色、授权与审计 |
| `bank-ledger` | Spring MVC | 18082 | `BANK_LEDGER_PORT` | 账户、冻结、凭证、分录、结算占用与账务命令 |
| `bank-payment` | Spring MVC | 18083 | `BANK_PAYMENT_PORT` | 批量付款/代发批次、支付明细与渠道编排 |
| `bank-channel-mock` | Spring MVC | 18084 | `BANK_CHANNEL_MOCK_PORT` | 模拟外部渠道：付款、查单、回执与对账文件 |
| `bank-clearing` | Spring MVC | 18085 | `BANK_CLEARING_PORT` | 日切编排、三方对账、差错复核与结算清单 |

* 当前已落地的骨架基线：**Java 17**、**Maven 3.9.16**、**Spring Boot 3.5.16**（`bank-parent:0.1.0-SNAPSHOT`）。账户余额与分录同库同事务，业务系统通过 API 和事件引用凭证。
* **计划新增目录**（尚未创建）：`bank-ops-web`（A11）、`labs/tcc`（A12）、`labs/sharding`（A13）、`sql/oracle`（A14）、`tests/e2e`（A15）。
* **待核对版本兼容**：后续引入 MyBatis、Spring Cloud、RocketMQ、Seata、ShardingSphere、Spring Batch、XXL-Job 与国密依赖时，须先在对应任务中确认与 **Spring Boot 3.5.x** 的实际兼容版本树。

## 快速构建与启动（A00 骨架）

本机默认终端 `java` 为 JDK 25，构建与运行前需在当前 PowerShell 切换到 JDK 17（完整说明与排障见 [A00 运行手册](docs/implementation/A00-runbook.md)）：

```powershell
$env:JAVA_HOME = 'D:\soft\openjdk17'
$env:Path = "$env:JAVA_HOME\bin;D:\soft\Maven\apache-maven-3.9.16\bin;$env:Path"

# 全仓构建与真实随机端口健康测试（8 个 reactor 项）
mvn.cmd -B clean verify

# 单模块启动示例（其他模块对应替换名称和端口）
java -jar bank-ledger\target\bank-ledger-0.1.0-SNAPSHOT.jar
# 另开终端验证：http://127.0.0.1:18082/actuator/health -> {"status":"UP"}
```

## 启动组合与环境注意

本地约 16 GB 内存，日常按场景启动，验收时再组合：

| 启动组合 | 进程与依赖 | 验证目标 |
| --- | --- | --- |
| 空骨架 | 任选一个应用，无外部依赖 | 构建、健康检查、端口覆盖 |
| 核心 | ledger + MySQL，集成入口再加 iam、gateway、Redis | 开户、现金、并发转账、冲正 |
| 批量付款 | 核心 + payment、channel-mock、RocketMQ | 冻结、逐笔投递、超时恢复 |
| 日终 | clearing、ledger、模拟渠道、快照、MySQL、XXL-Job | 分块对账、结算回执、差错处理 |
| 专项 | 分别启动 Seata、主从分片环境、Oracle XE | 用同一基准数据对比并保存证据 |

**环境风险与前置条件：**

* **工作目录**：已从含全角破折号 `—` 的旧路径迁至纯 ASCII 路径 `D:\java--files\Bank`（`A00-report.md` 中保留当时的原始执行路径记录）。
* **待准备中间件环境**：已发现 JDK 17、Maven 3.9.16 与 MySQL 8.4，但**未发现 Docker CLI**。第 3 周前需备妥 Redis 与 RocketMQ，第 4 周前准备 XXL-Job 与 Batch 元数据库，第 6 周前准备独立 MySQL 主从与 Oracle XE；不改动现有 MySQL 业务库。

## 里程碑与进度（A00–A15）

以 8 周、每周 12–15 小时规划。第 4 周能演示通用核心与批量付款，第 6 周完成对账、结算与冲正，第 8 周汇总专项证据。全套技术栈均有独立验收，工时不足时顺延未通过项。不得把技术选型、依赖声明、演示截图当作已实现功能。

| 编号 | 模块 / 主题 | 状态 |
| --- | --- | --- |
| A00 | 工程骨架（7 个子模块 + 健康检查 + 测试） | [验收通过](docs/agents/A00-review.md) |
| A01 | 账务内核与开户 | [复验通过](docs/agents/A01-review.md) |
| A02 | 柜面与账户生命周期 | [复验通过](docs/agents/A02-review.md) |
| A03 | 行内转账与并发 | [复验通过](docs/agents/A03-review.md) |
| A04 | 身份、授权与网关（含 Redis 限流防重） | [已交付](docs/implementation/A04-report.md)，待独立验收 |
| A05 | 国密（SM2/SM3/SM4）与敏感字段 | [A05-R4 独立复验通过](docs/agents/A05-review.md) |
| A06 | 批量代发受理与 RocketMQ 事务消息 | [A06-R1 独立复验通过](docs/agents/A06-review.md) |
| A07 | 逐笔支付与故障恢复 | 未开始 |
| A08 | 业务日日切与 T+1 文件协议 | 未开始 |
| A09 | Spring Batch + XXL-Job 三方对账 | 未开始 |
| A10 | 结算、双人复核与红字冲正 | 未开始 |
| A11 | 运营后台（`bank-ops-web`） | 未开始 |
| A12 | Seata TCC 专项实验（`labs/tcc`） | 未开始 |
| A13 | ShardingSphere 与主从读写分离（`labs/sharding`） | 未开始 |
| A14 | Oracle / PL-SQL 专项（`sql/oracle`） | 未开始 |
| A15 | 全链路回归、压测故障演练与演示材料 | 未开始 |
