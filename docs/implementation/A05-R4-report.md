# A05-R4 实施报告

- 任务：仅修复 A05-R3 独立验收退回的 P1-001、P1-002 测试临时目录隔离与清理问题。
- 状态：修复已完成，隔离自测通过；**等待 Codex 独立验收**。未执行 commit、push、reset 或 clean，未进入 A06。
- 最终完整回归证据：`D:\DeepSeekWork\bank-a05-r4-evidence-20270101-205238-cac2046d\full-regression-4.log`（由最终一次退出码 0 的回归产生，不含密钥、口令或完整敏感字段）。

## 1. 问题根因

1. **P1-001**：`BankCryptoTests` 的外部密钥测试把本次目录变量 `dir` 声明在 `try` 内，`finally` 又声明同名 `null` 变量，并在 `java.io.tmpdir` 上枚举所有以 `bank-crypto-keys` 开头的条目后递归删除。这会把其他测试或用户的同前缀目录一并删除；最外层 `catch (Exception ignored)` 还会掩盖清理错误。轮换并发测试、支付适配测试、渠道防重放测试和账务集成测试虽然没有按前缀扫描，但也自行遍历临时目录并吞掉逐文件删除异常，清理成败不可见。
2. **P1-002**：E2E 固定使用 `%TEMP%\bank-a05-e2e`，启动前对已存在目录执行递归删除；日志固定写入 `D:\DeepSeekWork\bank-a05-logs`，不同运行会覆盖。退出时只尝试停止最后一组 `p1/p2`，且 `catch {}`、`-ErrorAction SilentlyContinue` 会隐藏停止进程或删除目录失败。

## 2. 实际修改文件

| 文件 | 修改 |
| --- | --- |
| `bank-crypto/src/test/java/com/example/bank/crypto/BankCryptoTests.java` | 两个使用临时密钥文件的测试改为 `@TempDir Path`；删除系统临时目录扫描、前缀匹配、`deleteTree` 和吞异常清理。业务断言保持不变。 |
| `bank-payment/src/test/java/com/example/bank/payment/PaymentAdapterTest.java` | 改用 `@TempDir`，删除自建遍历删除与吞异常逻辑；保留 HTTP 服务 `finally` 停止。 |
| `bank-channel-mock/src/test/java/com/example/bank/channelmock/ChannelReplayGuardTest.java` | 改用 `@TempDir`，删除自建遍历删除与吞异常逻辑。 |
| `bank-ledger/src/test/java/com/example/bank/ledger/SensitiveFieldLedgerIntegrationTest.java` | 静态密钥目录改为 JUnit `@TempDir`，在 `@DynamicPropertySource` 中初始化；删除 `@AfterAll` 自建遍历删除与吞异常逻辑。 |
| `bank-crypto/src/test/resources/e2e/a05-e2e.ps1` | 每次运行使用 GUID 唯一目录；日志、密钥、TLS、状态均在本次目录内；跟踪每次启动的进程；清理前核验父路径、目录名和归属标记；清理失败写入 FAIL 并返回非零。保留原 32 个 `Check`。 |
| `bank-crypto/src/test/resources/e2e/a05-r4-regression.ps1` | 新增可重复的隔离回归脚本：建立一次性沙箱、预置两个 marker、隔离 TEMP/TMP/`java.io.tmpdir`、初始化独立 MySQL、运行 Maven 与 E2E、注入启动失败并核验清理。 |
| `docs/implementation/A05-R4-report.md` | 新增本报告。 |

未修改 `docs/agents/A05-review.md`、`README.md`、任何 POM、主业务代码或历史迁移。

## 3. 修复前后清理机制

### 3.1 JUnit

- 修复前：`BankCryptoTests` 枚举整个 `java.io.tmpdir`，删除全部 `bank-crypto-keys*`；其他相关测试自建遍历删除并吞掉异常。
- 修复后：上述四处测试均交由 JUnit `@TempDir` 创建、隔离并在测试生命周期结束时清理；测试代码不再扫描系统临时目录，也不再自行吞掉删除异常。账务集成测试的静态 `@TempDir` 在上下文属性注册前已由 JUnit 初始化，业务测试流程未改动。

### 3.2 E2E

