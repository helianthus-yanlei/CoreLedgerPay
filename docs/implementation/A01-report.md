# A01 账务内核与开户实施报告

- 任务编号：A01（账务内核与开户；只改 `bank-ledger`、`sql/mysql/ledger` 及本报告，另按负责人指令修正了 A00 报告）
- 实施角色：DeepSeek Harness（工程实施 Agent）
- 当前工程目录：`D:\java--files\Bank`（只在此目录实施）
- 报告时间：2027-01-01（Asia/Shanghai）
- 状态：**待 Codex 独立验收**。未进入 A02，未提交、未推送。

## 1. 结论摘要

- 在 `bank-ledger` 用 **MyBatis 3.0.5 + MySQL 8** 实现了 A01 范围：客户建档、零余额开户、查户/查余额、科目种子、内部复式记账、幂等指令、基础审计和版本化迁移。**没有任何任意记账/调账/改余额的 HTTP 接口**，记账只能经服务内 `InternalPostingService` 调用。
- 最终全仓 `mvn.cmd -B clean verify`（JDK 17.0.2，Maven 3.9.16，隔离临时 MySQL 8.4.11 测试库）：**退出码 0**，8 个 reactor 项全部 SUCCESS，**29 个测试全部通过（0 失败、0 错误、0 跳过）**，其中 `bank-ledger` **19 个**（A00 时 2 个）。
- 测试使用真实 MySQL 8（`mysql-connector-j 9.7.0`，依赖树无 H2），隔离临时实例 `127.0.0.1:13306`，独立 datadir，随机口令只存仓库外；**未读取、未改动、未输出任何现有业务库或用户凭证**。验证后临时实例与临时目录已删除，现有 3306 MySQL 服务 PID 保持 6868/8212、状态 Running。
- 独立 SQL 复核（最终一次全量测试后）：从零重放全部 `journal_entry` 与 `account.book_fen` 快照**差异 0 个账户**；失衡凭证 0、单条分录凭证 0；CNY 借贷各 362,200 分；运行账号对历史表的 UPDATE/DELETE 均被 MySQL 以 **1142** 拒绝。
- 未发现需要 Codex 裁决的架构偏离；存在若干需知悉的已知风险与未验证项，见第 12 节。

## 2. 基线、工作目录与外部同期变更

- A01 开始前基线：A00 骨架（8 个 reactor 项、12 个测试、无数据库）已通过 Codex 独立验收，验收记录见 `docs/agents/A00-review.md`。仓库已 `git init`（分支 `main`），**无提交、无远端**，所有文件为未跟踪状态（`git ls-files` 计数 0）。
- A01 开始时本机无运行中的 `java.exe`、18080–18085 无监听；现有 MySQL 服务 `MySQL`（3306，`D:\Mysql\my.ini`）处于 Running（PID 6868/8212），本轮始终未连接、未修改它。
- **外部同期变更（非本 Agent 改动，原样保留）**：`README.md`（04:04:20 更新状态为 A00 已验收/A01 实施中）与 `docs/agents/A00-review.md`（04:06:21 由 Codex 写入）。`docs/implementation/A00-report.md` 先由本 Agent 按负责人指令修正第 3、12 节并追加第 14 节，随后 Codex 在 04:06:21 复查并把第 14 节来源行更新为指向 `../agents/A00-review.md`（保留现状，未回退）。
- 未改动：根 `pom.xml`（修改时间仍为 2026/12/31 23:59:51）、`bank-gateway`、`bank-iam`、`bank-payment`、`bank-channel-mock`、`bank-clearing`、`bank-contracts`、`docs/00–05*.md`、`docs/agents/plan.md`、`docs/agents/A00-bootstrap.md`、`docs/implementation/A00-runbook.md`、`.gitignore`、`.editorconfig`。

## 3. 工具链与依赖版本（本轮实测）

```text
> java -version
openjdk version "17.0.2" 2022-01-18
OpenJDK Runtime Environment (build 17.0.2+8-86)
OpenJDK 64-Bit Server VM (build 17.0.2+8-86, mixed mode, sharing)

> mvn.cmd -version
Apache Maven 3.9.16 (2bdd9fddda4b155ebf8000e807eb73fd829a51d5)
Maven home: D:\soft\Maven\apache-maven-3.9.16
Java version: 17.0.2, vendor: Oracle Corporation, runtime: D:\soft\openjdk17

> D:\mysql\bin\mysqld.exe --version
D:\mysql\bin\mysqld.exe  Ver 8.4.11 for Win64 on x86_64 (MySQL Community Server - GPL)
```

`bank-ledger` 依赖变化（只改 `bank-ledger/pom.xml`，根 POM 未动）：

| 依赖 | 版本 | 说明 |
| --- | --- | --- |
| `org.mybatis.spring.boot:mybatis-spring-boot-starter` | 3.0.5（新增，模块内属性 `mybatis-spring-boot.version`） | 面向 Spring Boot 3.x；本地仓库原先没有，从现有 aliyun 镜像解析下载 |
| `org.mybatis:mybatis` / `org.mybatis:mybatis-spring` | 3.5.19 / 3.0.5（传递） | 来自 `mvn dependency:tree` |
| `org.springframework.boot:spring-boot-starter-jdbc` | 3.5.16（传递） | 提供 DataSource/HikariCP/事务管理 |
| `com.mysql:mysql-connector-j` | 9.7.0（`runtime`，Boot 3.5.16 管理版本） | 真实 MySQL 8 驱动 |
| 其余 | `spring-boot-starter-web`、`spring-boot-starter-actuator`、`spring-boot-starter-test`（test） | 沿用 A00 |

