# A00 工程骨架实施报告

- 任务编号：A00（仅工程骨架，不实现任何银行业务）
- 实施角色：DeepSeek Harness（工程实施 Agent）
- 实际工作目录：`D:\java—files\Bank`（注：A00 实施后目录已重命名为 `D:\java--files\Bank`，下文保留当时真实执行记录）
- 报告生成时间：2027-01-01（Asia/Shanghai）
- 状态：**已通过 Codex 独立验收（A00）**，结论与来源见第 14 节；第 13 节"等待验收"为实施当轮的历史记录。

## 1. 结论摘要

- 已在该目录创建 Maven 单仓多模块工程：`com.example.bank:bank-parent:0.1.0-SNAPSHOT`（pom）加 7 个子模块，共 8 个 reactor 项；Java 17、UTF-8、Spring Boot 3.5.16。
- `mvn.cmd -B clean verify`（JDK 17.0.2，Maven 3.9.16）退出码 **0**，8 个 reactor 项全部 SUCCESS。
- 6 个可执行模块各 2 个测试，共 **12 个测试，通过 12，失败 0，错误 0，跳过 0**；`bank-contracts` 无测试。
- 6 个可执行 jar 均以 `java -jar` 在默认端口真实启动成功，`/actuator/health` 均返回 **HTTP 200** 且响应体为 `{"status":"UP"}`；`/actuator/env` 均返回 404。验证后只停止了本轮启动的 PID，无残留进程和端口监听。
- `bank-contracts` 为普通 jar（无 `Main-Class`、无 `BOOT-INF`，`java -jar` 退出码 1），未引入任何 Spring/Web/业务依赖。
- 仓库已 `git init`（分支 `main`），**无提交、无远端、未推送**；所有 `target/` 被 `.gitignore` 忽略。
- 未发现需要 Codex 裁决的架构偏离或未解决问题；未验证项见第 11 节。

## 2. 基线与工作目录确认

- 实施前目录内容：只有 `README.md` 和 `docs/`（`docs/00-core.md`、`01-ledger.md`、`02-clearing.md`、`03-services.md`、`04-platform.md`、`05-operations.md`、`agents/plan.md`、`agents/A00-bootstrap.md`），无任何代码、`pom.xml`、`target/`，`D:\java—files` 下无其他项目。
- 实施前不是 Git 仓库（`git status` 报 `not a git repository`）；按任务书在本目录执行 `git init -b main`，未提交、未添加远端、未推送。
- 原有 9 个文件（`README.md` 与 8 个设计/任务文档）未改动；`docs/agents` 未改动。
- 本机默认终端 `java` 为 JDK 25（`java version "25" 2025-09-16 LTS`），仅在本轮 PowerShell 进程中切换到 JDK 17，未修改系统环境变量或 Maven `settings.xml`。

## 3. 工具链与版本输出（本轮真实输出）

```text
$env:JAVA_HOME = 'D:\soft\openjdk17'
$env:Path = "$env:JAVA_HOME\bin;D:\soft\Maven\apache-maven-3.9.16\bin;$env:Path"

> java -version
openjdk version "17.0.2" 2022-01-18
OpenJDK Runtime Environment (build 17.0.2+8-86)
OpenJDK 64-Bit Server VM (build 17.0.2+8-86, mixed mode, sharing)

> mvn.cmd -version
Apache Maven 3.9.16 (2bdd9fddda4b155ebf8000e807eb73fd829a51d5)
Maven home: D:\soft\Maven\apache-maven-3.9.16
Java version: 17.0.2, vendor: Oracle Corporation, runtime: D:\soft\openjdk17
Default locale: zh_CN, platform encoding: GBK
OS name: "windows 11", version: "10.0", arch: "amd64", family: "windows"
```

