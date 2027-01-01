# A01-R1 缺陷修复报告（含补充复核）

- 任务编号：A01-R1（只修复 Codex 指出的三项 A01 缺陷及补充复核的脚本剩余问题；不进入 A02）
- 实施角色：DeepSeek Harness（工程实施 Agent）
- 工程目录：`D:\java--files\Bank`
- 报告时间：2027-01-01（Asia/Shanghai）
- 状态：**待 Codex 复验**。未提交、未推送。

## 1. 结论摘要

- **先复现后修复**：新增 5 个确定性回归测试（`PostingInputSnapshotTest` 3 个、`CustomerReferenceAndAccountMaskingTest` 2 个），在未改生产代码时运行 **5 个测试 4 失败 0 错误 1 通过**（null 输入回归用例通过）；真实 MySQL 中复现了已提交失衡凭证（借 100 / 贷 101，客户余额 100，全库失衡凭证 1）、裸数字 `credentialRef=111111111111111111` HTTP 200 并落库 1 条、账号未掩码；脚本用自建哨兵目录与本地模拟监听复现了旧脚本删除陌生目录 `data\sentinel.txt` 与对陌生监听发起 1 次连接。
- 三项缺陷与补充复核问题均已修复。修复后：目标测试 5/5 通过；`bank-ledger` verify **24/24** 通过；全仓 `mvn.cmd -B clean verify` **退出码 0，8 项 SUCCESS，34 个测试全部通过（0 失败/0 错误/0 跳过）**；用最终版脚本从零 `init` 后的全仓回归再跑一次仍为退出码 0、34 项全过。
- 最终数据库独立 SQL：全量逐笔重放与账户快照差异 **0** 个账户；失衡凭证 **0**；少于两条分录的凭证 **0**；CNY 借/贷各 **362,800 分**；19 个客户的 `credentialRef` 全部为 `SIM-` 格式（纯数字 0 个、非 SIM- 0 个）；27 个账户内部保留 18 位合成全号（对外响应由测试断言为掩码且不含全号）。
- 脚本安全验证（真实执行）：陌生目录 `init/start/reset/stop/status` 全部拒绝（退出码 1），哨兵文件存在且哈希不变，未创建 `mysql.ibd` 或归属标记；外部监听端口上 `init/start/reset/stop` 全部拒绝（退出码 1），模拟监听收到连接数始终为 **0**，未创建任何目录；纯函数 12 个合成命令行用例全部符合预期（正确目录 True，`data-other`/`data2`/子目录/不同端口/缺参数 False）；未完整初始化的已有 `data` 被拒绝并原样保留；schema 与归属标记不一致被拒绝。
- 清理完成：临时 MySQL 实例已停止、临时目录已删除；本轮 `java.exe` 进程 0；13306/13311/13313/13321/13323 无监听；现有 3306 MySQL 服务 PID 仍为 6868/8212、Running，全程未连接、未改动。

## 2. 基线、范围与外部改动

- A01-R1 起点：A01 首次交付（19 个 ledger 测试 + 其余 6 模块 10 个测试 = 29 个）已由 Codex 独立验收并**退回修复**，验收记录见 `docs/agents/A01-review.md`（2027-01-01 11:07 写入，Codex）。
- 外部同期变更（非本 Agent 改动，原样保留）：`README.md`（根）与 `docs/agents/A01-review.md`，修改时间均为 2027-01-01 11:07:32；根 `pom.xml`（2026/12/31 23:59:51）、`docs/implementation/A01-report.md`（04:28:02）、`V1__init_ledger_schema.sql`、`V2__seed_subjects.sql`、`runtime-grants.sql`、其余 6 个模块、设计文档均未改动。
- 本轮本 Agent 改动范围：`bank-ledger` 主代码/测试与 README、`sql/mysql/ledger`（脚本与 README）、`docs/implementation/A01-R1-report.md`。未改数据库表结构或迁移文件（三项缺陷均不需要 DDL 变更）。
- 仓库仍无提交（`git rev-list --all --count` = 0）、无远端；`git status` 未跟踪记录中无 `target/`。

## 3. 缺陷复现（修复前，真实执行）