- 每次生成 `runId = GUID`，创建 `%TEMP%\bank-a05-e2e-<runId>`（`%TEMP%` 取自本次进程环境，可为沙箱）。目录已存在或创建失败即失败，不删除既有目录。
- `keys`、`tls`、`channel-state.json`、构造的报文、健康检查输出和 `logs` 都位于本次唯一目录内，不再写入共享日志路径，也不再访问旧固定目录 `bank-a05-e2e`。
- 创建后写入内容为本次 `runId` 的 `.a05-r4-owner`。清理前重新计算规范化绝对路径，核验父目录等于创建时临时根、叶目录名等于本次 `bank-a05-e2e-<runId>`、归属标记内容一致，才仅删除该目录；删除后再次检查目录不存在。
- 每次 `Start-Process` 都加入活动进程集合，轮换重启和最终退出均按 PID 停止、等待退出并释放进程对象。停止超时、进程未退出、归属核验失败、递归删除失败都会输出 `E2E CLEANUP ERROR`、加入失败集合并使脚本最终退出码为 1。
- 仅新增 `-HealthAttempts` 参数供故障启动测试缩短等待，默认值仍为 70；32 项业务断言的判断条件和文本未删除、未放宽。

## 4. 运行环境与隔离方式

- OS：Microsoft Windows NT 10.0.26300.0；PowerShell 5.1.26100.10248。
- JDK：`D:\soft\openjdk17`，实际 `openjdk version "17.0.2"`。
- Maven：`D:\soft\Maven\apache-maven-3.9.16`，实际 Apache Maven 3.9.16，构建时 Java version 17.0.2。
- MySQL：`D:\mysql`，实际 `mysqld.exe Ver 8.4.11 for Win64`。
- 最终回归的一次性沙箱为 `D:\DeepSeekWork\bank-a05-r4-sandboxes\bank-a05-r4-<GUID>`，由回归脚本新建并带归属标记。
- 子进程的 `TEMP`、`TMP` 指向沙箱 `tmp`；`JAVA_TOOL_OPTIONS=-Djava.io.tmpdir="<沙箱>\tmp"`，Maven、Surefire、JUnit、E2E 的 keytool/Java 均继承该设置。
- 独立 MySQL 使用沙箱内 `mysql\data` 与动态空闲回环端口；最终运行使用端口 **58880**，由既有 `test-mysql.ps1` 校验实例归属后启动并停止。随机实例口令只写入该沙箱，随沙箱删除。未连接或操作既有 3306 实例。
- 最终运行前观察到既有 `mysqld` PID 6868、8212；结束后仍为 6868、8212。3306 仍由原 PID 8212 监听，未改动。

## 5. 实际执行的验证命令

最终一次完整回归由 PowerShell 5.1 调用新增脚本，并将标准输出/错误合并保存到证据日志：

```powershell
$repo = 'D:\java--files\Bank'
$wrapper = Join-Path $repo 'bank-crypto\src\test\resources\e2e\a05-r4-regression.ps1'
$log = 'D:\DeepSeekWork\bank-a05-r4-evidence-20270101-205238-cac2046d\full-regression-4.log'
powershell.exe -NoProfile -ExecutionPolicy Bypass -File $wrapper `
  -Root $repo -SandboxParent 'D:\DeepSeekWork\bank-a05-r4-sandboxes' *> $log
