# A00 运行手册（工程骨架）

本手册对应 A00 工程骨架：只包含 Maven 多模块结构、六个可独立启动的 Spring Boot 服务、真实 Actuator 健康检查与自动化测试，不含任何银行业务、数据库、中间件、前端或后续任务代码。

## 1. 目录结构

```text
Bank/
├── pom.xml                       # 父工程 com.example.bank:bank-parent:0.1.0-SNAPSHOT（pom），继承 spring-boot-starter-parent 3.5.16
├── .gitignore
├── .editorconfig
├── docs/                         # 设计文档（A00 未改动）
│   └── implementation/
│       ├── A00-runbook.md        # 本手册
│       └── A00-report.md         # A00 实施报告
├── bank-contracts/               # 普通 Java jar，仅 package-info.java 占位
├── bank-gateway/                 # Spring Boot 应用（WebFlux），18080
├── bank-iam/                     # Spring Boot 应用（Spring MVC），18081
├── bank-ledger/                  # Spring Boot 应用（Spring MVC），18082
├── bank-payment/                 # Spring Boot 应用（Spring MVC），18083
├── bank-channel-mock/            # Spring Boot 应用（Spring MVC），18084
└── bank-clearing/                # Spring Boot 应用（Spring MVC），18085
```

每个可执行模块只包含：入口类、`application.yml`、一个随机端口 HTTP 健康测试、模块 `README.md` 和 `pom.xml`。

## 2. 服务、端口与用途

| 模块 | 启动入口类 | 应用名 | 默认端口 | 用途（后续任务承载） |
| --- | --- | --- | ---: | --- |
| bank-gateway | `com.example.bank.gateway.GatewayApplication` | bank-gateway | 18080 | 统一接入网关（WebFlux），后续承载路由、限流与防重放 |
| bank-iam | `com.example.bank.iam.IamApplication` | bank-iam | 18081 | 登录主体、角色、授权与审计 |
| bank-ledger | `com.example.bank.ledger.LedgerApplication` | bank-ledger | 18082 | 账户、冻结、凭证、分录、结算占用与账务命令 |
| bank-payment | `com.example.bank.payment.PaymentApplication` | bank-payment | 18083 | 代发批次、支付明细与渠道调用编排 |
| bank-channel-mock | `com.example.bank.channelmock.ChannelMockApplication` | bank-channel-mock | 18084 | 模拟外部渠道：付款、查单、回执、对账文件与结算回执 |
| bank-clearing | `com.example.bank.clearing.ClearingApplication` | bank-clearing | 18085 | 日切编排、三方对账、差错复核与结算清单 |

所有服务默认只监听 `127.0.0.1`。端口在各自的 `application.yml` 中用环境变量覆盖：

| 模块 | 环境变量 | 默认值 |
| --- | --- | ---: |
| bank-gateway | `BANK_GATEWAY_PORT` | 18080 |
| bank-iam | `BANK_IAM_PORT` | 18081 |
| bank-ledger | `BANK_LEDGER_PORT` | 18082 |
| bank-payment | `BANK_PAYMENT_PORT` | 18083 |
| bank-channel-mock | `BANK_CHANNEL_MOCK_PORT` | 18084 |
| bank-clearing | `BANK_CLEARING_PORT` | 18085 |

示例（临时端口复验，只在当前终端生效）：

```powershell
$env:BANK_LEDGER_PORT = '28082'
java -jar bank-ledger\target\bank-ledger-0.1.0-SNAPSHOT.jar
```

## 3. 工具链与 Java 版本切换

本机默认终端 `java` 为 JDK 25，工程要求 JDK 17，Maven 3.9.x。A00 实际使用的路径：

- JDK：`D:\soft\openjdk17`（17.0.2）
- Maven：`D:\soft\Maven\apache-maven-3.9.16`（3.9.16）

只在当前 PowerShell 终端设置，不改系统环境变量、不改 `settings.xml`：

```powershell
$env:JAVA_HOME = 'D:\soft\openjdk17'
$env:Path = "$env:JAVA_HOME\bin;D:\soft\Maven\apache-maven-3.9.16\bin;$env:Path"
java -version
mvn.cmd -version
```