依赖解析实际版本（来自 `mvn dependency:tree` 输出）：Spring Boot starters `3.5.16`、`spring-webflux` `6.2.19`、`reactor-netty-http` `1.2.18`、`reactor-core` `3.7.19`、`netty-codec-http` `4.1.135.Final`、`jackson-databind` `2.21.4`、`logback-classic` `1.5.34`；嵌入式容器：**5 个 MVC 服务**（bank-iam、bank-ledger、bank-payment、bank-channel-mock、bank-clearing）使用 Tomcat `10.1.55`，**1 个 WebFlux 网关**（bank-gateway）使用 Netty（分别来自各服务启动日志）。

环境说明：本地 Maven 仓库已有 Spring Boot 3.5.16 的 MVC/Actuator/Test 构件，但原先**没有** `spring-boot-starter-webflux` 及其传递依赖。本轮通过本机 `~/.m2/settings.xml` 中既有的 aliyun 镜像在线解析下载（对 `spring-boot-starter-webflux-3.5.16.pom` 的 HEAD 请求返回 200），未改动 `settings.xml`，未清理任何缓存。

## 4. 变更文件清单

本轮新建 **38 个受控文件**（37 个骨架文件 + 本报告），全部位于 `D:\java—files\Bank`：

根目录：

- `pom.xml` — 父工程（继承 `spring-boot-starter-parent:3.5.16`；`java.version=17`、UTF-8；7 个 `<module>`；`dependencyManagement` 仅登记 `bank-contracts` 版本，不统一引入任何依赖）
- `.gitignore` — 忽略 `target/`、IDE 与系统文件
- `.editorconfig` — UTF-8、LF、4 空格（yml 2 空格）

`bank-contracts`（普通 jar）：

- `bank-contracts/pom.xml`
- `bank-contracts/README.md`
- `bank-contracts/src/main/java/com/example/bank/contracts/package-info.java`

`bank-gateway`（WebFlux，18080）：

- `bank-gateway/pom.xml`
- `bank-gateway/README.md`
- `bank-gateway/src/main/java/com/example/bank/gateway/GatewayApplication.java`
- `bank-gateway/src/main/resources/application.yml`
- `bank-gateway/src/test/java/com/example/bank/gateway/GatewayApplicationTests.java`

`bank-iam`（Spring MVC，18081）：

- `bank-iam/pom.xml`
- `bank-iam/README.md`
- `bank-iam/src/main/java/com/example/bank/iam/IamApplication.java`
- `bank-iam/src/main/resources/application.yml`
- `bank-iam/src/test/java/com/example/bank/iam/IamApplicationTests.java`

`bank-ledger`（Spring MVC，18082）：

- `bank-ledger/pom.xml`
- `bank-ledger/README.md`
- `bank-ledger/src/main/java/com/example/bank/ledger/LedgerApplication.java`
- `bank-ledger/src/main/resources/application.yml`
- `bank-ledger/src/test/java/com/example/bank/ledger/LedgerApplicationTests.java`

`bank-payment`（Spring MVC，18083）：

- `bank-payment/pom.xml`
- `bank-payment/README.md`
- `bank-payment/src/main/java/com/example/bank/payment/PaymentApplication.java`
- `bank-payment/src/main/resources/application.yml`
- `bank-payment/src/test/java/com/example/bank/payment/PaymentApplicationTests.java`

`bank-channel-mock`（Spring MVC，18084）：

- `bank-channel-mock/pom.xml`
- `bank-channel-mock/README.md`
- `bank-channel-mock/src/main/java/com/example/bank/channelmock/ChannelMockApplication.java`
- `bank-channel-mock/src/main/resources/application.yml`
- `bank-channel-mock/src/test/java/com/example/bank/channelmock/ChannelMockApplicationTests.java`

`bank-clearing`（Spring MVC，18085）：

- `bank-clearing/pom.xml`
- `bank-clearing/README.md`
- `bank-clearing/src/main/java/com/example/bank/clearing/ClearingApplication.java`
- `bank-clearing/src/main/resources/application.yml`
- `bank-clearing/src/test/java/com/example/bank/clearing/ClearingApplicationTests.java`

文档：

