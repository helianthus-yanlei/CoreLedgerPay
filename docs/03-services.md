# 服务契约与分布式一致性

## 1. 数据归属

先共用一个 MySQL 实例，每个服务单独 schema 和数据库用户。跨服务通过 API、事件或受控快照交换数据。共享模块只放协议、错误码和通用安全能力，禁止跨库复用 Mapper。

| 独立进程 | 自己拥有的数据 | 不允许承担的职责 |
| --- | --- | --- |
| bank-gateway | 客户端配置、限流与临时防重键 | 决定扣款、跳过后端的租户校验 |
| bank-iam | principal、role、grant、登录与授权审计 | 持有余额、替业务服务执行资金校验 |
| bank-payment | payroll_batch、payroll_item、channel_attempt、tx_decision、inbox | 修改账户表、代替渠道判断结果 |
| bank-ledger | 账户、冻结、凭证、分录、结算占用、账务命令 | 远程等待渠道、直接关闭业务差错 |
| bank-channel-mock | channel_order、channel_receipt、statement_file、settlement_receipt | 直接读取平台数据库生成渠道成功结果 |
| bank-clearing | business_day、snapshot、recon_run、recon_result、exception_case、approval、settlement_batch、settlement_item 以及 Batch 元数据 | 直接改账、自动给短款退款 |

客户、账户介质、钱箱、记账日控制行由 ledger 管理。clearing 的 business_day 是日切编排记录，调用 ledger 执行切日，不能远程持有记账锁。IAM 管理登录主体到客户或账户的授权。服务间调用需要服务身份、操作权限、企业范围和 traceId。内部 API 不经公网暴露。跨服务只传必要的信息，交易号可追踪，日志禁止保存可还原的完整报文。

## 2. 对外契约草案

上游发薪系统只提交已审批的付款指令。若上游已有资金划付动作，只导入结果供核对，不再发起代发。先以 JSON 模拟上游，待拿到真实的脱敏字段样本再写适配器。

| 接口草案 | 关键输入 | 语义 |
| --- | --- | --- |
| POST /v1/payroll-batches | clientBatchNo、payerAccountId、currency、totalCount、totalFen、items | 校验后受理，返回 202、batchNo、状态查询地址 |
| GET /v1/payroll-batches/{batchNo} | 来自身份的企业范围 | 批次计数、金额、最终或处理中状态 |
| GET /v1/payroll-batches/{batchNo}/items | cursor、limit、status | 明细号、脱敏收款账户、失败原因、凭证引用 |
| POST /v1/reconciliations | bizDate、channel、fileVersion、snapshotVersion | 授权运营人员补跑，返回已有或新建的运行号 |
| GET /v1/exceptions/{caseNo} | caseNo | 三方证据、差额、处理历史 |
| POST /v1/exceptions/{caseNo}/reversals | originalJournalNo、reason、evidenceRef、requestNo | 生成申请，申请人不能自己审批 |
| POST /v1/reversals/{id}/decisions | decision、comment、version | 不同人员复核，审批后异步调用账务冲正 |
| GET /v1/settlements/{settlementNo} | settlementNo | 清单摘要、应付额、渠道回执、结算凭证 |

演示请求使用收款人引用，敏感信息由单独的受控登记流程保存。真实卡号不得出现在 MQ 和 URL 中。

```json
{
  "clientBatchNo": "PAYROLL-202612-01",
  "payerAccountId": "CORP-01",
  "currency": "CNY",
  "totalCount": 2,
  "totalFen": 30000,
  "items": [
    {"clientItemNo": "WAGE-001", "payeeRef": "BEN-001", "amountFen": 10000},
    {"clientItemNo": "WAGE-002", "payeeRef": "BEN-002", "amountFen": 20000}
  ]
}
```

* 企业号取自已认证的身份。唯一约束为 (tenant_id, client_batch_no) 和 (tenant_id, client_item_no)，约定上游明细号跨批次唯一。相同业务重试要复用原明细号。指纹覆盖全部经济字段，忽略时间戳、nonce 和 traceId。
* Redis 短期拦截并发重复请求，过期、重启或不可用时仍靠数据库约束和原结果查询。重复提交不同内容返回 409。签名防重放与业务重试分开，重试需重新签名、换 nonce、保留业务号。
* 先限制同步提交的批量大小，例如 500 笔一批。5 万笔演练可以用 100 个批次。需要大文件时另设导入暂存、校验封批和断点续传，避免一个超大事务。
* 采用逐笔冻结、逐笔处理，允许部分成功。批次计数从唯一明细状态汇总，待查不计失败。若要求整批资金不足就全部拒绝，需改成整批预留再按明细核销，不能只在入口查询一次余额。

## 3. 主链路采用 RocketMQ 事务消息

1. payment 发送批次受理半消息。其本地事务写批次、明细及按消息业务键索引的事务决议。已提交则 Commit，已明确回滚则 Rollback，数据库不可用或状态未定则 Unknown。回查访问主库，核对原事务与业务唯一键。超过可回查窗口仍未投递的批次，由持久化扫描任务用原业务键补投。
2. 批次事件触发按明细分发。每条明细生成唯一待发任务，分发进度与任务在本地事务中保存。发送重复由消费幂等消化。MQ 消费者先持久化待处理状态，再由可恢复任务推进。禁止只写一行消费成功就丢掉后续工作。
3. payment 用 itemNo 调 ledger 建冻结。明确失败则结束，超时则按 itemNo 查冻结。只有确认冻结成功才能以稳定的 channelRequestNo 调渠道。渠道同键同内容返回同一结果，同键不同内容拒绝。
4. 渠道明确成功，通知 ledger 核销冻结并记账。明确拒绝才释放。回调和主动查单竞争时走版本条件更新，矛盾证据进入人工队列。账务确认后 payment 再标记成功。每个阶段都能用原业务号恢复。
5. ledger 同事务写入 outbox，异步发布付款入账、冲正完成、结算完成事件。payment 与 clearing 通过 inbox 去重、校验事件版本，不让迟到事件逆转终态。失败退避、死信告警、人工重放均保留业务标识。

