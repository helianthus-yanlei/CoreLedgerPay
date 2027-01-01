# bank-ledger MySQL 8 迁移与测试库（A01）

本目录只包含 **bank-ledger** 服务的版本化迁移、运行时最小权限脚本和隔离测试库管理脚本。不包含业务数据库账号口令，不连接、不修改本机已有的 MySQL 业务实例（3306）或全局配置。

## 1. 文件

| 文件 | 用途 |
| --- | --- |
| `V1__init_ledger_schema.sql` | 建表：`subject`、`customer`、`account`、`account_event`、`ledger_command`、`journal`、`journal_entry`、`audit_log`。含唯一约束、外键、CHECK（金额恒正、`book_fen >= 0`、`0 <= frozen_fen <= book_fen`、`sign IN (1,-1)` 等）。 |
| `V2__seed_subjects.sql` | 科目种子：`1001` 库存现金、`1002` 清算资金（资产，借增贷减）；`2001` 个人活期存款、`2002` 企业活期存款、`2101` 待清算应付（负债，贷增借减）。 |
| `V3__till_and_cash.sql` | A02 柜面：`teller_till`（钱箱，现金金额从 1001 科目账户读取）、`till_session`（班次，生成列唯一约束保证同一钱箱仅一个 OPEN）、`cash_slip`（现金存取单据）、`cash_delivery_event`（交付确认事件）、`till_count`（实盘盘点）、`till_discrepancy`（待处理差错：COUNT_DIFF/DELIVERY_UNKNOWN，PENDING）。 |
| `V4__holds.sql` | A02 人工冻结：`fund_hold`（当前态 ACTIVE/RELEASED/CONSUMED，仅 MANUAL）与 `hold_event`（只追加事件）；不新增凭证。 |
| `runtime-grants.sql` | 运行时账号 `bank_ledger_app` 的最小权限（`bank_ledger` schema，`127.0.0.1`）。历史表 `journal`、`journal_entry`、`audit_log`、`account_event` 只有 `SELECT, INSERT`；`account`、`ledger_command` 可 `UPDATE`；`subject` 只读；`customer` 只 `SELECT, INSERT`。不含口令。 |
| `test-mysql.ps1` | 在仓库外临时目录启动一个**独立**的 MySQL 8 临时实例（默认 `127.0.0.1:13306`，`--no-defaults`，独立 datadir 与随机口令），用于 `bank-ledger` 测试。A01-R1 起带归属标记与端口/进程归属校验：只管理自己创建并已写入标记的目录，只认领命令行可证明属于本实例的监听进程；陌生目录或外部监听一律拒绝且不连接、不删除。 |
| `mysql-owner-check.ps1` | 纯函数库（仅定义函数，不产生副作用）：把 Windows 命令行按完整参数解析（支持引号、空格与反斜杠转义），精确比较规范化绝对 `--datadir` 路径与 `--port`，并校验 `--no-defaults`、`--bind-address=127.0.0.1`、`--mysqlx=0`；供 `test-mysql.ps1` 与合成命令行测试使用。 |

## 2. 迁移执行顺序（部署或手工初始化）

以迁移账号（由 DBA 创建，拥有目标 schema 的 DDL/DML 权限）先选择 schema，再按版本号顺序执行：

```sql
CREATE DATABASE bank_ledger CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
USE bank_ledger;
SOURCE sql/mysql/ledger/V1__init_ledger_schema.sql;
SOURCE sql/mysql/ledger/V2__seed_subjects.sql;
SOURCE sql/mysql/ledger/V3__till_and_cash.sql;
SOURCE sql/mysql/ledger/V4__holds.sql;
```

然后管理员创建运行时账号并执行 `runtime-grants.sql`（账号名、来源主机为 `127.0.0.1`；口令由部署方通过环境变量 `BANK_LEDGER_DB_PASSWORD` 提供，不进仓库）：

```sql
CREATE USER 'bank_ledger_app'@'127.0.0.1' IDENTIFIED BY '<部署方口令>';
SOURCE sql/mysql/ledger/runtime-grants.sql;
```

应用连接串通过环境变量覆盖（`bank-ledger/src/main/resources/application.yml`）：

| 环境变量 | 说明 | 默认 |
| --- | --- | --- |
| `BANK_LEDGER_DB_URL` | JDBC URL | `jdbc:mysql://127.0.0.1:3306/bank_ledger?...` |
| `BANK_LEDGER_DB_USER` | 运行时账号 | `bank_ledger_app` |
| `BANK_LEDGER_DB_PASSWORD` | 运行时口令 | 空（无硬编码口令） |

## 3. 专用测试库（隔离临时 MySQL 8 实例，推荐）

前置：本机有 MySQL 8 二进制（A01 实测 `D:\mysql\bin\mysqld.exe` 为 8.4.11）与 PowerShell。脚本只用 `--no-defaults` 和自带 datadir，不会读取/修改已有 MySQL 服务的配置、数据目录或账号。