依赖树中**无 `com.h2database` / H2**，也没有 Redis、RocketMQ、Seata、Batch、XXL-Job、ShardingSphere、Oracle、Spring Cloud、国密等禁止构件；`bank-contracts` 与其余 5 个服务未改动、未新增依赖。测试使用的是真实 MySQL 8，不存在用 H2 冒充 MySQL 锁语义的问题。

## 4. 变更文件清单

本轮由本 Agent 变更/新增（全部在 `D:\java--files\Bank`）：

### 4.1 `bank-ledger`（非 target 文件共 63 个：修改 4、新增 58、未改 1）

修改的既有文件：

- `bank-ledger/pom.xml` — 加入 MyBatis starter、MySQL 驱动、模块属性
- `bank-ledger/src/main/resources/application.yml` — 数据源（环境变量占位、无口令默认值）、MyBatis 配置；保留端口/健康配置
- `bank-ledger/README.md` — A01 接口、内部记账、迁移/测试说明
- `bank-ledger/src/test/java/com/example/bank/ledger/LedgerApplicationTests.java` — 加 `@ActiveProfiles("test")`（真实 DB 上下文）

新增主代码（`bank-ledger/src/main/java/com/example/bank/ledger/`）：

- `api/`：`CustomerController`、`AccountController`、`ApiExceptionHandler`；`dto/`：`OpenCustomerRequest`、`OpenAccountRequest`、`CustomerResponse`、`AccountResponse`、`BalanceResponse`、`ErrorResponse`
- `config/LedgerConfiguration.java`（`@MapperScan("com.example.bank.ledger.repository")` + `Clock` bean）
- `domain/`：`CustomerType`、`EntrySide`、`AmountLimits`、`LedgerException`
- `posting/`：`InternalPostingService`、`InternalPostingCommand`、`InternalPostingLine`、`InternalPostingResult`、`PostedEntry`
- `service/`：`CustomerService`、`AccountService`、`AuditService`；`command/`：`OpenCustomerCommand`、`OpenAccountCommand`、`OpenInternalAccountCommand`
- `support/`：`Digests`、`JdbcErrors`、`RequestIds`
- `repository/`：8 个 Mapper 接口（`CustomerMapper`、`AccountMapper`、`SubjectMapper`、`LedgerCommandMapper`、`JournalMapper`、`JournalEntryMapper`、`AuditLogMapper`、`AccountEventMapper`）与 `entity/` 下 8 个 POJO

新增资源：

- `bank-ledger/src/main/resources/mapper/`：8 个 MyBatis XML（与上述 Mapper 一一对应，含 `SELECT ... ORDER BY account_id FOR UPDATE` 锁定读）

新增测试：

- `src/test/java/com/example/bank/ledger/AccountOpeningIntegrationTest.java`（7）
- `src/test/java/com/example/bank/ledger/InternalPostingServiceTest.java`（5）
- `src/test/java/com/example/bank/ledger/PostingRollbackTest.java`（2）
- `src/test/java/com/example/bank/ledger/LedgerReplayAndPermissionTest.java`（3）
- `src/test/java/com/example/bank/ledger/support/TestFixtures.java`
- `src/test/resources/application-test.yml`（从 `BANK_LEDGER_TEST_DB_URL/USER/PASSWORD` 读取，无硬编码口令）

### 4.2 `sql/mysql/ledger`（新增 5 个文件）

- `V1__init_ledger_schema.sql` — 8 张表、唯一约束、外键、CHECK
- `V2__seed_subjects.sql` — 5 个科目种子
- `runtime-grants.sql` — 运行时账号最小权限（不含口令）
- `test-mysql.ps1` — 隔离临时 MySQL 8 测试实例管理脚本（init/start/reset/stop/status）
- `README.md` — 迁移顺序、权限说明、测试库初始化步骤

### 4.3 文档

- `docs/implementation/A00-report.md` — 按负责人指令修正：第 3 节改为 5 个 MVC 服务 + 1 个 WebFlux 网关；第 12 节复现路径改为 `D:\java--files\Bank`（历史执行路径保留在前文）；新增第 14 节转录 Codex 验收结论及来源（来源行随后由 Codex 更新为链接 `../agents/A00-review.md`）
- `docs/implementation/A01-report.md` — 本报告

## 5. 数据库迁移与权限（MySQL 8）

### 5.1 表（`V1__init_ledger_schema.sql`，InnoDB / utf8mb4）