换新终端后需要重新设置。若本机另有可用的 JDK 17 / Maven 3.9.x，替换为实际路径即可，并在报告中记录。

## 4. 构建与测试

在仓库根目录 `D:\java--files\Bank` 下执行：

```powershell
mvn.cmd -B clean verify
```

- 期望 reactor 共 8 项：`bank-parent` 加上 7 个子模块。
- 六个可执行模块各有一个测试类、两个测试方法：健康端点返回 HTTP 200 且 `status=UP`、响应体只有 `status`；`/actuator/env` 返回 404。
- 测试用 `@SpringBootTest(webEnvironment = RANDOM_PORT)` 在随机端口启动真实上下文，不依赖固定端口、外部服务、数据库或用户密码。
- `bank-contracts` 没有测试，surefire 对它是空跑。
- 只在构建期间联网下载依赖；离线诊断可加 `-o`，失败时先确认本地 Maven 仓库是否已有对应构件。

单模块测试：

```powershell
mvn.cmd -B -pl bank-ledger test
```

只打包单个模块（依赖父 POM 已在本地仓库或处于同一 reactor）：

```powershell
mvn.cmd -B -pl bank-ledger -am package
```

## 5. 单模块启动与健康检查

先完成 `mvn.cmd -B clean verify`，再在仓库根目录执行：

```powershell
java -jar bank-ledger\target\bank-ledger-0.1.0-SNAPSHOT.jar
```

另开一个终端检查：

```powershell
Invoke-WebRequest -Uri 'http://127.0.0.1:18082/actuator/health' -UseBasicParsing
```

期望 HTTP 200，响应体 `{"status":"UP"}`。其他模块把端口换成第 2 节的表即可（bank-gateway 18080、bank-iam 18081、bank-payment 18083、bank-channel-mock 18084、bank-clearing 18085）。

只暴露 `health`，`show-details` 与 `show-components` 均为 `never`。

## 6. 停止

在运行 jar 的终端按 `Ctrl+C` 即可停止。

若在后台启动，必须先核对 PID 再只停止自己启动的进程，不能按进程名误杀其他 Java 进程：

```powershell
$p = Start-Process -FilePath 'java' -ArgumentList '-jar','bank-ledger\target\bank-ledger-0.1.0-SNAPSHOT.jar' -PassThru -WindowStyle Hidden
# 验证后只停止这个 PID
Stop-Process -Id $p.Id
```

启动前建议确认默认端口空闲：

```powershell
Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue |
    Where-Object { $_.LocalPort -ge 18080 -and $_.LocalPort -le 18085 } |
    Select-Object LocalAddress, LocalPort, OwningProcess
```

## 7. 常见问题

| 现象 | 原因与处理 |
| --- | --- |
| `UnsupportedClassVersionError` 或编译报 `release version 17 not supported` | 当前终端仍在使用默认 JDK 25 以外的版本或未设置 `JAVA_HOME`；按第 3 节设置并重新打开终端 |
| `mvn` 不是可识别的命令 | 未把 `D:\soft\Maven\apache-maven-3.9.16\bin` 加入当前终端 `Path`；使用完整路径或按第 3 节设置 |
| `Port 18082 was already in use` | 默认端口被占用；不要杀占用者，改用对应环境变量临时端口复验，并在报告中记录冲突 |
| 首次构建下载依赖失败 | 检查网络与 `~/.m2/settings.xml` 中的镜像；可用 `mvn.cmd -B -o clean verify` 判断是否只是离线缓存缺失 |
| 启动后访问 `/actuator/health` 返回 404 | 确认请求地址是 `http://127.0.0.1:<端口>/actuator/health`，并等待日志出现 `Started ...Application` |
| `bank-contracts` 的 jar 无法 `java -jar` 启动 | 预期行为：它是普通 jar，不是可执行应用，没有主类清单 |
| 修改端口环境变量后仍监听旧端口 | 环境变量只在设置它的那个终端生效；确认在同一终端启动进程 |

## 8. 清理

构建产物都在各模块 `target/` 下，已被 `.gitignore` 忽略：

```powershell
mvn.cmd -B clean
```

A00 不使用数据库、中间件、容器或外部服务，没有额外的运行数据需要清理。
