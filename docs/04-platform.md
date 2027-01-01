# 安全与数据库专项任务规格

## 1. 身份、密钥和渠道报文

| 边界 | 实施要求 | 反向测试 |
| --- | --- | --- |
| 登录 | IAM 使用 Spring Security 与 BCrypt 保存密码散列，发短期令牌，服务校验签发者、受众、签名和有效期 | 过期、错误受众、伪造角色全部拒绝 |
| 网关 | Spring Cloud Gateway 做路由、限流、身份校验、清理外部伪造的内部身份头。Redis 按客户端和路由限流 | 同企业重试可查原结果，跨企业查询或直接访问内部指令失败 |
| 资源权限 | 服务按登录主体、客户、账户、角色和操作校验。访问资金命令时确认授权仍有效。查账、导出、复核各自授权 | 更换 accountId、batchNo、caseNo 不能越权，撤权后禁止继续操作 |
| 审计 | 记录操作者、授权依据、对象、动作、前后状态、时间、结果、traceId。业务审批历史只追加 | 拒绝、自审、失败重试均有记录，日志不含密码、令牌和原始卡号 |
| 模拟渠道 | HTTPS 加应用层签名，双向校验请求和回执，校验时间窗口和 nonce | 改 1 分、旧回执重放、错误密钥、不同业务号套用回执全部拒绝 |

### 国密的职责

* 用 Bouncy Castle 的成熟实现。SM3 做摘要，裸摘要不能验证发送者身份。渠道请求、响应及文件签名使用 SM3withSM2。签名和加密使用独立密钥对。项目自定义协议需明确版本、字符编码、签名用户标识、密文格式和签名编码。
* 每份需保密的报文使用新的随机 SM4 会话密钥，采用 SM4-GCM 加密，接收方 SM2 加密公钥封装会话密钥。签名覆盖版本、双方标识、密钥版本、请求号、时间戳、nonce、封装密钥、IV、密文与认证标签。约定固定字段顺序及长度编码，双方以相同字节验签。先校验身份与签名、防重放，再解密和校验业务归属。重放缓存不可用时拒绝需要防重放的发起命令，保留查单途径。
* 卡号、证件号入库采用独立的 SM4-GCM 存储密钥，保证同一密钥下 IV 唯一。保存密文、IV、认证标签、keyId 和掩码。关联数据绑定记录标识、实体和字段，防止密文串换。确需等值检索时使用单独密钥的 HMAC-SM3 索引，限制查询权限，记录等值泄露风险。
* 私钥和数据密钥不进入仓库、镜像、日志或普通业务表。开发使用受保护的外部密钥文件或密钥服务。轮换时新写用新版本、旧读按 keyId、分批迁移并做核对。保留验历史签名的公钥。禁止把测试密钥带到其他环境。

验收需提供双方独立进程的往返报文测试、签名篡改失败、密文认证失败、轮换前后可读、旧签名可验、审计脱敏检查。这里只验证项目实现，不据此宣称通过等保或商用密码合规认证。