| 表 | 关键约束与用途 |
| --- | --- |
| `subject` | PK `subject_code`；CHECK `category IN (ASSET,LIABILITY)`、`normal_side IN (DEBIT,CREDIT)`、`status`；科目 |
| `customer` | PK `customer_id`；**UNIQUE `uk_customer_credential(customer_type, credential_lookup)`**；`credential_lookup = SHA-256(customerType｜credentialRef)`；只存合成证件引用；CHECK 类型/状态 |
| `account` | PK `account_id`；**UNIQUE `uk_account_no`**；FK 到 customer/subject；CHECK：`owner_type=CUSTOMER` 必有 `customer_id`、`BANK` 必为空；`currency='CNY'`；`book_fen >= 0`；`0 <= frozen_fen <= book_fen`；`normal_side`、`status` 枚举；含 `version` |
| `account_event` | PK 自增 `event_id`；开户事件（`OPENED`，前/后状态、操作人、原因、时间）；只追加 |
| `ledger_command` | PK `(client_id, action, biz_no)`；`request_digest`（SHA-256 规范化指纹）、`result_ref` |
| `journal` | PK `journal_no`；`biz_date`、`journal_type`、`biz_no`、`client_id`、`trace_id`、`recorded_at`；凭证头，只追加 |
| `journal_entry` | PK `(journal_no, line_no)`；FK 到 `journal`；CHECK `side IN (DEBIT,CREDIT)`、`amount_fen > 0`（恒正）、`sign IN (1,-1)`；索引 `(account_id, biz_date, journal_no, line_no)`；分录，只追加 |
| `audit_log` | PK 自增 `audit_id`；`entity_type/entity_id/action/actor/trace_id/biz_no/detail/created_at`；只追加 |

### 5.2 科目种子（`V2__seed_subjects.sql`，来自 docs/00-core.md 第 3 节、docs/01-ledger.md 第 1 节）

| 科目 | 名称 | 类别 | 余额方向 |
| --- | --- | --- | --- |
| 1001 | 库存现金 | ASSET | DEBIT |
| 1002 | 清算资金 | ASSET | DEBIT |
| 2001 | 个人活期存款 | LIABILITY | CREDIT |
| 2002 | 企业活期存款 | LIABILITY | CREDIT |
| 2101 | 待清算应付 | LIABILITY | CREDIT |

### 5.3 运行时最小权限（`runtime-grants.sql`，实测 `SHOW GRANTS FOR 'bank_ledger_app'@'127.0.0.1'`）

```text
GRANT USAGE ON *.* TO `bank_ledger_app`@`127.0.0.1`
GRANT SELECT, INSERT ON `bank_ledger_test`.`account_event` TO `bank_ledger_app`@`127.0.0.1`
GRANT SELECT, INSERT, UPDATE ON `bank_ledger_test`.`account` TO `bank_ledger_app`@`127.0.0.1`
GRANT SELECT, INSERT ON `bank_ledger_test`.`audit_log` TO `bank_ledger_app`@`127.0.0.1`
GRANT SELECT, INSERT ON `bank_ledger_test`.`customer` TO `bank_ledger_app`@`127.0.0.1`
GRANT SELECT, INSERT ON `bank_ledger_test`.`journal_entry` TO `bank_ledger_app`@`127.0.0.1`
GRANT SELECT, INSERT ON `bank_ledger_test`.`journal` TO `bank_ledger_app`@`127.0.0.1`
GRANT SELECT, INSERT, UPDATE ON `bank_ledger_test`.`ledger_command` TO `bank_ledger_app`@`127.0.0.1`
GRANT SELECT ON `bank_ledger_test`.`subject` TO `bank_ledger_app`@`127.0.0.1`
```

`runtime-grants.sql` 对部署 schema `bank_ledger` 给出同样权限清单（不含口令，账号由 DBA 创建；口令通过环境变量 `BANK_LEDGER_DB_PASSWORD` 提供）。历史表 `journal`、`journal_entry`、`audit_log`、`account_event` **只有 SELECT、INSERT**。

### 5.4 专用测试库与环境变量

- 测试库：`bank_ledger_test`（脚本强制 schema 名以 `_test` 结尾；端口不能是 3306）。
- 应用连接（`application.yml`）：`BANK_LEDGER_DB_URL`、`BANK_LEDGER_DB_USER`（默认 `bank_ledger_app`）、`BANK_LEDGER_DB_PASSWORD`（默认空，无硬编码口令）。
- 测试连接（`application-test.yml`）：`BANK_LEDGER_TEST_DB_URL`、`BANK_LEDGER_TEST_DB_USER`、`BANK_LEDGER_TEST_DB_PASSWORD`，由仓库外 `%TEMP%\bank-ledger-test-mysql\test-db.env.ps1` 提供。
- 临时实例：`test-mysql.ps1` 使用 `--no-defaults`、独立 datadir（默认 `%TEMP%\bank-ledger-test-mysql\data`）、`--port 13306 --bind-address 127.0.0.1 --mysqlx=0 --skip-log-bin`，首次初始化生成随机口令（root 口令只写 `<BaseDir>\admin.pw`，应用/迁移账号口令只写 `<BaseDir>\test-db.env.ps1`，均在仓库外）。

## 6. 接口与契约（A01 实现范围）

### 6.1 HTTP 接口（前缀 `/v1`）

