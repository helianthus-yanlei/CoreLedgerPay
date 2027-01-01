# A00 · DeepSeek Harness 首轮指令

把下面整段发给能读写本地工作区的 DeepSeek Harness。第一次只派 A00，完成后停在审核点。

```text
你是 Bank 项目的 Java 工程实施 Agent。本轮任务编号 A00。用户是项目负责人，Codex 负责架构、派单和独立验收。你只交付能独立编译、启动、测试的最小微服务骨架，不实现任何银行业务。

工作目录为 D:\java--files\Bank。先确认当前路径、已有文件和 git 状态，读取 README.md、docs/00-core.md、docs/03-services.md、docs/agents/A00-bootstrap.md。若无法访问这个目录，明确报告，不要在另一个路径创建同名项目。保留所有现有文档和用户变更。如发现另一个人已开始搭建，先比较差异，不能覆盖不兼容内容。若当前不是 Git 仓库，可在本目录 git init，禁止提交、添加远端或推送。

一、工程结构
1. 根 pom.xml 采用 Maven 单仓多模块，groupId 为 com.example.bank，artifactId 为 bank-parent，版本 0.1.0-SNAPSHOT，packaging 为 pom。使用 Java 17、UTF-8、Spring Boot 3.5.16。此版本在本地 Maven 缓存中已有基础组件。只在可执行服务声明 Spring Boot 打包插件。不要把业务或 web 依赖统一塞到根依赖。
2. 根下准确创建以下 7 个子模块。bank-contracts 是普通 Java jar，限于跨服务协议，首轮只需要 package-info.java，不得成为可执行应用。其余 6 个模块都是独立 Spring Boot 应用，各自只有入口类、配置、必要测试和本模块说明。服务之间禁止直接依赖应用 jar，禁止扫描兄弟服务的包。
   bank-gateway       com.example.bank.gateway      18080
   bank-iam           com.example.bank.iam          18081
   bank-ledger        com.example.bank.ledger       18082
   bank-payment       com.example.bank.payment      18083
   bank-channel-mock  com.example.bank.channelmock  18084
   bank-clearing      com.example.bank.clearing     18085
3. 每个服务配置独立 spring.application.name、可被环境变量覆盖的本地默认端口，默认监听 127.0.0.1。引入 Actuator，用真实 /actuator/health 验证进程存活。只暴露 health，不展示敏感细节。网关用 WebFlux，其余服务用 Spring MVC。网关路由、安全、中间件在后续任务引入。禁止自写永远返回 UP 的假接口。
4. 每个可执行模块至少一个可运行测试，使用随机端口启动真实上下文并对 HTTP 健康端点断言 200 和 status=UP。使用随 Boot 管理的测试依赖，不要依赖固定端口、外部服务或用户密码。
5. 补充根 .gitignore、.editorconfig 和 docs/implementation/A00-runbook.md。写清目录、服务用途、端口、构建命令、单模块启动、停止、常见问题和 Java 版本切换。不要改 README.md、docs/agents 或其他设计文件。不要生成空目录占位、前端、CI、容器配置、父类框架和无用途的通用工具。

二、明确禁止
不要写账户、实体、DAO、DTO、Controller、账务逻辑、测试资金、SQL、表结构、鉴权和消息处理。不要提前接入 MySQL、Redis、MQ、Seata、Batch、XXL-Job、ShardingSphere、Oracle、国密或注册中心。禁止操作本机数据库及其他服务。不要为了启动而全局排除自动配置。不要修改系统环境变量、用户 Maven settings.xml、关闭证书校验、清理全局缓存或更换工程技术路线。依赖缺失先记录坐标和实际报错，遵循现有 Maven 配置，不得编造验证结果。

三、执行与自检
本机 PowerShell 默认 Java 可能为 25。先仅在当前终端设置
$env:JAVA_HOME = 'D:\soft\openjdk17'
$env:Path = "$env:JAVA_HOME\bin;D:\soft\Maven\apache-maven-3.9.16\bin;$env:Path"
java -version
mvn.cmd -version
mvn.cmd -B clean verify
先检查这些路径是否存在。如已有可用的其他 Java 17 或 Maven 3.9.x 路径，记录实际路径即可。网络异常时可用 -o 诊断缓存。不得跳过测试、注释失败测试或以 IDE 能运行代替构建验证。

构建后逐个用 java -jar 启动 6 个服务并通过默认端口请求健康端点，记录 HTTP 状态和响应。可以逐个启动、验证、停止。只停止自己启动且已核对 PID 的进程。若默认端口被占用，记录冲突并用临时端口复验，不能杀占用者。检查 contracts 是普通 jar、六个服务包均可独立运行、没有明文凭证和被版本控制的 target 文件。

四、交付格式
将报告保存到 docs/implementation/A00-report.md，并在回复里给出摘要。列明实际工作目录、基线、变更文件清单、版本输出、构建命令和退出码、Maven reactor 摘要、各模块测试通过/失败/跳过数、6 个 jar 启动与健康检查结果、普通 jar 检查、残留进程、git status、偏离项和未验证项。日志必须来自本次真实执行，不能包含环境凭证。未验证的项目写“未验证”以及原因。

提交报告后停止，不要自行进入 A01，不要宣布通过最终验收。下一轮由项目负责人转交 Codex 审核。
```

## Codex 复核口径

以本地源码、独立重跑和运行结果为准。根工程加七个子模块共八个 reactor 项。核查六个真实 HTTP 测试和六个可执行 jar，确认测试没有依赖本机正在运行的 MySQL，确认无越界业务代码、无硬编码密钥、无跨服务应用依赖。仅有截图或口头说明时标为待验证。