- `docs/implementation/A00-runbook.md` — 目录、用途、端口、构建、单模块启动/停止、常见问题、Java 版本切换
- `docs/implementation/A00-report.md` — 本报告

未修改：`README.md`、`docs/00-core.md`、`docs/01-ledger.md`、`docs/02-clearing.md`、`docs/03-services.md`、`docs/04-platform.md`、`docs/05-operations.md`、`docs/agents/plan.md`、`docs/agents/A00-bootstrap.md`。未新增任何 SQL、迁移、前端、CI、容器配置、业务类、DTO、DAO、Controller 或跳过测试的配置。

## 5. 构建结果

在 `D:\java—files\Bank` 执行（JDK 17.0.2，Maven 3.9.16）：

```powershell
mvn.cmd -B clean verify
```

- **退出码：0**
- 构建日志关键行：`[INFO] BUILD SUCCESS`，`Total time: 01:31 min`，`Finished at: 2027-01-01T00:02:20+08:00`；日志中无 `[ERROR]` 行。
- Reactor 摘要（来自本次日志）：

```text
[INFO] Reactor Summary for bank-parent 0.1.0-SNAPSHOT:
[INFO] bank-parent ........................................ SUCCESS [  0.439 s]
[INFO] bank-contracts ..................................... SUCCESS [  4.792 s]
[INFO] bank-gateway ....................................... SUCCESS [ 51.027 s]
[INFO] bank-iam ........................................... SUCCESS [  7.235 s]
[INFO] bank-ledger ........................................ SUCCESS [  6.657 s]
[INFO] bank-payment ....................................... SUCCESS [  7.234 s]
[INFO] bank-channel-mock .................................. SUCCESS [  6.700 s]
[INFO] bank-clearing ...................................... SUCCESS [  7.109 s]
[INFO] BUILD SUCCESS
```

- 各模块编译参数：通过父 POM 的 `java.version=17` 由 Spring Boot 父级插件管理以 Java 17 编译（jar 清单 `Build-Jdk-Spec: 17`，启动日志 `using Java 17.0.2`）。
- 网关耗时较长是因为首次从镜像下载 WebFlux/Reactor Netty 传递依赖。
- 只读审计命令 `mvn.cmd -B '-DskipTests' dependency:tree` 退出码 0、`BUILD SUCCESS`（仅用于核对依赖，不写入 POM；该命令使用了 Maven 依赖插件 3.8.1）。

## 6. 自动化测试结果

测试设计：每个可执行模块一个测试类，`@SpringBootTest(webEnvironment = RANDOM_PORT)` 在随机端口启动真实 Spring 上下文，使用 `java.net.http.HttpClient` 发起真实 HTTP 请求；不依赖固定端口、数据库、中间件、外部服务或用户密码。每个测试类两个方法：

- `healthEndpointReportsUp`：`GET /actuator/health` 断言 HTTP 200、JSON `status=UP`，且响应体只有 `status` 一个字段（不展示组件/明细）。
- `actuatorEndpointOtherThanHealthIsNotExposed`：`GET /actuator/env` 断言 HTTP 404（只暴露 health）。

| 模块 | 测试类 | 测试数 | 通过 | 失败 | 错误 | 跳过 | surefire 耗时 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| bank-gateway | `com.example.bank.gateway.GatewayApplicationTests` | 2 | 2 | 0 | 0 | 0 | 4.204 s |
| bank-iam | `com.example.bank.iam.IamApplicationTests` | 2 | 2 | 0 | 0 | 0 | 4.404 s |
| bank-ledger | `com.example.bank.ledger.LedgerApplicationTests` | 2 | 2 | 0 | 0 | 0 | 4.201 s |
| bank-payment | `com.example.bank.payment.PaymentApplicationTests` | 2 | 2 | 0 | 0 | 0 | 4.640 s |
| bank-channel-mock | `com.example.bank.channelmock.ChannelMockApplicationTests` | 2 | 2 | 0 | 0 | 0 | 4.279 s |
| bank-clearing | `com.example.bank.clearing.ClearingApplicationTests` | 2 | 2 | 0 | 0 | 0 | 4.417 s |
| bank-contracts | —（普通 jar，无测试） | 0 | — | — | — | — | — |
| **合计** | | **12** | **12** | **0** | **0** | **0** | |