| 方法/路径 | 请求 | 成功响应 | 说明 |
| --- | --- | --- | --- |
| `POST /v1/customers` | `customerType`、`credentialRef`、`requestNo` | 200 `{customerId, customerType, status, replayed, createdAt}` | 不回显证件引用；同 `requestNo` 同内容重放 `replayed=true` 返回原客户；同 `requestNo` 不同内容 409；同类型同证件不同 `requestNo` 复用原客户（不重复建档） |
| `GET /v1/customers/{customerId}` | — | 200 同上（`replayed=false`） | 不存在 404 `CUSTOMER_NOT_FOUND` |
| `POST /v1/accounts` | `customerId`、`productCode`、`currency`、`requestNo` | 200 `{accountId, accountNo, ownerType, customerId, productCode, currency, subjectCode, normalSide, bookFen, frozenFen, availableFen, status, version, replayed, createdAt}` | 零余额开户（`bookFen=frozenFen=availableFen=0`，`status=ACTIVE`）；个人→2001、企业→2002（负债类，贷增借减）；`productCode` 仅 `DEMAND_CNY`、`currency` 仅 `CNY`；写 `account_event(OPENED)` 与审计；幂等规则同上 |
| `GET /v1/accounts/{accountId}` | — | 200 账户当前态 | 不存在 404 `ACCOUNT_NOT_FOUND` |
| `GET /v1/accounts/{accountId}/balance` | — | 200 `{accountId, currency, bookFen, frozenFen, availableFen, queriedAt}` | `availableFen = bookFen − frozenFen`；`queriedAt` 为带偏移时间 |

- 请求头：`X-Client-Id`（可选，缺省 `default-client`，参与幂等键；A04 接入鉴权后由身份替代）；`X-Trace-Id`（可选，缺省自动生成；合法字符 `[A-Za-z0-9._-]{1,64}`）。
- 错误体统一 `{code, message, traceId, bizNo, retryable}`。业务码：400 `INVALID_REQUEST` / `AMOUNT_OUT_OF_RANGE`；404 `CUSTOMER_NOT_FOUND` / `ACCOUNT_NOT_FOUND`；409 `IDEMPOTENCY_CONFLICT` / `IDEMPOTENCY_CONTENTION`（可重试）；422 `JOURNAL_UNBALANCED` / `INSUFFICIENT_FUNDS` / `ACCOUNT_NOT_ACTIVE` / `CUSTOMER_NOT_ACTIVE` / `SUBJECT_NOT_AVAILABLE` / `BALANCE_OUT_OF_RANGE`。
- **不存在任意记账接口**：`POST /v1/journals`、`POST /v1/postings`、`POST /v1/accounts/{id}/entries`、`POST /v1/accounts/{id}/postings` 实测 404；`PUT /v1/accounts/{id}` 实测 **405 Method Not Allowed**（该路径只映射 GET）。测试 `noArbitraryPostingHttpEndpointIsExposed` 覆盖。

### 6.2 内部记账能力（仅 Spring 服务调用，无 HTTP 映射）

- `InternalPostingService#postInternal(InternalPostingCommand)`：`clientId`、`bizNo`、`bizDate`、`journalType`、`traceId`、`lines[{accountId, side, amountFen, currency}]`。
- `AccountService#openInternalAccount(OpenInternalAccountCommand)`：开立银行内部科目账户（`owner_type=BANK`，`product_code=BANK_INTERNAL`，零余额），用于 1002 清算资金等内部对应方；经 HTTP 无法创建。
- 返回 `InternalPostingResult{journalNo, bizNo, journalType, bizDate, traceId, recordedAt, replayed, entries[lineNo, accountId, side, amountFen, sign, currency]}`。

### 6.3 校验与记账规则（实现即约束）

- 每条分录金额必须 `> 0` 且 `<= AmountLimits.MAX_AMOUNT_FEN`（10^18 分）；借/贷合计与账户余额变动使用 `Math.addExact` 防溢出；凭证至少 2 条分录；`side` 仅 `DEBIT/CREDIT`；A01 仅 `CNY`。
- 凭证按币种汇总平衡：借方合计必须等于贷方合计且大于 0，否则 422 `JOURNAL_UNBALANCED`。
- 余额方向：分录方向与账户 `normal_side` 一致则增加，否则减少；`newBook < 0` 拒绝 422 `INSUFFICIENT_FUNDS`（例如借记客户存款超过其账面余额）。
- 一次记账在一个本地事务内：插入 `ledger_command` → `SELECT ... ORDER BY account_id FOR UPDATE` 按 `account_id` 升序锁定账户 → 校验状态/币种并汇总变动 → `UPDATE account SET book_fen=?, version=version+1 WHERE account_id=? AND version=?`（断言影响 1 行）→ 插入 `journal` → 逐条插入 `journal_entry`（`line_no` 递增，`sign=1`）→ 回填 `ledger_command.result_ref` → 写 `audit_log(JOURNAL_POSTED)`。任一步失败整个事务回滚。
- 幂等：`ledger_command` 唯一键 `(client_id, action, biz_no)`，`action` 为 `CUSTOMER_OPEN`、`ACCOUNT_OPEN`、`INTERNAL_ACCOUNT_OPEN`、`INTERNAL_POST`；`request_digest = SHA-256(规范化内容)`（忽略 traceId；记账指纹含 bizDate、journalType 与按 `accountId:side:amountFen:currency` 排序后的全部分录）。相同指纹重放返回原结果（`replayed=true`）并写 `audit_log(IDEMPOTENT_REPLAY)`；不同指纹 409 `IDEMPOTENCY_CONFLICT`，在回滚后的新事务中写 `audit_log(IDEMPOTENCY_CONFLICT)` 留痕。并发依赖 MySQL 唯一约束：后到事务插入 `ledger_command` 阻塞至先到者提交，冲突后回滚、重新读取已提交指令并判定重放/冲突。未引入 Redis。
- 审计：`CUSTOMER_CREATED`、`CUSTOMER_REUSED`、`ACCOUNT_OPENED`、`INTERNAL_ACCOUNT_OPENED`、`JOURNAL_POSTED`、`IDEMPOTENT_REPLAY`、`IDEMPOTENCY_CONFLICT`；`detail` 只写业务摘要（如 `type=…;entries=…`），不写证件引用。