### 3.1 P0 · 分录集合在遍历之间被修改导致已提交失衡凭证

新增测试 `PostingInputSnapshotTest`：

- `creditReplacedOnThirdIteratorCallCannotCommitAnUnbalancedJournal`：自定义 `ArrayList` 子类在**第三次 `iterator()` 调用**时把贷方由 100 分替换为 101 分（校验时读到 借 100 / 贷 100；写入分录时读到 贷 101）。
- `callerListMutationAfterCommitHasNoEffectOnPersistedStateOrReplay`：提交后调用方修改原列表（贷方改 9999、追加第三条），再以同一命令重放。
- `nullCommandNullLinesAndNullLineRemainBusinessRejections`：null 命令、null lines、lines 含 null 元素均应为 400 `INVALID_REQUEST`。

修复前运行结果（`r1-repro-tests.log`）：`Tests run: 5, Failures: 4, Errors: 0, Skipped: 0`（退出码 1）。其中 `creditReplaced...` 在第 63 行失败（返回分录含 `CREDIT 101`，而非入口内容的 `CREDIT 100`）；`callerListMutation...` 在第 112 行失败（`replayMismatchAccounts()` 断言 `expected: 0 but was: 1`——上一个用例已提交的失衡凭证使全库重放不一致账户数为 1，该用例尚未执行到后面的重放断言）；`bareNumericAndIdShapedCredentialRefs...` 在第 64 行失败（首个非法引用 `111111111111111111` 实际返回 200）；`accountNumberIsMasked...` 在第 103 行失败（返回的 `accountNo` 为 18 位全号，不匹配掩码）。独立 SQL 核对修复前测试库：

```text
journal_no  JRN-a1819a65-...  biz_no  BIZ-SNAP-ITER-150ef18e2bcb  debit_fen=100  credit_fen=101
unbalanced_journals = 1
```

与 Codex 反例一致：凭证已提交且借贷不平衡，客户余额按未篡改时的 100 分方向计算。

### 3.2 P1 · 裸数字/证件形态 `credentialRef` 被接受并落库

修复前：`POST /v1/customers` 传 `credentialRef="111111111111111111"` 返回 HTTP 200，测试断言 `expected: 400 but was: 200`；独立 SQL：`customers_with_numeric_ref = 1`（原值落库）。原 `RequestIds` 允许 `[A-Za-z0-9._:-]{1,128}`，任意纯数字可通过。

### 3.3 P1 · 账号未掩码

修复前：测试断言 `accountNo` 匹配掩码失败（实际返回完整 18 位数字，如复现时库中 `625051716606407800`）；原测试错误地要求 `62\d{16}` 全号。开户、重放、查户响应均返回完整账号。

### 3.4 P1 · `test-mysql.ps1` 缺少归属校验

- **陌生目录哨兵（复现旧脚本）**：在本轮自建的 `%TEMP%\bank-r1-foreign-dir` 中放置 `data\sentinel.txt`（内容 `SENTINEL-A01-R1-DO-NOT-DELETE`）与 `foreign.txt`，运行旧脚本 `-Action init -BaseDir <该目录> -Port 13311`：**退出码 0**，输出 `initialized data dir at ...bank-r1-foreign-dir\data`、`started ... 13311`、`schema bank_ledger_test reset`；事后 `data\sentinel.txt exists=False`、`data\mysql.ibd exists=True`——旧脚本递归删除了陌生目录的 `data` 并在其中初始化了 MySQL。随后用旧脚本 `-Action stop` 停止该临时实例（退出码 0）、删除自建临时目录。
- **本地模拟监听（复现旧脚本）**：在 `127.0.0.1:13313` 启动自建 PowerShell `TcpListener`（接受后立即关闭并记录连接次数）。运行旧脚本 `-Action init -BaseDir <全新目录> -Port 13313`：脚本先创建并初始化了 datadir，打印 `already listening on 127.0.0.1:13313`，随后对模拟监听发起 MySQL 连接，模拟监听 **accepts 由 0 变为 1**，mysql 客户端报 `Lost connection ... reading initial communication packet`，脚本退出码 1。

## 4. 修复内容

### 4.1 P0 · 不可变快照贯穿全流程