来源：各模块 `target/surefire-reports/*.txt` 与 `TEST-*.xml`，以及构建日志中的 `Tests run:` 行。未跳过、未注释、未禁用任何测试。

## 7. 六个服务真实启动与健康检查

方式：JDK 17 的 `java.exe -jar <模块>\target\<模块>-0.1.0-SNAPSHOT.jar`，工作目录 `D:\java—files\Bank`，逐个启动、验证、停止；启动前确认默认端口无监听。健康请求：`GET http://127.0.0.1:<端口>/actuator/health`。

| 服务 | 本次 PID | 实际监听 | `/actuator/health` | 响应体 | `/actuator/env` | 启动日志（摘录） | 启动耗时 | 停止后 |
| --- | ---: | --- | --- | --- | --- | --- | ---: | --- |
| bank-gateway | 23436 | `127.0.0.1:18080` | HTTP 200 | `{"status":"UP"}` | 404 | `Netty started on port 18080 (http)` | 2.915 s | 进程已退出，端口已释放 |
| bank-iam | 31332 | `127.0.0.1:18081` | HTTP 200 | `{"status":"UP"}` | 404 | `Tomcat started on port 18081 (http) with context path '/'` | 2.637 s | 进程已退出，端口已释放 |
| bank-ledger | 31152 | `127.0.0.1:18082` | HTTP 200 | `{"status":"UP"}` | 404 | `Tomcat started on port 18082 (http) with context path '/'` | 2.826 s | 进程已退出，端口已释放 |
| bank-payment | 14668 | `127.0.0.1:18083` | HTTP 200 | `{"status":"UP"}` | 404 | `Tomcat started on port 18083 (http) with context path '/'` | 2.860 s | 进程已退出，端口已释放 |
| bank-channel-mock | 30804 | `127.0.0.1:18084` | HTTP 200 | `{"status":"UP"}` | 404 | `Tomcat started on port 18084 (http) with context path '/'` | 2.694 s | 进程已退出，端口已释放 |
| bank-clearing | 15128 | `127.0.0.1:18085` | HTTP 200 | `{"status":"UP"}` | 404 | `Tomcat started on port 18085 (http) with context path '/'` | 2.976 s | 进程已退出，端口已释放 |

- 响应头 `Content-Type: application/vnd.spring-boot.actuator.v3+json`；响应体经解码为 `{"status":"UP"}`（无 `components`/`details`）。
- 启动日志全部显示 `using Java 17.0.2`、`Started <Xxx>Application ...`。
- 进程命令行核对示例：`"D:\soft\openjdk17\bin\java.exe" -jar "D:\java—files\Bank\bank-gateway\target\bank-gateway-0.1.0-SNAPSHOT.jar"`；其余 5 个仅 jar 路径不同。
- 网关另有一次早期探测（PID 16296）同样返回 HTTP 200、监听 `127.0.0.1:18080`；随后为统一采集可读响应体复跑了上表记录的那次（PID 23436）。两次都已停止。
- 停止方式：`Stop-Process -Id <本次PID> -Force`，随后核对进程不存在、端口无监听。未按进程名杀进程，未触碰任何非本轮启动的进程（启动前本机没有 `java.exe` 进程）。
- 进程均为逐个启动并已停止；**未做 6 个服务同时常驻的验证**（任务书未要求，见第 11 节）。

### 端口环境变量覆盖验证

对 `bank-clearing` 在当前 PowerShell 进程内设置 `BANK_CLEARING_PORT=28085` 后启动（PID 23216）：