参考 [RFC 8998 的算法说明与测试向量](https://www.rfc-editor.org/rfc/rfc8998.html)、[Bouncy Castle SM2Engine](https://downloads.bouncycastle.org/java/docs/bcprov-jdk18on-javadoc/org/bouncycastle/crypto/engines/SM2Engine.html)。应用层封装是本项目的模拟协议，和 RFC 中的 TLS 协议分开验收。

## 2. 分库分表与读写分离

**把原始分录和供查询的流水投影分开。** 先保证权威凭证、分录、余额和幂等在同一物理库提交。随后由账务事件构建可重建的账户流水表 account_flow，专门在这张流水表落地 ShardingSphere-JDBC。

1. 独立测试环境使用一主一从 MySQL，主实例上建立两个逻辑流水库，按 account_id 的稳定散列选库，库内按 biz_date 的 YYYYMM 分表。这个配置演示分库路由和复制，不代表两台主机的水平扩容。需要验证物理扩容时再为各分片配置独立主从。
2. 投影按 (account_id, biz_date, journal_no, line_no) 去重，记录事件进度与延迟。重复消费、乱序、重建后与权威分录逐户逐日逐笔比对。跨月冲正落当前月，引用原凭证号和原业务日。
3. 资金判断、查单、刚写后的强一致查询、对账快照、MQ 回查走主库。只有允许延迟的历史页面走从库，显示数据截止时间。复制延迟过大时切回主库或明确提示暂不可用。事务内显式使用 PRIMARY 策略。
4. 验证单户单月命中一张表、跨月命中指定月份、无账户条件的普通查询被限制。下月表提前创建并校验，缺表触发告警。全量核对使用单独的离线作业。记录路由日志、复制延迟和 EXPLAIN 前后对比，日志中隐藏参数。
5. 不在已有业务实例上直接开启复制或改动全局配置。先对独立测试实例完成备份、恢复和演练。对比 Seata 跨账务分支与只分片查询投影的成本。

参考 [ShardingSphere-JDBC 读写分离配置](https://shardingsphere.apache.org/document/current/en/user-manual/shardingsphere-jdbc/yaml-config/rules/readwrite-splitting/) 和 [InnoDB 索引锁与间隙锁](https://dev.mysql.com/doc/refman/8.4/en/innodb-locking.html)。

## 3. Oracle XE 专项

目标目录 sql/oracle/，由实施 Agent 在对应周创建。先确认 Docker 或独立 Oracle 环境可用，再以专用测试用户运行，记录镜像版本、字符集和脚本顺序。业务主链路不依赖 Oracle 在线。

| 计划文件 | 要求 |
| --- | --- |
| 01_schema.sql | 对账结果、日终汇总、运行记录、唯一约束及 Sequence |
| 02_recon_summary.sql | PL/SQL 过程按业务日和运行版本汇总，显式游标遍历各渠道和币种的聚合结果，使用 Sequence 分配汇总 ID |
| 03_fixture.sql | 导入与 MySQL 一致的基准及异常数据，另测空日和跨日 |
| 04_verify.sql | 对比各分类笔数、双方金额、差额，检查同版重跑和异常回滚 |

按日、渠道、币种、版本唯一。相同版本重复运行返回同一份业务结果。异常回滚至保存点，记录错误码和上下文后向调用方重新抛出，失败记录由调用方独立持久化。不能把异常吞掉后把任务标成功。对照 5 万笔样本核验 49,995 笔一致、7 笔差错及 10,100 分本地净多额。

### MySQL 与 Oracle 实战笔记

| 主题 | MySQL 8 | Oracle 实验要求 |
| --- | --- | --- |
| 字符和金额 | VARCHAR、BIGINT 分 | VARCHAR2 明确 CHAR 或 BYTE 语义，NUMBER(19,0) 增加应用范围检查 |
| 空值 | 空串与 NULL 分开，IFNULL 或 COALESCE | 零长度字符串按 NULL 处理，NVL 或 COALESCE，验证必填字段 |
| 主键 | AUTO_INCREMENT 或业务号 | Sequence.NEXTVAL，序号允许有空洞，不能据此判断漏单 |
| 分页 | ORDER BY 加稳定唯一键，LIMIT | 先排序再外层 ROWNUM，或使用 OFFSET/FETCH，比较并列值 |
| 锁 | 对比主键等值与范围扫描的 InnoDB 锁范围 | 用两会话演示 FOR UPDATE NOWAIT、WAIT 和 SKIP LOCKED，跳锁只用于可重试任务领取 |
| 日期 | DATE 与 DATETIME 分开 | DATE 可含时间，按日采用左闭右开区间，统一时区后再汇总 |

参考 Oracle 官方文档 [数据类型](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Data-Types.html)、[空值](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Nulls.html)、[NVL](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/NVL.html)、[Sequence](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/CREATE-SEQUENCE.html)、[ROWNUM](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/ROWNUM-Pseudocolumn.html) 和 [行锁等待](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/SELECT.html)。