- `bank-ledger/src/main/java/com/example/bank/ledger/posting/InternalPostingCommand.java`：记录类增加紧凑构造器，`lines = (lines == null) ? null : Collections.unmodifiableList(new ArrayList<>(lines))`。构造时即与调用方原集合脱钩；`null` 保留给入口按业务拒绝，列表内 `null` 元素保留到入口校验再拒绝。
- `bank-ledger/src/main/java/com/example/bank/ledger/posting/InternalPostingService.java`：
  - `postInternal` 入口先判 `command == null` → 400；随后 `List<InternalPostingLine> lines = snapshotLines(command.lines())`（`null` 保持 null，否则一次 `new ArrayList<>(lines)` 复制并包装为不可变视图）。
  - `validate(command, lines)`、`doPost(lines, validated)`、`resolveReplayOrConflict(validated)` 只使用这份快照；校验、指纹、锁定账户、余额变动、凭证分录、审计与重试均不再读取 `command.lines()`。
  - 校验、反例与错误语义保持：至少 2 条分录、金额恒正且不超上限、借贷平衡、余额不足拒绝、幂等重放/冲突、并发同号只记一次等原 19 个测试仍全部通过。

### 4.2 P1 · 明确的模拟引用格式

- `bank-ledger/src/main/java/com/example/bank/ledger/support/RequestIds.java`：
  - 新规则：`credentialRef` 必须匹配 `SIM-[A-Za-z0-9._-]{4,60}`，且后缀必须含字母、不能是纯数字、不能是证件形态（`[0-9]{15}` / `[0-9]{17}[0-9Xx]` / `[0-9]{18}`）。
  - 不合法一律 400 `INVALID_REQUEST`，错误消息不包含输入值；校验发生在开启事务、计算查找值与写入任何表之前，所以零落库且不回显。
  - 合法示例：`SIM-REF-<随机>`、`SIM-A-<随机>`、`SIM-CORP-<随机>`；拒绝示例：`111111111111111111`、`110101199001011234`、`12345678901234567X`、`123456789`、`SIM-111111111111111111`、`SIM-110101199001011234`、`SIM-12345678`、`SIM-REF`。
- 测试夹具 `TestFixtures` 与 `AccountOpeningIntegrationTest` 的模拟引用统一改为 `SIM-REF-…` / 含字母的 `SIM-` 前缀形式。

### 4.3 P1 · 账号统一掩码

- 新增 `bank-ledger/src/main/java/com/example/bank/ledger/support/AccountNumbers.java`：`mask(accountNo)` 保留前 2 位与后 4 位，其余替换为 `*`（18 位合成账号形如 `62************1234`；长度不足以同时保留前后缀时全部掩码）。
- `AccountService.toResponse(...)` 的 `accountNo` 改为 `AccountNumbers.mask(account.getAccountNo())`：开户、幂等重放、查户（`GET /v1/accounts/{id}`）统一掩码；内部账户实体与数据库 `account.account_no` 保留完整 18 位合成全号，后续操作统一用 `accountId`；查余额响应只含 `accountId`，不含账号。
- `AccountResponse` Javadoc 标注掩码语义；`AccountOpeningIntegrationTest` 第 180 行左右原错误断言由 `62\d{16}` 改为 `62\*{12}\d{4}`。

### 4.4 P1 · `test-mysql.ps1` 归属校验（R1 首次修复）

重写 `sql/mysql/ledger/test-mysql.ps1`：