$code = $LASTEXITCODE
```

最终实际退出码：**0**。脚本内部实际执行：

- `sql\mysql\ledger\test-mysql.ps1 -Action init -Port 58880 -BaseDir <沙箱>\mysql -MysqlHome D:\mysql -Schema bank_ledger_test`，随后加载沙箱内生成的测试环境文件。
- 切换到仓库根目录后执行 `D:\soft\Maven\apache-maven-3.9.16\bin\mvn.cmd -B clean verify`。
- `a05-e2e.ps1 -Root D:\java--files\Bank`，退出码 0。
- 故障注入：`a05-e2e.ps1 -Root <沙箱>\missing-services -HealthAttempts 1`，预期非零，实际退出码 1。
- 最后执行 `test-mysql.ps1 -Action stop` 并删除回归脚本自己创建、带归属标记的沙箱。

前三次调试运行均因验证脚本自身问题以退出码 1 结束（未切到仓库目录、TLS 生成早于目录创建、把既有框架临时文件计入 A05 清理），相应沙箱均已安全清理；其日志保留在同一证据目录的 `full-regression.log`、`full-regression-2.log`、`full-regression-3.log`。最终结果以 `full-regression-4.log` 为准。

## 6. Maven 全仓回归

最终 `mvn.cmd -B clean verify` 共 9 个 reactor 项全部 SUCCESS（父工程 + 8 个模块），总耗时 01:25 min。

| 模块 | 测试套件 XML 数 | 测试数 | 失败 | 错误 | 跳过 |
| --- | ---: | ---: | ---: | ---: | ---: |
| bank-contracts | 1 | 5 | 0 | 0 | 0 |
| bank-crypto | 1 | 11 | 0 | 0 | 0 |
| bank-gateway | 1 | 2 | 0 | 0 | 0 |
| bank-iam | 1 | 2 | 0 | 0 | 0 |
| bank-ledger | 24 | 74 | 0 | 0 | 0 |
| bank-payment | 2 | 3 | 0 | 0 | 0 |
| bank-channel-mock | 2 | 3 | 0 | 0 | 0 |
| bank-clearing | 1 | 2 | 0 | 0 | 0 |
| **合计** | **33** | **102** | **0** | **0** | **0** |

- Maven 退出码：**0**。
- 证据日志摘要：`R4 MAVEN SUMMARY exit=0 tests=102 failures=0 errors=0 skipped=0`。
- 原 102 项测试全部保留并通过；本轮未删除、禁用、跳过测试，也未新增改变总数的 JUnit 用例。

## 7. 双进程 HTTPS E2E

- 独立启动 `bank-payment` 与 `bank-channel-mock` 两个 JAR，回环 HTTPS 18093/18094。
- 正常 E2E 退出码：**0**；`PASS=32`、`FAIL=0`。
- 日志原文：`E2E SUMMARY passes=32 failures=0 storedResults=7 maskedValues=7 plaintextHits=0`。
- 金额严格整数与重复字段/越界拒绝及纠正后原号复用、签名验签、密文篡改/串换、重放与 8 路并发防重、业务幂等、历史 v1 验签、v1→v2→v10 轮换与显式 v10、重启后查询旧单、日志/状态脱敏断言全部通过。
- 日志中 32 条 `PASS` 均为原检查；脚本中的 `Check` 调用数静态核对仍为 32。

## 8. marker.txt 保护结果

两者由回归脚本在运行前写入沙箱临时根，使用无 BOM UTF-8；运行后同时检查文件存在且用 `StringComparison.Ordinal` 比较全文一致。

| 项 | 预置目录/文件 | 初始 SHA-256 | Maven 后 | E2E 后 | 异常启动后 |
| --- | --- | --- | --- | --- | --- |
| T01 | `<沙箱>\tmp\bank-crypto-keys-other-test\marker.txt` | `77E393D6C1F5C8DA2E01E3F30D1948910A28F9E13EA045AF409D140C812332A2` | 存在且内容一致 | 存在且内容一致 | 未受影响 |
| T02 | `<沙箱>\tmp\bank-a05-e2e\marker.txt` | `55FE5176424FD31559395D1DB273BE830ADD25A3E250E7DA3662C516DBE1A274` | 存在且内容一致 | 存在且内容一致 | 未受影响 |

最终日志相应结果为 `PASS R4 T01/T02 ...`；没有删除或改写无关同前缀目录和旧固定 E2E 目录。

## 9. 本次运行资源与进程清理

- 正常 E2E：`E2E cleanup: tracked service processes remaining=0; owned runtime keys/tls/state/log dir removed=True`。
- 正常 E2E 后检查：`a05OrJunitResidues=0, existingFrameworkTempEntries=27, e2eRunDirs=0, ownedJavaProcesses=0`。其中 A05/JUnit 相关临时目录、E2E 本次运行目录、本次 Java 进程均为 0。
- 既有 Spring/Tomcat 与 Mockito 测试框架在 Maven 阶段于 JVM 临时目录内产生 27 个 `tomcat*`/`mockitoboot*.jar` 文件；它们不是 A05 测试自建密钥/TLS/状态目录，未由本轮测试改动清理。它们只存在于本次归属沙箱内，最终随整个沙箱删除，不落入宿主真实临时目录。
- 回归脚本最终：`R4 cleanup: mysqlStopped=true; ownedSandboxRemoved=True; cleanupErrors=0`。
- 宿主运行后独立检查：`java` 进程数 **0**；58880、18093、18094 监听数均为 **0**；沙箱父目录中条目数 **0**；`mysqld` 仍仅有既有 **6868、8212**。

## 10. 异常退出验证

- 在隔离环境使用缺失服务 JAR 的 `missing-services` 根目录运行 E2E，并传 `-HealthAttempts 1`，模拟脚本启动服务失败；服务 Java 进程确实被启动后因 JAR 缺失退出。
- 预期且实际退出码：**1**；关键字检测、支付请求阶段抛出异常，未伪造成功。
- 即使业务流程失败，退出清理仍输出：`E2E cleanup: tracked service processes remaining=0; owned runtime keys/tls/state/log dir removed=True`。
- 独立检查：`e2eRunDirs=0 ownedJavaProcesses=0`；两个受保护 marker 仍逐字一致。`PASS R4 T04 ...` 全部通过。

## 11. 未完成事项与已知限制

- 本轮仅处理测试隔离与清理；无未完成的 A05-R4 修复项，业务实现与验收标准未变。
- `@TempDir` 的物理删除由 JUnit 框架执行；本实现不再吞异常。JUnit 自身清理报告策略不属于本轮修改范围。
- E2E 仍沿用原有固定回环端口 18093/18094；目录、日志、密钥、TLS、状态和进程生命周期已按运行隔离，但若同时并发执行多套 E2E，仍需由外部为各运行隔离端口。
- E2E 无论成功或失败都会删除本次运行目录（含日志）；调试信息需由调用方保存标准输出/错误，最终回归已保存为上述 UTF-16 日志文件。
- 既有 Spring/Tomcat、Mockito 框架临时文件的现象见第 9 节；未扩大到其他模块的测试框架改造。一次性沙箱所有者最终将整棵沙箱安全删除。
- 异常退出验证覆盖脚本在隔离环境中的服务启动失败及正常 `finally` 清理路径；不宣称能对强制断电或进程被外部不可恢复终止时的文件系统行为提供额外保证。
- 本报告是实施与自测结果，不构成独立验收结论。

## 12. Codex 复跑验收步骤

可直接从一个可写且不在仓库内的父目录运行；脚本每次生成新的 `bank-a05-r4-<GUID>` 子目录，不需要预先删除任何目录：

```powershell
Set-Location 'D:\java--files\Bank'
$logDir = 'D:\DeepSeekWork\bank-a05-r4-independent'
New-Item -ItemType Directory -Path $logDir -Force | Out-Null
$log = Join-Path $logDir ('r4-' + [guid]::NewGuid().ToString('N') + '.log')
powershell.exe -NoProfile -ExecutionPolicy Bypass -File `
  'D:\java--files\Bank\bank-crypto\src\test\resources\e2e\a05-r4-regression.ps1' `
  -Root 'D:\java--files\Bank' `
  -SandboxParent 'D:\DeepSeekWork\bank-a05-r4-sandboxes' *> $log
$exitCode = $LASTEXITCODE
Write-Host "EXIT=$exitCode LOG=$log"
```

期望：

1. 退出码 **0**；日志含 `R4 REGRESSION SUMMARY checksPassed=15 failures=0 mavenExit=0 tests=102 e2eExit=0 e2ePasses=32 abnormalExit=1`。
2. `mvn.cmd -B clean verify` 为 102/0/0/0（测试/失败/错误/跳过），9 个 reactor 项 SUCCESS。
3. 正常 E2E 的输出为 `E2E SUMMARY passes=32 failures=0`；故障注入运行按预期返回 1。
4. T01、T02 在 Maven 后、E2E 后及异常启动后均存在且内容一致。
5. 最后出现 `mysqlStopped=true; ownedSandboxRemoved=True; cleanupErrors=0`；宿主没有本次遗留的 Java 服务或临时沙箱，3306 既有实例未操作。

若仅需查看本轮最终原始证据，可读取：

```powershell
Get-Content -LiteralPath 'D:\DeepSeekWork\bank-a05-r4-evidence-20270101-205238-cac2046d\full-regression-4.log' -Encoding Unicode |
  Select-String -Pattern 'R4 |E2E SUMMARY|E2E cleanup|BUILD SUCCESS'
```