## 7. 测试结果

### 7.1 最终命令与退出码

| 命令（仓库根目录，JDK 17.0.2，已加载仓库外测试库环境变量） | 退出码 | 结果 |
| --- | --- | --- |
| `mvn.cmd -B -pl bank-ledger -am verify` | **0** | bank-ledger 19 个测试全过（`ledger-verify-4.log`） |
| `mvn.cmd -B clean verify`（重置 schema 后） | **0** | 8 项 SUCCESS；29 个测试全过（`full-verify.log`） |
| 最终版脚本从零 `test-mysql.ps1 -Action init`（7.2 秒，退出码 0）后 `mvn.cmd -B clean verify` | **0** | 8 项 SUCCESS；29 个测试全过；总耗时 47.036 秒（`full-verify-final.log`） |

最终一次全仓构建的 reactor 摘要（`full-verify-final.log`）：

```text
[INFO] Reactor Summary for bank-parent 0.1.0-SNAPSHOT:
[INFO] bank-parent ........................................ SUCCESS [  0.135 s]
[INFO] bank-contracts ..................................... SUCCESS [  1.180 s]
[INFO] bank-gateway ....................................... SUCCESS [  9.302 s]
[INFO] bank-iam ........................................... SUCCESS [  5.867 s]
[INFO] bank-ledger ........................................ SUCCESS [ 12.383 s]
[INFO] bank-payment ....................................... SUCCESS [  6.134 s]
[INFO] bank-channel-mock .................................. SUCCESS [  5.816 s]
[INFO] bank-clearing ...................................... SUCCESS [  5.882 s]
[INFO] BUILD SUCCESS
[INFO] Total time:  47.036 s
[INFO] Finished at: 2027-01-01T04:26:25+08:00
```

### 7.2 各模块测试计数（最终全仓运行，0 失败、0 错误、0 跳过）

| 模块 | 测试类（测试数 / 耗时） | 合计 |
| --- | --- | ---: |
| bank-gateway | `GatewayApplicationTests`（2） | 2 |
| bank-iam | `IamApplicationTests`（2） | 2 |
| **bank-ledger** | `AccountOpeningIntegrationTest` 7（5.749 s）、`InternalPostingServiceTest` 5（0.828 s）、`LedgerApplicationTests` 2（0.092 s）、`LedgerReplayAndPermissionTest` 3（0.157 s）、`PostingRollbackTest` 2（1.250 s） | **19** |
| bank-payment | `PaymentApplicationTests`（2） | 2 |
| bank-channel-mock | `ChannelMockApplicationTests`（2） | 2 |
| bank-clearing | `ClearingApplicationTests`（2） | 2 |
| **合计** | | **29** |

### 7.3 `bank-ledger` 测试明细（19 个，全部真实 MySQL 8 + 真实 Spring 上下文；HTTP 用例为随机端口真实 HTTP）

`AccountOpeningIntegrationTest`（7）：

- `openCustomerIsIdempotentAndSameCredentialIsReusedAcrossRequestNos` — 同 `requestNo` 同内容重放返回同一客户且 `replayed=true`；不同 `requestNo` 同证件复用同一客户；独立 SQL 校验按 `SHA2(CONCAT('PERSONAL|', ?), 256)` 只有 1 份客户档案、2 条指令、审计 `CUSTOMER_CREATED=1 / CUSTOMER_REUSED=1 / IDEMPOTENT_REPLAY=1`。
- `sameRequestNoWithDifferentPayloadIsRejectedAndAudited` — 同业务号换证件 → 409 `IDEMPOTENCY_CONFLICT`（bizNo/traceId/retryable 正确），原客户未被改写、新证件未建档，`audit_log(IDEMPOTENCY_CONFLICT)=1`，原内容重放仍成功。
- `invalidCustomerRequestsAreRejectedWith400` — 非法 `customerType`、空 `credentialRef`、非法 `requestNo`、含空白/特殊字符的凭证引用均 400，无数据落库。
- `openAccountCreatesZeroBalanceAccountAndIsIdempotent` — 开户返回合成账号 `62` + 16 位数字、科目 2001、CREDIT、账面/冻结/可用均 0、版本 0；重放返回同一 `accountId/accountNo` 且 `replayed=true`；只有 1 个账户、1 条 `OPENED` 事件、1 条 `ACCOUNT_OPENED` 审计、1 条指令；真实 HTTP 查户/查余额/查客户成功，`queriedAt` 带时区偏移。
- `corporateAccountUsesCorporateSubjectAndInvalidInputsAreRejected` — 企业账户科目 2002；未知客户 404 `CUSTOMER_NOT_FOUND`；`productCode=SAVING`、`currency=USD` → 400；同 `requestNo` 换客户 → 409 且第二客户无账户；未知账户/余额 404 `ACCOUNT_NOT_FOUND`；未知客户查询 404 `CUSTOMER_NOT_FOUND`。
- `noArbitraryPostingHttpEndpointIsExposed` — `POST /v1/journals`、`POST /v1/postings`、`POST /v1/accounts/ACC-x/entries`、`POST /v1/accounts/ACC-x/postings` → 404；`PUT /v1/accounts/ACC-x` → 405。
- `concurrentSameAccountRequestCreatesExactlyOneAccount` — 8 线程栅栏同时 POST 同一开户请求：8 个均 200、同一 `accountId`、`replayed=false` 恰 1 个、`true` 7 个；数据库中该客户只有 1 个账户、1 条 `OPENED` 事件、1 条 `ACCOUNT_OPEN` 指令。