- **归属标记**：首次在不存在或空的 BaseDir 上 `init/start` 时创建 `.bank-ledger-test-mysql-instance`（`marker=bank-ledger-test-mysql-instance-v1`、绝对 `data_dir`、`port`、`schema`）。之后目录存在但标记缺失/不匹配（路径、端口或 schema）→ 所有动作拒绝（退出码 1），不创建、不修改、不删除任何文件。`BaseDir` 为盘符根、仓库根或 sql 脚本目录时拒绝。
- **端口归属**：`init/start/reset/stop` 先检查端口所有监听者；仅当每个监听者都是 `mysqld.exe`、绑定 `127.0.0.1`、且命令行为本实例的 `--no-defaults`、`--datadir=<本 BaseDir>\data`、`--port=<Port>`、`--bind-address=127.0.0.1`、`--mysqlx=0` 时才认领。任何其他监听（其他程序、其他 datadir 的 mysqld、其他端口）→ 直接拒绝，且在创建目录、连接、停止任何东西之前。
- **未验证不连接**：`Invoke-MysqlText` 内置守卫，仅当 `$script:VerifiedOwnInstance` 为真（刚通过端口归属验证）才执行 `mysql`；`mysqladmin shutdown` 同样仅在验证归属后执行。口令通过子进程环境变量 `MYSQL_PWD` 传递（不再放命令行），不打印凭据。
- `reset` 要求 BaseDir 归属有效且端口监听者是本实例；`stop` 端口空闲时只报告未运行、端口被外部占用时拒绝；`status` 只读报告归属/监听者信息，不连接。

### 4.5 补充复核 · 脚本剩余问题（本轮最终状态）

- 新增纯函数库 `sql/mysql/ledger/mysql-owner-check.ps1`（仅定义函数、无副作用；`test-mysql.ps1` 通过 `-ExecutionPolicy Bypass -File` 运行时点源）：
  - `ConvertTo-CommandLineTokens`：按 Windows 命令行规则切分参数，处理双引号、引号内空格与反斜杠转义（`\"`、成对反斜杠）。
  - `Test-IsOwnListenerCommandLine -CommandLine … -ExpectedDataDir … -ExpectedPort …`：逐参数精确校验 `--no-defaults`、`--datadir=`（规范化为绝对路径、忽略末尾分隔符、不区分大小写后**完整相等比较**，绝不再用 `Contains` 子串匹配）、`--port=`（整数解析后与期望端口相等）、`--bind-address=127.0.0.1`、`--mysqlx=0/OFF/false`。
  - `test-mysql.ps1` 的 `Test-IsOwnListener` 改为：进程名 `mysqld.exe` + 地址 `127.0.0.1` + `Test-IsOwnListenerCommandLine` 结果。
- `Test-OwnedBaseDir` 同时校验标记中的 `schema=` 与本次 `-Schema` 完全一致（不一致 → 拒绝）。
- `Initialize-DataDirIfNeeded`：**不再递归删除任何目录**。仅当 `data` 目录完全不存在时执行 `mysqld --initialize-insecure`；已存在 `data` 目录但缺少 `mysql.ibd`（未完整初始化）→ 抛出 `REFUSE: owned data directory exists but is not fully initialised (mysql.ibd is missing) … left untouched`，保留原样。
- 脚本头部说明与 `sql/mysql/ledger/README.md`、`bank-ledger/README.md` 已同步更新（掩码、SIM- 引用、快照、归属与安全规则、纯函数库）。

## 5. 测试与构建结果（真实命令与退出码）

| 步骤 | 命令（仓库根目录，JDK 17.0.2 / Maven 3.9.16） | 退出码 | 结果 |
| --- | --- | ---: | --- |
| 复现（修复前，未改生产代码） | `mvn.cmd -B -pl bank-ledger -am test '-Dtest=PostingInputSnapshotTest,CustomerReferenceAndAccountMaskingTest' '-DfailIfNoSpecifiedTests=false'` | **1** | 5 个测试：4 失败、0 错误、1 通过（`r1-repro-tests.log`） |
| 修复后目标测试 | 同上 | **0** | 5/5 通过（`r1-after-tests.log`） |
| 测试库 schema 重置 + 模块 verify | `test-mysql.ps1 -Action reset`；`mvn.cmd -B -pl bank-ledger -am verify` | **0** | `bank-ledger` **24/24** 通过（`r1-ledger-verify.log`） |
| 全仓回归（修复后） | `test-mysql.ps1 -Action reset`；`mvn.cmd -B clean verify` | **0** | 8 项 SUCCESS，**34/34** 通过，总耗时 50.128 s（`r1-full-verify.log`） |
| 终版脚本端到端 + 全仓回归 | `test-mysql.ps1 stop → status → start → reset`；`mvn.cmd -B clean verify` | **0** | 8 项 SUCCESS，**34/34** 通过，总耗时 49.164 s，Finished 2027-01-01T11:16:35+08:00（`r1-final-full-verify.log`） |