```powershell
# 1) 初始化/启动临时实例 + 建库、迁移、授权（重复执行会重置测试 schema）
powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action init

# 2) 在当前终端加载测试连接环境变量（文件在仓库外 %TEMP%\bank-ledger-test-mysql\test-db.env.ps1）
#    若执行策略允许点源脚本（如 Unrestricted/RemoteSigned）可直接： . "$env:TEMP\bank-ledger-test-mysql\test-db.env.ps1"
#    若系统禁止运行脚本（Restricted，A01 实测环境即如此），用下面等价方式加载到当前会话，不修改系统策略：
Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-ledger-test-mysql\test-db.env.ps1")

# 3) 运行测试（JDK 17）
mvn.cmd -B -pl bank-ledger -am verify
mvn.cmd -B clean verify

# 4) 停止临时实例
powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action stop
```

- 测试库 schema 固定为 `bank_ledger_test`（脚本强制要求 schema 名以 `_test` 结尾，端口不能是 3306）。
- **归属与安全规则（A01-R1）**：
  - 首次 `init`/`start` 在自己的 `BaseDir` 写入归属标记 `.bank-ledger-test-mysql-instance`（含 `marker=bank-ledger-test-mysql-instance-v1`、绝对 `data_dir`、`port`、`schema`）。之后只有当标记内容与当前绝对路径、端口、**schema** 完全一致时才视为本脚本拥有的目录。
  - `BaseDir` 已存在但没有匹配的归属标记（陌生目录、端口或 schema 不一致）时，`init/start/reset/stop/status` 全部直接拒绝（退出码 1），不创建、不修改、不删除其中任何文件。
  - 只有当端口上**每一个**监听者都是 `mysqld.exe`、绑定 `127.0.0.1`，且命令行解析为完整参数后同时包含 `--no-defaults`、**精确等于** `--datadir=<本 BaseDir>\data` 的规范绝对路径（不区分大小写、忽略末尾分隔符，支持引号与空格，绝不使用子串匹配）、**精确等于** `--port=<Port>`、`--bind-address=127.0.0.1`、`--mysqlx=0` 时才认领该端口。例如 `--datadir=<BaseDir>\data-other` 不会被误判为本实例。任何其他监听（其他程序、其他 datadir 的 mysqld、其他端口参数）都视为冲突：`init/start/reset/stop` 在创建目录、连接数据库、停止进程之前拒绝；`status` 只读报告 `foreign` 且不连接。
  - 未验证归属前不运行任何 `mysql`/`mysqladmin`；验证后也只连接 `127.0.0.1:<Port>` 上已验证的本实例。口令只通过子进程环境变量 `MYSQL_PWD` 传递，不出现在命令行。
  - 脚本**不删除任何目录或文件**：只有 `data` 目录完全不存在时才执行 `mysqld --initialize-insecure`；已存在但缺少 `mysql.ibd` 的未完整初始化 `data` 目录会被直接拒绝并原样保留，由操作者人工检查处理。
- 临时实例首次初始化会生成随机口令：root 口令只保存在仓库外 `<BaseDir>\admin.pw`；测试账号口令只保存在仓库外 `<BaseDir>\test-db.env.ps1`。两者都不进版本控制。
- 只跑测试、不重置数据：`-Action start`（复用已验证归属的临时实例与数据）；重置 schema 再跑：`-Action reset`（要求本实例已在运行且归属验证通过）。
- `-Action stop` 只停止归属验证通过的实例；端口空闲时只报告未运行，不停止任何进程。
- 临时实例数据目录默认在 `%TEMP%\bank-ledger-test-mysql`。清理方式：确认是自己的测试目录后执行 `-Action stop`，再由操作者手动删除整个 `%TEMP%\bank-ledger-test-mysql` 目录（脚本本身不会删除 BaseDir，也不会删除陌生目录）。

## 4. 迁移原则提醒

- 历史表（`journal`、`journal_entry`、`audit_log`、`account_event`、`cash_delivery_event`、`till_count`、`till_discrepancy`、`hold_event`）只追加。运行账号通过 `runtime-grants.sql` 没有 UPDATE/DELETE 权限；测试 `LedgerReplayAndPermissionTest` 与 `A02AppendOnlyAndConsistencyTest` 用运行账号直接执行 UPDATE/DELETE 并断言被 MySQL 拒绝（错误码 1142）。
- 当前态可变表（`account`、`ledger_command`、`teller_till`、`till_session`、`cash_slip`、`fund_hold`）按需授予 `SELECT, INSERT, UPDATE`；`subject` 只读；`customer` 只 `SELECT, INSERT`。
- 迁移文件一旦发布不再修改，后续变更新增 `V5__…sql`。
- A01 创建 `V1`/`V2` 的 8 张表；A02 新增 `V3`/`V4` 的 8 张表（共 16 张）；A02 的测试初始化由 `test-mysql.ps1 -Action reset` 按版本顺序应用全部 `V*.sql`。透支、冲正审批、结算占用、outbox/inbox 等留给后续任务。