`InternalPostingServiceTest`（5）：

- `balancedPostingUpdatesBalancesAndWritesJournalAndEntries` — 借 1002 清算资金 100000 / 贷 2002 企业存款 100000：两账户账面/可用各 +100000、冻结 0、版本 1；凭证头与两条分录（line 1 DEBIT / line 2 CREDIT、`amount_fen>0`、`sign=1`、CNY）独立 SQL 核对；同内容重放返回同凭证 `replayed=true`、版本不变、凭证与分录数不变、`JOURNAL_POSTED=1`、`IDEMPOTENT_REPLAY=1`；再借企业存款 30000 / 贷清算资金 30000 → 两账户各 70000、版本 2。
- `unbalancedZeroNegativeAndOutOfRangeAmountsAreRejectedWithoutSideEffects` — 借 100 贷 99 → 422 `JOURNAL_UNBALANCED`；金额 0、负数、`MAX_AMOUNT_FEN+1`、`Long.MAX_VALUE` → 400 `AMOUNT_OUT_OF_RANGE`；10+10 条 `MAX_AMOUNT_FEN` 合计溢出 → 400 `AMOUNT_OUT_OF_RANGE`；单条分录/非法方向 → 400 `INVALID_REQUEST`；未知账户 → 404 `ACCOUNT_NOT_FOUND`（事务回滚）；以上全部 0 余额、0 版本、无凭证、无分录、无幂等指令、无 `JOURNAL_POSTED` 审计。
- `insufficientFundsIsRejectedAndLeavesNoTrace` — 客户账面 0 时借记 500 → 422 `INSUFFICIENT_FUNDS` 且无痕；入金 100 后借记 101 → 422，余额保持 100、版本仍 1；借记 100 成功归零、版本 2。
- `sameBizNoWithDifferentContentIsRejectedAndAuditedWhileSameContentReplays` — 同一 `bizNo` 金额 500 已入账后，同 `bizNo` 金额 499 → 409 `IDEMPOTENCY_CONFLICT`；余额/版本不变、凭证数 1、分录数 2、`ledger_command.result_ref` 仍为原凭证、`audit_log(INTERNAL_POST:…)IDEMPOTENCY_CONFLICT=1`、`JOURNAL_POSTED=1`；原内容（500）重放返回原凭证 `replayed=true`。
- `concurrentSameBizNoProducesExactlyOneJournalAndOneBalanceUpdate` — 8 线程栅栏同时提交同一 `bizNo`：全部成功、同一 `journalNo`、`replayed=false` 恰 1 个、`true` 7 个；两账户各 500、版本各 1、`journal=1`、`journal_entry=2`、`ledger_command=1`、`JOURNAL_POSTED=1`、`IDEMPOTENT_REPLAY=7`。

`PostingRollbackTest`（2，对 MyBatis Mapper 做 `@MockitoSpyBean` 注入真实事务中途故障）：

- `failureAfterAccountUpdatesRollsBackBalancesJournalEntriesCommandAndAudit` — 账户余额更新已执行后写凭证头抛异常：余额 0、版本 0、无 `journal`/`journal_entry`/`ledger_command`/`JOURNAL_POSTED` 审计；故障解除后同一业务号重试成功（`replayed=false`、余额 100000、凭证 1、分录 2）。
- `failureWhileWritingSecondEntryRollsBackJournalAndBalances` — 余额与凭证头已写入后写分录抛异常：凭证头一并回滚（`journal=0`）、余额/版本 0、无分录/指令/审计。

`LedgerReplayAndPermissionTest`（3）：

- `subjectsAreSeededWithExpectedSides` — 5 个科目代码、余额方向（1001/1002 DEBIT；2001/2002/2101 CREDIT）、状态 ACTIVE。
- `independentReplayFromEntriesMatchesAccountSnapshots` — 以运行账号 `bank_ledger_app` 直读表：入金 100000 后分两笔扣回 25000、5000 → 清算资金与企业存款快照各 70000；按币种汇总全库已提交分录借方合计==贷方合计且为正；**不调用记账服务，从零逐条重放全部 `journal_entry`（按 `normal_side` 加减）与全库每个 `account.book_fen` 快照逐账户相等**；无负余额、每张凭证 ≥2 条分录、每凭证按币种借贷平衡。
- `historyTablesRejectUpdateAndDeleteForRuntimeAccount` — 运行账号对 `journal_entry`、`journal`、`audit_log`、`account_event` 各执行 UPDATE 与 DELETE 共 8 条语句，全部抛 `DataAccessException` 且 MySQL 错误码 **1142**；`UPDATE account SET version = version` 被允许（1 行），历史分录数不变。

`LedgerApplicationTests`（2）：沿用 A00 的随机端口真实 HTTP 健康检查（`/actuator/health` 200 且仅 `status=UP`；`/actuator/env` 404），现使用 `test` profile 连接真实测试库。