最终全仓 reactor 摘要（`r1-final-full-verify.log`）：

```text
[INFO] bank-parent ........................................ SUCCESS [  0.145 s]
[INFO] bank-contracts ..................................... SUCCESS [  1.235 s]
[INFO] bank-gateway ....................................... SUCCESS [  9.511 s]
[INFO] bank-iam ........................................... SUCCESS [  6.327 s]
[INFO] bank-ledger ........................................ SUCCESS [ 12.965 s]
[INFO] bank-payment ....................................... SUCCESS [  6.321 s]
[INFO] bank-channel-mock .................................. SUCCESS [  6.270 s]
[INFO] bank-clearing ...................................... SUCCESS [  6.032 s]
[INFO] BUILD SUCCESS
[INFO] Total time:  49.164 s
```

最终测试计数（0 失败、0 错误、0 跳过，无测试被跳过/禁用/删除）：

| 模块 | 测试类（数量，耗时） | 小计 |
| --- | --- | ---: |
| bank-gateway | `GatewayApplicationTests`（2，3.454 s） | 2 |
| bank-iam | `IamApplicationTests`（2，3.864 s） | 2 |
| **bank-ledger** | `AccountOpeningIntegrationTest` 7（5.955 s）、`CustomerReferenceAndAccountMaskingTest` 2（0.118 s）、`InternalPostingServiceTest` 5（0.744 s）、`LedgerApplicationTests` 2（0.060 s）、`LedgerReplayAndPermissionTest` 3（0.119 s）、`PostingInputSnapshotTest` 3（0.073 s）、`PostingRollbackTest` 2（1.296 s） | **24** |
| bank-payment | `PaymentApplicationTests`（2，3.956 s） | 2 |
| bank-channel-mock | `ChannelMockApplicationTests`（2，3.985 s） | 2 |
| bank-clearing | `ClearingApplicationTests`（2，3.705 s） | 2 |
| **合计** | | **34** |

### 5.1 新增/调整的回归测试内容

- `PostingInputSnapshotTest`（3，真实 MySQL 8 + 真实 Spring 上下文）：
  1. `creditReplacedOnThirdIteratorCallCannotCommitAnUnbalancedJournal`：已提交凭证等于入口快照（借 100 / 贷 100），无 101 分录；两账户余额/版本各 100、各 1；全库独立重放差异 0、失衡凭证 0、少于两行凭证 0。
  2. `callerListMutationAfterCommitHasNoEffectOnPersistedStateOrReplay`：提交后修改原 `ArrayList`（贷方 9999、追加第三条）→ 已提交状态/余额/分录不变；同一命令重放 `replayed=true` 返回原凭证，不冲突不重复记账；凭证数 1。
  3. `nullCommandNullLinesAndNullLineRemainBusinessRejections`：null 命令、null lines、含 null 分录均为 400 `INVALID_REQUEST`（业务拒绝，非 NPE），且无 `ledger_command`/`journal` 落库。
- `CustomerReferenceAndAccountMaskingTest`（2，随机端口真实 HTTP）：
  1. `bareNumericAndIdShapedCredentialRefsAreRejectedWithoutPersistenceOrEcho`：8 种非法引用（18 个 1、18 位证件形态、末位 X 证件形态、裸数字、`SIM-` + 纯数字/证件形态、过短后缀）均 400 `INVALID_REQUEST`，`traceId/bizNo/retryable` 正确，响应体不含输入值；`customer`（按原值及按 SHA-256 检索值）、`ledger_command`、`audit_log` 均零记录；正向对照 `SIM-REF-…` 可建档且响应不回显引用。
  2. `accountNumberIsMaskedConsistentlyAcrossOpenReplayAndQuery`：开户响应 `accountNo` 匹配 `62\*{12}\d{4}`；数据库 `account_no` 为完整 `62\d{16}` 且与 `accountId` 关联；掩码前后缀与全号一致；开户、重放、查户三处掩码一致，三个响应体均**不含**完整账号；查余额只含 `accountId`、无 `accountNo`。