- 监听 `127.0.0.1:28085`；`GET http://127.0.0.1:28085/actuator/health` → HTTP 200、`{"status":"UP"}`；
- 启动日志 `Tomcat started on port 28085 (http)`；默认端口 18085 无监听；
- 停止后进程已退出。

## 8. 产物检查

### 8.1 产物清单（`clean verify` 后，`target/` 下共 7 个 jar）

| 文件 | 大小（字节） | 类型 |
| --- | ---: | --- |
| `bank-contracts\target\bank-contracts-0.1.0-SNAPSHOT.jar` | 2,374 | 普通 jar |
| `bank-gateway\target\bank-gateway-0.1.0-SNAPSHOT.jar` | 27,008,712 | Spring Boot 可执行 jar |
| `bank-iam\target\bank-iam-0.1.0-SNAPSHOT.jar` | 23,765,821 | Spring Boot 可执行 jar |
| `bank-ledger\target\bank-ledger-0.1.0-SNAPSHOT.jar` | 23,765,860 | Spring Boot 可执行 jar |
| `bank-payment\target\bank-payment-0.1.0-SNAPSHOT.jar` | 23,765,891 | Spring Boot 可执行 jar |
| `bank-channel-mock\target\bank-channel-mock-0.1.0-SNAPSHOT.jar` | 23,765,979 | Spring Boot 可执行 jar |
| `bank-clearing\target\bank-clearing-0.1.0-SNAPSHOT.jar` | 23,765,907 | Spring Boot 可执行 jar |

### 8.2 `bank-contracts` 普通 jar 检查

- jar 条目仅：`META-INF/MANIFEST.MF`、`com/example/bank/contracts/package-info.class`、`META-INF/maven/com.example.bank/bank-contracts/pom.xml` 与 `pom.properties`；**无 `BOOT-INF/`，无 `org/springframework/boot/loader/`**。
- 清单内容：`Manifest-Version: 1.0`、`Created-By: Maven JAR Plugin 3.4.2`、`Build-Jdk-Spec: 17`、`Implementation-Title: bank-contracts`、`Implementation-Version: 0.1.0-SNAPSHOT`；**无 `Main-Class`、无 `Start-Class`**。
- `java -jar bank-contracts\target\bank-contracts-0.1.0-SNAPSHOT.jar` 退出码 **1**（本地化的"没有主清单属性"错误），符合普通 jar 预期。

### 8.3 六个可执行 jar 清单

| 模块 | `Main-Class` | `Start-Class` | `Spring-Boot-Version` | `BOOT-INF` / loader |
| --- | --- | --- | --- | --- |
| bank-gateway | `org.springframework.boot.loader.launch.JarLauncher` | `com.example.bank.gateway.GatewayApplication` | 3.5.16 | 有 / 有 |
| bank-iam | 同上 | `com.example.bank.iam.IamApplication` | 3.5.16 | 有 / 有 |
| bank-ledger | 同上 | `com.example.bank.ledger.LedgerApplication` | 3.5.16 | 有 / 有 |
| bank-payment | 同上 | `com.example.bank.payment.PaymentApplication` | 3.5.16 | 有 / 有 |
| bank-channel-mock | 同上 | `com.example.bank.channelmock.ChannelMockApplication` | 3.5.16 | 有 / 有 |
| bank-clearing | 同上 | `com.example.bank.clearing.ClearingApplication` | 3.5.16 | 有 / 有 |

## 9. 依赖与越界检查

- 直接依赖（`dependency:tree`，含 test scope）：

| 模块 | 直接依赖 |
| --- | --- |
| bank-gateway | `spring-boot-starter-webflux:3.5.16`、`spring-boot-starter-actuator:3.5.16`、`spring-boot-starter-test:3.5.16 (test)` |
| bank-iam / bank-ledger / bank-payment / bank-channel-mock / bank-clearing | `spring-boot-starter-web:3.5.16`、`spring-boot-starter-actuator:3.5.16`、`spring-boot-starter-test:3.5.16 (test)` |
| bank-parent | 无（pom 父工程） |
| bank-contracts | 无 |