### 7.4 测试开发过程中的失败与修正（如实记录，最终无跳过/无禁用）

1. 首次 `-pl bank-ledger -am verify` 在 **testCompile 阶段失败（退出码 1，未运行任何测试）**：测试代码缺少 `TestFixtures.postFunding` 静态导入、`auditCount` 参数个数不匹配、`JdbcTemplate.query` 的 void lambda 重载歧义。修正测试代码后编译通过。
2. 第二次运行失败（退出码 1，19 个测试中 5 失败 + 13 错误）：生成的测试库 JDBC URL 被 PowerShell 把 `$Schema?connectionTimeZone` 解析成未定义变量，所有 DB 用例连接失败；以及 `PUT /v1/accounts/ACC-x` 实际返回 405 而测试预期 404。修正 `test-mysql.ps1` 为 `${Schema}` 并重置测试实例；把该断言改为 405（其余 4 个 POST 路径仍断言 404）。**未删除、未跳过、未禁用任何测试，未放宽业务校验**。
3. 之后 `ledger-verify-4`、`full-verify`、最终 `full-verify-final` 均退出码 0、全部通过。

## 8. 独立 SQL 证据（来自最终一次 `full-verify-final` 之后的隔离测试库，非测试断言）

运行身份：`CURRENT_USER() = bank_ledger_app@127.0.0.1`，`DATABASE() = bank_ledger_test`。

测试数据行数（全部为随机合成的 `SIM-` 标识，不含真实信息）：

| 表 | 行数 |
| --- | ---: |
| subject | 5 |
| customer | 15 |
| account | 22 |
| account_event | 22 |
| ledger_command | 49 |
| journal | 11 |
| journal_entry | 22 |
| audit_log | 71 |

独立复核（运行账号只读 SQL）：

```text
replay_mismatch_accounts = 0      -- 从零重放全部 journal_entry 与每个 account.book_fen 快照不一致的账户数
unbalanced_journals      = 0      -- 按 (journal_no, currency) 借贷合计不等或 <=0 的凭证数
thin_journals            = 0      -- 分录数 < 2 的凭证数
CNY DEBIT  total_fen = 362200 (11 条)
CNY CREDIT total_fen = 362200 (11 条)
```

历史表写权限（运行账号直接执行，MySQL 客户端原文）：

```text
ERROR 1142 (42000) at line 1: UPDATE command denied to user 'bank_ledger_app'@'localhost' for table 'journal_entry'
ERROR 1142 (42000) at line 1: DELETE command denied to user 'bank_ledger_app'@'localhost' for table 'journal'
ERROR 1142 (42000) at line 1: UPDATE command denied to user 'bank_ledger_app'@'localhost' for table 'audit_log'
```

（另一次同轮验证中 `UPDATE account SET version = version WHERE …` 成功执行、无报错，说明可变当前态可更新；MySQL 显示的 login host 为 `localhost`，授权账号为 `bank_ledger_app@127.0.0.1`，`CURRENT_USER()` 已确认匹配。）

## 9. 范围、依赖与敏感信息检查

- 变更文件只在 `bank-ledger/`（63 个非 target 文件）、`sql/mysql/ledger/`（5 个）、`docs/implementation/A00-report.md`（按指令勘误）与本报告；根 POM 及其他 6 个模块、设计文档均未改动（修改时间核对）。
- 敏感信息：对新建/修改的源码、POM、YAML、SQL、脚本、README 做模式扫描（硬编码 `password:`、`IDENTIFIED BY '<随机串>'`、`BANK_LEDGER_*_PASSWORD = '<值>'`、`BEGIN … PRIVATE KEY` 等）**无命中**；仓库内无 `.env/.pw/.key/.pem/.p12/.jks` 文件。临时 MySQL 实例的口令是随机生成的测试专用口令，只保存在仓库外 `%TEMP%\bank-ledger-test-mysql\`，实例与临时目录已删除。未读取、未输出任何已有 MySQL 业务库、系统账号或用户凭证；未修改系统环境变量、`settings.xml`、执行策略或全局 MySQL 配置。
- 测试标识全部为合成：`SIM-…`、`it-client`、`trace-…`、`REQ-…`、`BIZ-…`；API 不回显 `credentialRef`；审计不写证件引用。
- `git status --short --untracked-files=all`：本报告写入前 111 条未跟踪记录，其中 `target/` 条目 **0**；无提交（`git rev-list --all --count` 为 0）、无远端、未推送。

## 10. 清理与残留状态

- 临时 MySQL 8 实例已通过 `test-mysql.ps1 -Action stop` 停止，`%TEMP%\bank-ledger-test-mysql`（含独立 datadir、随机口令文件）已删除；13306 无监听；无 `--no-defaults` 临时 mysqld 进程；先前的 `D:\DeepSeekWork\bank-a01-mysql` 手工临时目录也已删除。
- 现有 MySQL 服务：停止前后 PID 均为 6868/8212，`MySQL` 服务 Running，3306 正常监听；全程未连接、未修改。
- 本轮 `java.exe` 残留进程 0；18080–18085 无监听。
- 构建产物在各模块 `target/`（已 `.gitignore`）；本轮原始日志在仓库外 `D:\DeepSeekWork\bank-a01-logs\`（`compile.log`、`ledger-verify-1..4.log`、`full-verify.log`、`full-verify-final.log`、`ledger-dependency-tree.log`），不是交付物。

## 11. 复现命令

```powershell
Set-Location 'D:\java--files\Bank'
$env:JAVA_HOME = 'D:\soft\openjdk17'
$env:Path = "$env:JAVA_HOME\bin;D:\soft\Maven\apache-maven-3.9.16\bin;$env:Path"