事务消息覆盖的是生产端本地事务与消息可见性的最终一致性。渠道付款和消费端数据库依然需要各自的幂等与恢复机制。详见 [RocketMQ 事务消息](https://rocketmq.apache.org/zh/docs/featureBehavior/04transactionmessage/)。

### 状态与重试

| 明细当前状态 | 推进条件 | 超时或中断后的动作 |
| --- | --- | --- |
| ACCEPTED → HOLDING | 明细被领取 | 任务租约到期后重新领取 |
| HOLDING → HELD | 冻结成功 | 查冻结，余额不足明确失败 |
| HELD → SUBMITTED | 已保存渠道请求号 | 查原请求，渠道支持幂等时可同号重试 |
| SUBMITTED → UNKNOWN | 未获得终态 | 原号查单，保留冻结，超阈值人工介入 |
| SUBMITTED / UNKNOWN → POSTING | 明确已支付 | 查凭证或重试核销记账 |
| SUBMITTED / UNKNOWN → RELEASING | 明确未支付且已拒绝 | 查释放结果或重试释放 |
| POSTING → SUCCESS | 已取得凭证 | 不再发起支付，补发业务结果即可 |
| RELEASING → FAILED | 已确认解冻 | 不再发送付款 |

渠道模拟器需能按测试配置返回成功、拒绝、超时但已成功、重复回调、乱序回调、结算回执丢失。故障开关仅测试环境可用。

## 4. Seata TCC 独立实验

用行内转账做第二套可验证方案。实验部署将付款、收款分别置于两个独立账务分支，各自持有往来科目与本地平衡凭证。只在该实验里开启跨分支事务。

| 阶段 | 付款分支 | 收款分支 |
| --- | --- | --- |
| Try | 校验并冻结付款存款 | 校验账户状态并预留待入账记录，暂不可使用 |
| Confirm | 核销冻结，借付款存款、贷分支间应付 | 借分支间应收、贷收款存款 |
| Cancel | 释放尚未核销的冻结 | 取消尚未入账的预留 |

各分支将业务动作与分支状态放进同一本地事务，以 XID、分支号、操作和业务号防重。Cancel 先到需留下取消记录并拒绝迟到的 Try。重复 Confirm 不得二次入账。决定提交后某分支失败持续重试 Confirm 并告警，禁止擅自改判 Cancel。日终检查分支间应收与应付相等。保存协调器状态及两边凭证作为验收证据。

同一个外部付款流程不叠加两套协调机制。模拟外部渠道不承诺 TCC，不能把持续到 T+1 的查单放在全局事务中。参考 [Apache Seata TCC](https://seata.apache.org/zh-cn/docs/dev/mode/tcc-mode/)。

## 5. 内部命令与事件交接表

内部命令以 /internal/v1 为前缀，单独鉴权，仅限指定服务调用。查单返回原业务键、当前状态、结果引用、状态版本和更新时间。以下约定供各轮对接，正式实现时在所属模块维护接口契约并做消费者测试。

| 发起方 → 接收方 | 操作与唯一依据 | 结果与恢复 |
| --- | --- | --- |
| payment → ledger | POST /payment-holds，按 itemNo 冻结；POST /payment-holds/{itemNo}/consume 或 /release | GET /payment-holds/{itemNo}，核销与释放互斥，核销返回付款凭证 |
| payment → channel-mock | POST /payments，按 channelRequestNo 付款 | GET /payments/{channelRequestNo}，确认结果和签名回执；查无记录不能自动认定未付款 |
| channel-mock → payment | POST /channel-receipts，按 channel + receiptNo 去重 | 签名绑定原号和金额，重复成功回调只确认收到 |
| clearing → ledger | POST /day-cuts，按原业务日与目标日幂等 | 返回封存日、开放日、账务快照截止序号 |
| clearing → payment、ledger | GET /snapshots，按日期、快照版本、游标分页 | 返回总数、总额、摘要和只读明细引用 |
| clearing → ledger | POST /settlement-reservations，以 settlementNo 和付款凭证清单占用 | 大清单分块幂等占用，核实总额与清单摘要后才能封批 |
| clearing → channel-mock | POST /settlements，按 settlementNo 和封批摘要提交 | GET /settlements/{settlementNo}，查询签名回执 |
| clearing → ledger | POST /settlement-postings，按 settlementNo、成功回执和占用摘要核销 | 返回结算凭证，未确认外部结果前不能释放占用 |
| clearing → ledger | POST /reversals，按 originalJournalNo、审批号与证据引用 | 返回新凭证，按原单号查已处理结果 |

事件公共字段包括 eventId、eventType、schemaVersion、aggregateId、aggregateVersion、bizDate、occurredAt、traceId。载荷只携带所需业务引用、金额、币种和结果。批次受理及明细待付款由 payment 发出。付款已记账、已冲正、已结算由 ledger 发出。消费者收到版本缺口时查询权威结果，不盲目覆盖当前状态。

销户采用本地关户申请防止竞态。ledger 先把账户设为待销户并拒绝新冻结和入账，再由事务外的流程核对 payment 在途指令与 clearing 差错。未决事项存在则保持挂起或经审批撤回。取得核对结果后锁定账户复查版本与本地未结引用。迟到的外部证据应进差错台账，不得重新打开已销账户或直接补扣。