- 依赖树节点数：5 个 MVC 服务各 39 条，网关 57 条，合同模块与父工程 0 条。
- 对整份依赖树日志做禁止构件关键字扫描（`mysql|jdbc|redis|rocketmq|seata|sharding|oracle|xxl|spring-boot-starter-batch|spring-boot-starter-data|mybatis|h2database|spring-cloud|nacos|druid|bcprov|elasticsearch|kafka|rabbit`）：**无命中**。
- 依赖树中不存在任何 `com.example.bank` 应用模块之间的依赖（`com.example.bank:*` 仅出现在各模块自身的工程标题行）。
- 6 个子服务之间无直接依赖，也无组件扫描兄弟包的配置（各 `@SpringBootApplication` 位于各自包，只扫描本包及子包）。
- 对新建的 37 个文件做越界代码关键字扫描（`@RestController|@Controller|@Entity|@Mapper|@Service|jdbc|mysql|redis|rocketmq|seata|@EnableBatch|xxl|sharding|oracle|mybatis|spring-cloud|nacos`）：**无命中**。
- 未设置 `spring.autoconfigure.exclude`，未为启动而全局排除任何自动配置。

## 10. 凭据、残留进程与 git 状态

### 凭据

对新建的 37 个文件做关键字扫描（`password=/:`、`passwd`、`secret=/:`、`api_key`、`access_key`、`private_key`、`BEGIN ... PRIVATE KEY`、`jdbc:`、`mysql://`、`redis://`、`token=/:`）：**无命中**。所有 `application.yml` 只含应用名、监听地址、端口占位符和 Actuator 暴露配置。该扫描只是关键字级自检，不是正式安全审计。

### 残留进程与端口（全部验证之后）

- `java.exe` 进程数：**0**。
- 18080–18085 与 28085 上的 TCP 监听：**0**。
- 由本轮启动的 8 个 java 进程（6 个默认端口 + 1 次网关早期探测 + 1 次端口覆盖验证）均已逐一核对 PID 后停止，启动前本机无 `java.exe` 进程。

### git 状态

- `git init -b main` 已执行；仓库无提交（`git ls-files` 计数为 0）、无远端、未推送。
- `git status --short --untracked-files=all` 在本报告写入前共列出 46 条 `??`：其中 37 个本轮新建骨架文件、9 个原有文档/README；本报告写入后新增 1 条（共 47 条）。**没有 `target/` 下的文件出现在状态中**；7 个模块的 `target/classes` 均被 `git check-ignore` 判定为已忽略。

## 11. 偏离项、未验证项与未解决问题

### 偏离项