# 1) 隔离临时 MySQL 8 测试实例 + 测试 schema/迁移/授权（仓库外临时目录；首次生成随机口令）
powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action init

# 2) 加载测试连接环境变量（执行策略禁止点源脚本时用 Invoke-Expression，不改系统策略）
Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-ledger-test-mysql\test-db.env.ps1")

# 3) 模块 verify 与全仓回归（JDK 17）
mvn.cmd -B -pl bank-ledger -am verify
mvn.cmd -B clean verify

# 4) 停止并清理临时实例（可选：删除 %TEMP%\bank-ledger-test-mysql）
powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action stop
Remove-Item -Recurse -Force "$env:TEMP\bank-ledger-test-mysql"
```

`sql/mysql/ledger/README.md` 另给出面向部署 schema `bank_ledger` 的迁移执行顺序与 DBA 建号/授权步骤（不含口令）。

## 12. 偏离项、已知风险、未验证项与未解决问题

### 偏离项

- 无架构或范围偏离。任务卡内的实现取舍：
  1. 内部记账只作为服务内能力（`InternalPostingService`、`AccountService#openInternalAccount`），不暴露 HTTP；这符合“禁止暴露任意记账接口”。
  2. A01 仅支持 `CNY` 与 `DEMAND_CNY`（`account.currency` 有 CHECK `='CNY'`），多币种留给后续任务新增迁移。
  3. 单条分录金额上限 `AmountLimits.MAX_AMOUNT_FEN = 10^18 分` 为本项目内部安全边界（防止 long 溢出），非任务书指定数值；若后续业务上限不同，调整常量并补测试。
  4. 幂等键中的 `clientId` 暂时来自可选请求头 `X-Client-Id`（缺省 `default-client`），A04 接入鉴权后由认证主体替代；A01 尚无鉴权，属于已知过渡态。
  5. 测试 profile 通过仓库外环境变量提供连接；未设置变量时上下文启动失败（预期，提示先初始化测试库），没有为通过测试而内置 H2 或默认口令。

### 已知风险

- 并发控制当前依赖 MySQL 唯一约束 + 持久化幂等指令 + 账户行 `FOR UPDATE` 升序锁定；A01 只测了 8 线程同号并发（单实例、单库），**未做** 100 并发、异号竞争、反向并发、死锁重试与锁等待压测（A03 范围）。
- 幂等冲突依赖 SQL 异常消息中的约束名（`uk_customer_credential`、`uk_account_no`、主键）识别；更换数据库或改写约束名时需同步调整测试与常量字符串。
- `PostingRollbackTest` 使用 `@MockitoSpyBean` 对 MyBatis Mapper 注入异常来模拟“扣方更新后失败”，是测试态故障注入，不改变生产代码路径；真实数据库死锁/连接中断回滚未在 A01 演练。
- 请求头 `X-Client-Id` 未经认证即可被调用方指定（A01 无鉴权），他人可冒用 clientId 影响幂等键作用域；A04 必须替换为认证主体。
- 账号/客户号使用 UUID、合成账号 `62`+16 位随机数字，碰撞由唯一约束+重试兜底；未做大规模生成统计。

### 未验证项

1. 部署环境 MySQL 8.0（非 8.4）上的 DDL/CHECK/权限语句未实测；A01 只在 MySQL 8.4.11 上运行。
2. 未在 Linux/macOS 上运行脚本或测试（`test-mysql.ps1` 为 Windows PowerShell 5.1 实测）。
3. 未对 `bank-ledger` 打包 jar 以真实 MySQL 启动做 HTTP 冒烟（A01 通过随机端口真实上下文 + 真实 HTTP 测试覆盖；`mvn verify` 生成了可执行 jar 但本轮未单独 `java -jar` 启动验证）。
4. 未做性能/容量测试、慢 SQL/执行计划分析、长事务/锁超时配置验证。
5. 未实现、也未验证：柜面现金、冻结、转账、销户、冲正、支付、对账、鉴权、国密、消息、分库分表、Oracle（均属后续任务）。
6. 历史表“运行账号只授 SELECT/INSERT”通过 MySQL 权限拒绝验证（1142）；DBA 建号与授权脚本在真实部署库上的执行由部署方完成，未在本轮以 `bank_ledger` schema 实测迁移（仅以 `bank_ledger_test` 等价执行）。

### 未解决问题

- 无阻塞问题，无需 Codex 裁决的架构调整。
- 两个环境事实供后续轮次知悉：本机 PowerShell 执行策略为 Restricted（脚本需 `powershell.exe -ExecutionPolicy Bypass -File …` 调用，加载环境变量用 `Invoke-Expression`）；本机存在大小写重复的 `NO_PROXY/no_proxy` 环境变量，会触发 Windows PowerShell 5.1 `Start-Process` 的环境字典异常，脚本已仅在自身进程内规避。

## 13. 停止点

A01 已按任务卡实施并自测，**等待 Codex 独立验收**。未开始 A02，未提交 git，未推送，未改动设计文档与共享 POM。