- 既有测试的调整：`AccountOpeningIntegrationTest` 第 180 行原错误断言（要求返回全号）改为掩码断言；`TestFixtures` 与 `AccountOpeningIntegrationTest` 中裸 `SIM-<随机十六进制>` 引用统一改为 `SIM-REF-…`（符合新格式，避免随机纯数字导致偶发拒绝）；其余 19 个既有测试无删除、无跳过、无放宽。

### 5.2 脚本安全验证（真实执行，均不触碰 3306）

| 场景 | 操作 | 实际结果 |
| --- | --- | --- |
| 陌生目录哨兵（自建 `%TEMP%\bank-r1-foreign-dir-fixed`，含 `data\sentinel.txt` 与 `foreign.txt`，无归属标记） | 新脚本对 `init/start/reset/stop/status` 分别以 `-BaseDir <该目录> -Port 13311` 执行 | 5 个动作全部**退出码 1**，消息 `REFUSE: directory exists but is not a verified bank-ledger test instance (ownership marker missing or mismatched). Nothing was changed`；`sentinel.txt` 存在且 SHA-256 前后一致；`foreign.txt` 保留；未生成 `mysql.ibd`；未创建归属标记；13311 无监听 |
| 外部监听端口（自建 `TcpListener` 于 `127.0.0.1:13313`，接受即关闭并计数） | 新脚本 `init/start/stop`（全新不存在 BaseDir）、`reset/stop`（带合法 `port=13313` 归属标记的目录）、`status`（不存在 BaseDir） | `init/start/stop/reset/stop` 均**退出码 1**，消息 `REFUSE: port 13313 is in use by another process (PID … powershell.exe on 127.0.0.1:13313); it is not this bank-ledger test instance … No connection was attempted and nothing was changed`；`init/start` 未创建 BaseDir；模拟监听累计 accept 始终为 **0**；`status` 退出码 0、只读报告 `port 13313: foreign`、`ours=False`，accept 仍为 0 |
| 纯函数合成命令行（`mysql-owner-check.ps1`） | 加载函数库后调用 `Test-IsOwnListenerCommandLine`（12 例） | 全部通过：正确目录（含引号、空格、路径大小写差异、期望路径末尾反斜杠）→ `True`；`data-other`、`data2`、`data\extra` 子目录、`--port=13307`、`--port=133066`、缺 `--mysqlx=0`/`--bind-address=127.0.0.1`/`--no-defaults`、`--datadir` 值嵌在 `--note="..."` 内 → 全部 `False`；tokenizer 把 `"C:\Users\Test User\…\bank data\data"` 保持为单个参数（8 个 token） |
| 未完整初始化的已有 data（归属标记有效、`data\partial.txt` 存在、无 `mysql.ibd`） | 新脚本 `init -BaseDir <自建目录> -Port 13321` | **退出码 1**，消息 `REFUSE: owned data directory exists but is not fully initialised (mysql.ibd is missing) … left untouched`；`partial.txt` 存在且 SHA-256 前后一致；未生成 `mysql.ibd`；归属标记哈希不变；13321 无监听；测试后由本 Agent 手工清理该自建临时目录 |
| 归属标记 schema 不一致（标记 `schema=bank_ledger_test`，请求 `-Schema bank_other_test`） | 新脚本 `init` 与 `status`（`-Port 13323`） | 均**退出码 1** 拒绝（`ownership marker missing or mismatched`）；未创建 `data` 目录；13323 无监听 |
| 正常临时实例（默认 `%TEMP%\bank-ledger-test-mysql`，13306） | `status` → `stop` → `status` → `start` → `reset` → `status` | `status`: marker valid、`port 13306: ours`、`ours=True`；`stop` 退出 0（`stopped`）；停止后 `status`: `port 13306: free`；`start` 退出 0（`started owned instance … 13306`）；`reset` 退出 0（`tables=8 subjects=5`）；`status`: `ours=True`；已运行时再次 `start` 输出 `already running … (verified owned datadir …)` 且不新建进程；随后全仓 `clean verify` 退出码 0（34/34） |