- 工程结构、技术选型、端口、模块名与任务书一致，无偏离。
- 范围内的补充：每个测试类多一个"非 health 端点不暴露（`/actuator/env` → 404）"用例；根 POM 的 `dependencyManagement` 仅登记 `bank-contracts` 版本（未作为任何模块的依赖引入）；为 `bank-contracts` 也写了简短模块 README；启动与端口覆盖验证用的临时脚本与日志放在仓库外 `D:\DeepSeekWork\bank-a00-logs\`，不属于交付物。

### 未验证项（写明原因）

1. **非 Windows 环境**：仅在当前 Windows 11 + JDK 17.0.2 + Maven 3.9.16 上构建和运行；Linux/macOS 未验证。
2. **离线构建**：首次构建依赖 aliyun 镜像补齐了本地缺失的 WebFlux 传递依赖；填充缓存后未再执行 `mvn.cmd -B -o clean verify`，离线可复现性未验证。
3. **6 个服务同时并行常驻**：任务书要求逐个启动、验证、停止，本轮按此执行；同时常驻未验证（A00 无跨服务调用需求）。
4. **业务 API、路由、安全、数据库、中间件、前端及后续任务**：按任务书明确未实现、未验证。
5. **正式安全审计/依赖漏洞扫描**：未执行，仅做了关键字级扫描。
6. **默认终端 JDK 25 下构建**：未验证，任务要求使用 JDK 17（已通过仅在当前终端切换实现）。

### 实施过程问题与处理（均为本机终端环境问题，不涉及工程代码变更）

1. 首次构建尝试加入 `-Dstyle.color=never`，被 Windows PowerShell 拆分成非法参数，Maven 报 `Unknown lifecycle phase ".color=never"`（退出码 1，未进入编译）。去掉该参数，按任务书原命令 `mvn.cmd -B clean verify` 重跑成功（退出码 0）。
2. 用 `Start-Process` 启动 jar 时因当前终端环境同时存在 `NO_PROXY` 与 `no_proxy` 触发 PowerShell 参数异常，服务未启动（已确认无任何 java 进程产生）。改用 .NET `ProcessStartInfo` 启动成功。
3. 系统执行策略禁止运行 `.ps1` 文件，改为将临时脚本内容作为当前进程内脚本块执行；未修改系统策略。脚本首次因 GBK 读取 UTF-8 路径字符失效，改为显式 UTF-8 读取后成功；未改动任何系统或用户配置。
4. `mvn.cmd -DskipTests dependency:tree` 审计时通过引号传递 `-D` 参数成功；未修改 POM。

### 未解决问题

- 无阻塞问题，无超出任务范围、需要 Codex 裁决的架构调整。
- 仅有两个环境事实供后续轮次知悉：默认终端为 JDK 25（需按 runbook 切换 JDK 17）；本地缓存原本不含 WebFlux 依赖，首次构建需要网络访问现有 aliyun 镜像（已在 A00 补齐缓存）。

## 12. 复现命令

```powershell
Set-Location 'D:\java--files\Bank'
$env:JAVA_HOME = 'D:\soft\openjdk17'
$env:Path = "$env:JAVA_HOME\bin;D:\soft\Maven\apache-maven-3.9.16\bin;$env:Path"
java -version
mvn.cmd -version
mvn.cmd -B clean verify

# 逐个启动并验证（另开终端请求；Ctrl+C 停止）
& "$env:JAVA_HOME\bin\java.exe" -jar 'bank-gateway\target\bank-gateway-0.1.0-SNAPSHOT.jar'
Invoke-WebRequest -Uri 'http://127.0.0.1:18080/actuator/health' -UseBasicParsing
```

注：第 12 节复现命令使用当前工程目录 `D:\java--files\Bank`；A00 当轮实际执行时的目录为 `D:\java—files\Bank`，该历史执行路径保留在第 2、5、7 等节，未改写。

其余端口：bank-iam 18081、bank-ledger 18082、bank-payment 18083、bank-channel-mock 18084、bank-clearing 18085。更多说明见 `docs/implementation/A00-runbook.md`。

本轮原始日志（仓库外，仅作本轮证据，非交付物）：`D:\DeepSeekWork\bank-a00-logs\verify.log`、`dependency-tree.log`、`run-bank-*.txt`、`launch-check.ps1`。

## 13. 停止点

A00 已完成实施与自测，**等待 Codex 独立验收**。未开始 A01，未提交 git，未推送，未改动设计文档。

## 14. Codex 独立验收结论（A00）

- 验收结论：**通过**（A00 工程骨架）。
- 结论原文（转录）：

  > Codex 已独立验收 A00 工程通过。实际工程目录 D:\java--files\Bank（两个半角短横线），只在此项目实施。JDK 17 离线构建 8 项成功、12 项测试全过，六个 jar 同时启动 health 均 200 UP、env 均 404，全部已停。

- 来源：Codex 于 2027-01-01 在原 Bank 会话中下发的 A01 派单消息。完整复验记录见 [A00 工程骨架独立验收](../agents/A00-review.md)。
- 后续：已按负责人指令在当前工程目录 `D:\java--files\Bank` 开始 A01，A01 的范围与结果见 `docs/implementation/A01-report.md`（A01 是否通过以 Codex 独立验收为准）。
