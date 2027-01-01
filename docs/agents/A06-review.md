# A06 批量代发受理与 RocketMQ 事务消息独立验收

**最新结论　A06-R1 独立复验通过，可进入 A07，详见文末。**

## 2027-01-01 首轮退回 A06-R1

**P0 已付款或付款状态不明的批次仍能生成待付款任务。** 依据[任务书](plan.md#A06-代发受理与事务消息)和[代发契约第 2 节](../03-services.md)，本轮阻断 A07。[实施报告](../implementation/A06-report.md)列出的常规已付款测试只覆盖了明细状态等场景，遗漏了批次和明细显式冲突。

### 独立复现

在仓库外临时源码副本中，复用 A06PayrollAcceptanceIntegrationTest 的授权身份、模拟账务客户端和 FakeTransport，运行真实 PayrollService.accept、本地事务、分发处理器和 MySQL。以下为合成输入。三组分别使用新的批次号、明细号，逐个查询任务状态。

~~~json
{"clientBatchNo":"REV-PAID","payerAccountId":"ACC-CORP-A","currency":"CNY","totalCount":1,"totalFen":133,"approvalStatus":"APPROVED","paymentStatus":"PAID","items":[{"clientItemNo":"ROW-PAID","payeeRef":"BEN-100","amountFen":133,"paymentStatus":"UNPAID"}]}
~~~

| 批次状态 | 明细状态 | 受理结果 | 分发后 SQL 结果 |
| --- | --- | --- | --- |
| PAID | UNPAID | ACCEPTED | REV-PAID / ROW-PAID / PENDING_PAYMENT / 133 |
| UNKNOWN | UNPAID | ACCEPTED | REV-UNKNOWN / ROW-UNKNOWN / PENDING_PAYMENT / 133 |
| UNPAID | UNPAID | ACCEPTED | REV-UNPAID / ROW-UNPAID / PENDING_PAYMENT / 133 |

~~~sql
SELECT b.client_batch_no,i.client_item_no,t.status,t.amount_fen
FROM payroll_batch b JOIN payroll_item i ON b.id=i.batch_id
JOIN payroll_payment_task t ON t.item_id=i.id;
~~~

UpstreamPayrollAdapter.java 第 74、109、128–145 行把顶层付款状态当成明细缺省值。明细全部显式填 UNPAID 时，anyPaid 和 anyUnknown 同时为 false，classification 为 PAYABLE，aggregateState 仍可为 PAID 或 UNKNOWN。PayrollService.accept 依赖 classification 放行。分发后形成重复付款风险，实测终点为待付款任务。

### 复验边界

- 隔离源码副本、JDK 17、独立 MySQL 8.4.11 随机端口、独立账务及支付测试库，离线 Maven clean verify 9 项构建成功，138 项测试通过，无失败、错误或跳过。账务流水重算差异 0。新增探针仅用于临时副本。自建实例已停止。
- 核对 Harness 留存的 ab5d722a8e 运行日志。Broker 和 payment 相同事务号尾号 0009 在数据库不可用时连续 UNKNOWN，恢复后 COMMIT。交付 E2E 记录 50 项通过，9 批、18 条明细、18 条待付款任务、0 条已付款。本机没有找到可运行的 Broker 发行包，Apache 归档站 TLS 握手失败。本轮真实 Broker 结果来自交付日志，独立复跑待 R1。

### A06-R1 复验条件

1. 顶层或任一明细显式 PAID、UNKNOWN 时阻止整批进入付款链。沿用已有 409 分类，已付优先于未知。文档中省略状态的模拟请求保留兼容。分类和聚合字段保持一致。
2. 新增双向冲突、混合多明细、缺省继承、同号纠正和合法对照。断言拒绝发生在发送事务消息前，查询本次业务键对应的受理、明细、决议、任务、inbox 均为 0。重复投递合法对照只生成一份任务。
3. 通过真实网关重放上述冲突请求，留存 HTTP、脱敏 SQL 和发送侧证据。重跑全仓及真实 Broker 回查、补投、重启和重复消费回归，提供可复跑的依赖位置和命令。交付 docs/implementation/A06-R1-report.md 后待复验。

## A06-R1 独立复验 · 2027-01-01

**通过，解除 A07 阻断。** [R1 交付报告](../implementation/A06-R1-report.md)。A04 独立验收另计。

1. 上游适配器将批次状态纳入聚合，显式 PAID 优先于 UNKNOWN。按首轮同样的 133 分样例，在单独的临时源码副本通过受理服务、模拟消息传输及真实 MySQL 重放。PAID / UNPAID 返回 409 UPSTREAM_ALREADY_PAID，UNKNOWN / UNPAID 返回 409 UPSTREAM_PAYMENT_STATUS_UNCONFIRMED。两个场景均验证发送次数为 0，批次、明细、事务决议、待付款任务、inbox 和回查记录均为 0。使用原号纠正状态、重复消费两次并重试，连同正常对照共 3 笔、3 个唯一任务。
2. 独立源码构建副本的 230 个 src 文件与工作区逐一核对一致。JDK 17、独立 MySQL 8.4.11、离线 Maven clean verify，9 项构建成功，160 个测试，失败、错误、跳过均为 0，账务流水重算差异 0。另显式执行 A06RealBrokerIT，2 项通过。A05 双进程 HTTPS 回归 32 项通过。
3. 真实网关联调使用 Redis 5.0.14.1、RocketMQ 5.3.2 单 Broker 和独立 MySQL。发行包经 Apache SHA-512 校验。在脚本副本中隔离 Java 用户目录、限制回环监听并增加两条只读 SQL。运行 ddfb910fc5，原 64 项检查全通过。11 组状态冲突均返回 409，发送日志和六类数据库记录均为 0。两组原号纠正均返回 202，重试命中原批次，发送各 1 次。
4. 事务号尾号 EE75000B 在数据库中断时回查为 UNKNOWN，恢复后用同一事务号确认 COMMIT。进程重启后部分分发批次完成 5 笔，补投和回查重复投递仍保留 2 条唯一任务。Redis 重启后按原业务号重试仍幂等。
5. 最终 SQL 结果为 12 批、21 条明细、21 条 PENDING_PAYMENT 任务、12 条 inbox、0 条已付款。逐批比对任务金额、任务笔数、分发进度和待付款状态，差异 0。缺少提交决议或 inbox 的批次 0。并发异内容请求有 1 次受理、2 次冲突，数据库记录 1 条 ROLLBACK 决议，HTTP 冲突数与半消息回滚数分别统计。