说明：本会话 PowerShell 执行策略为 Restricted，直接点源 `.ps1` 会被拒绝；主脚本经 `powershell.exe -ExecutionPolicy Bypass -File …` 运行时可正常点源 `mysql-owner-check.ps1`；纯函数测试在会话内用 `Invoke-Expression (Get-Content -Raw -Encoding UTF8 mysql-owner-check.ps1)` 加载同一函数库执行，未修改系统执行策略。

## 6. 最终独立 SQL 证据（终版脚本端到端全量测试之后，运行账号直读）

身份：`CURRENT_USER() = bank_ledger_app@127.0.0.1`，`DATABASE() = bank_ledger_test`。

| 表 | 行数 |
| --- | ---: |
| subject | 5 |
| customer | 19 |
| account | 27 |
| account_event | 27 |
| ledger_command | 60 |
| journal | 13 |
| journal_entry | 26 |
| audit_log | 84 |

```text
replay_mismatch_accounts = 0        -- 从零重放全部 journal_entry 与 account.book_fen 快照不一致的账户数
unbalanced_journals      = 0        -- 按 (journal_no, currency) 借贷合计不等或 <= 0 的凭证数
thin_journals            = 0        -- 分录数 < 2 的凭证数
CNY DEBIT  total_fen = 362800
CNY CREDIT total_fen = 362800
customers_total = 19; numeric_only_credential_refs = 0; non_sim_credential_refs = 0
accounts_total  = 27; raw_18_digit_accounts = 27   -- 内部保留完整合成全号；对外响应均为掩码（由 HTTP 测试断言）
```

## 7. 变更文件清单（A01-R1）

本 Agent 修改（既有文件）：

- `bank-ledger/src/main/java/com/example/bank/ledger/posting/InternalPostingCommand.java`
- `bank-ledger/src/main/java/com/example/bank/ledger/posting/InternalPostingService.java`
- `bank-ledger/src/main/java/com/example/bank/ledger/support/RequestIds.java`
- `bank-ledger/src/main/java/com/example/bank/ledger/service/AccountService.java`
- `bank-ledger/src/main/java/com/example/bank/ledger/api/dto/AccountResponse.java`
- `bank-ledger/src/test/java/com/example/bank/ledger/AccountOpeningIntegrationTest.java`
- `bank-ledger/src/test/java/com/example/bank/ledger/support/TestFixtures.java`
- `bank-ledger/README.md`
- `sql/mysql/ledger/test-mysql.ps1`（重写；含补充复核的纯函数调用、schema 校验、拒绝保留未完整初始化 data）
- `sql/mysql/ledger/README.md`

本 Agent 新增：

- `bank-ledger/src/main/java/com/example/bank/ledger/support/AccountNumbers.java`
- `bank-ledger/src/test/java/com/example/bank/ledger/PostingInputSnapshotTest.java`
- `bank-ledger/src/test/java/com/example/bank/ledger/CustomerReferenceAndAccountMaskingTest.java`
- `sql/mysql/ledger/mysql-owner-check.ps1`
- `docs/implementation/A01-R1-report.md`（本报告）

未改动（保留）：根 `pom.xml`、`bank-gateway`、`bank-iam`、`bank-payment`、`bank-channel-mock`、`bank-clearing`、`bank-contracts`、`sql/mysql/ledger/V1__init_ledger_schema.sql`、`V2__seed_subjects.sql`、`runtime-grants.sql`、`docs/implementation/A00-*.md`、`docs/implementation/A01-report.md`、`docs/00–05*.md`、`docs/agents/*`。外部改动（Codex，非本 Agent）：根 `README.md`、`docs/agents/A01-review.md`。

`git status --short --untracked-files=all`：本报告写入前 117 条未跟踪记录（写入后 118 条），其中 `target/` 条目 0；`git ls-files` 0、提交 0、远端 0。

## 8. 复现与验证命令

```powershell
Set-Location 'D:\java--files\Bank'
$env:JAVA_HOME = 'D:\soft\openjdk17'
$env:Path = "$env:JAVA_HOME\bin;D:\soft\Maven\apache-maven-3.9.16\bin;$env:Path"

# 隔离临时 MySQL 8（归属标记 + 随机口令，均在仓库外 %TEMP%\bank-ledger-test-mysql）
powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action init
Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-ledger-test-mysql\test-db.env.ps1")
mvn.cmd -B -pl bank-ledger -am verify
mvn.cmd -B clean verify
powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action stop

# 纯函数合成命令行自检（执行策略禁止点源时用 Invoke-Expression 加载同一函数库）
Invoke-Expression (Get-Content -Raw -Encoding UTF8 'sql\mysql\ledger\mysql-owner-check.ps1')
Test-IsOwnListenerCommandLine -CommandLine '"D:\mysql\bin\mysqld.exe" --no-defaults --datadir="C:\Temp\bank data\data" --port=13306 --bind-address=127.0.0.1 --mysqlx=0' -ExpectedDataDir 'C:\Temp\bank data\data' -ExpectedPort 13306   # True
Test-IsOwnListenerCommandLine -CommandLine '"D:\mysql\bin\mysqld.exe" --no-defaults --datadir="C:\Temp\bank data\data-other" --port=13306 --bind-address=127.0.0.1 --mysqlx=0' -ExpectedDataDir 'C:\Temp\bank data\data' -ExpectedPort 13306   # False
```

本轮原始日志（仓库外、非交付物）：`D:\DeepSeekWork\bank-a01-logs\r1-repro-tests.log`、`r1-after-tests.log`、`r1-ledger-verify.log`、`r1-full-verify.log`、`r1-final-full-verify.log`。

## 9. 清理与残留状态

- 临时 MySQL 8 实例（默认目录 `%TEMP%\bank-ledger-test-mysql`，含独立 datadir、归属标记与随机口令文件）已由 `-Action stop` 停止并由本 Agent 删除整个自建临时目录；复现/验证用的自建临时目录（`bank-r1-foreign-dir[-fixed]`、`bank-r1-listener-dir`、`bank-r1-fixed-*`、`bank-r1-partial-data`、`bank-r1-schema-mismatch`）均已删除。
- 验证后：`java.exe` 进程 0；13306/13311/13313/13321/13323 无监听；临时 mysqld 进程 0；`%TEMP%` 下无 `bank-r1-*` 残留。
- 现有 3306 MySQL 服务始终未连接、未修改：停止前后 mysqld PID 均为 6868/8212，`MySQL` 服务 Running，3306 正常监听。

## 10. 未验证项、已知风险与未处理事项

1. **A01 验收记录中的“后续设计事项”本轮未处理**（按 R1 指令只修所列缺陷）：幂等主键/业务号使用 `utf8mb4_0900_ai_ci` 导致 `A-OPEN`/`a-open` 视为同一业务号的问题；A02 引入冻结后需显式校验可用余额、以及仅重试可确认可恢复冲突的问题。二者留待 Codex 后续派单/设计确认。
2. 仅在 Windows 11 + OpenJDK 17.0.2 + Maven 3.9.16 + MySQL 8.4.11（隔离临时实例）上实测；MySQL 8.0 与 Linux/macOS 未验证（`test-mysql.ps1` 与纯函数库面向 Windows PowerShell 5.1）。
3. 脚本安全验证为本次会话的真实执行证据（记录在本报告与仓库外日志），未固化为独立 CI 用例或独立测试脚本；纯函数库 `mysql-owner-check.ps1` 可被独立加载复验（见第 8 节命令）。
4. 掩码策略为本项目 A01 约定（前 2 位 + 后 4 位，中间 `*`）；真实脱敏/国密字段加密仍属 A05，A01 只接收显式 `SIM-` 模拟引用，不接收真实证件/卡号。
5. 未做 100 并发/异号竞争/死锁重试压测、未单独 `java -jar` 启动打包产物冒烟（与 A01 报告一致，属后续任务或未覆盖项）。
6. 脚本 `status` 在端口被外部进程占用时仍以退出码 0 输出只读报告 `foreign`（不连接、不改动）；所有会改变状态的动作（`init/start/reset/stop`）在该情形下均以退出码 1 拒绝。如复验要求 `status` 也返回非 0，可再按指示调整。

## 11. 停止点

A01-R1 的三项缺陷与补充复核的脚本问题已修复并自测，**等待 Codex 复验**；未进入 A02，未提交 git，未推送，未改动设计文档、共享 POM 与数据库迁移。
