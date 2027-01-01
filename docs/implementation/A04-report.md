# A04 身份、授权和网关实施报告

- 任务编号：A04（前置 A03-R1 复验通过）。范围：`bank-contracts` 身份协议、`bank-iam`、`bank-gateway`、`bank-ledger` 鉴权适配与测试配置、必要 IAM 独立迁移、本报告。
- 状态：**待 Codex 独立验收**。未进入 A05；未提交、未推送；未改根 `README.md`、验收记录、`docs/agents/*`、根 POM、历史迁移（ledger V1–V5 未动）与其他模块。

## 1. 结论摘要

- **版本与兼容依据（实测）**：JDK 17.0.2、Maven 3.9.16、Spring Boot **3.5.16**。Spring Cloud BOM **2025.0.3**（Maven Central 元数据确认存在）管理 `spring-cloud-gateway 4.3.5`、`spring-cloud-commons 4.3.3`；Gateway 采用 `spring-cloud-starter-gateway` 4.3.5 + `spring-boot-starter-data-redis-reactive` 3.5.16。实际 `clean verify` 与独立 JAR 运行均通过（Netty 18090、路由/过滤器生效）；4.3.5 启动仅警告旧 artifact 已弃用（建议下一大版本迁 `spring-cloud-starter-gateway-server-webflux`，本轮不改）。IAM 用 `spring-boot-starter-security` 3.5.16（BCryptPasswordEncoder 强度 10）+ JDBC。
- **身份/令牌**：`bank-contracts` 新增 HS256 紧凑令牌协议 `TokenCodec`、`PrincipalClaims`、`AuthHeaders`、`TokenException`。IAM BCrypt 登录签发短期令牌（默认 300s，可配），校验签名、算法、签发者 `bank-iam`、受众（`bank-gateway`/`bank-ledger`/`bank-iam`）与有效期/签发时间；密钥只来自环境变量，缺省空值 fail-closed 503（无测试密钥进入主配置/迁移）。
- **网关信任边界**：Spring Cloud Gateway 路由 `/v1/auth/**`、`/v1/admin/**` → IAM，其他 `/v1/**` → ledger。全局过滤器先清除所有外部 `X-Auth-*`、`X-Client-Id`、`X-Tenant-Id`、`X-Internal-Token`、`X-Forwarded-*`，再本地验签并调 IAM introspection（撤销/授权版本/当前角色与授权）；仅由可信令牌推导 `X-Client-Id=认证租户` 与 `X-Auth-*` 注入值。下游 ledger **不信任任何网关注入头**：直连时同样本地验签 + IAM introspection + 本地资源授权，且强制覆盖自报 `X-Client-Id=认证租户`。
- **撤权即时生效**：IAM `authz_version` 在撤销授权/撤销主体时递增；gateway 与 ledger 每次请求都调 `/internal/v1/authz/introspect`（需服务间内部密钥，常量时间比较），旧令牌立即 401 `TOKEN_REVOKED`；重新登录后按最新授权判定（撤权后的 Enterprise B 读/转该账户 403；被撤主体登录 403 `PRINCIPAL_NOT_ACTIVE`）。
- **Redis 限流与请求防重放（真实隔离 Redis 5.0.14.1，127.0.0.1:16379）**：按 `租户 + 路由` 固定窗口计数（默认 60/10s，E2E 设 40/30s），超限 429 `RATE_LIMITED`；写命令要求 `Idempotency-Key`（8–64 位），Redis `SET NX EX` 短期防重（默认 600s，可配），重复键 409 `REQUEST_REPLAYED`。**与业务幂等分离**：换新 `Idempotency-Key` + 原 `transferNo` 同内容 → ledger 重放原凭证；异内容 → 409 `IDEMPOTENCY_CONFLICT`。**Redis 故障**：写命令 503 `REPLAY_GUARD_UNAVAILABLE`（fail-closed，无 DB 副作用）；已授权 GET 查账/查单继续 200（限流器对只读 fail-open，不绕过写命令防重放）。Redis 重启（空内存）后原 `Idempotency-Key`+原业务号成功且只入账一次；新 key 同号回放原凭证，余额不再变化。
- **统一错误与脱敏审计**：IAM、Gateway、Ledger（鉴权过滤器）错误统一 `{code,message,traceId,bizNo,retryable}`；IAM 审计记录登录成功/失败、管理操作/拒绝（含 `ADMIN_ACCESS DENIED`，拒绝审计用 REQUIRES_NEW 独立提交，避免随 403 回滚丢失）；ledger 对 403 拒绝写 `audit_log(ACCESS_DENIED)`。审计脱敏扫描（合成口令、`Bearer`、`eyJ` 片段）为 0,0；排除 Spring Security 默认随机口令日志生成。
- **验证**：最终全仓 `mvn -B clean verify` **退出码 0**，8 项 SUCCESS，**88/88 测试**（contracts 5、gateway 2、iam 2、ledger 73、payment 2、channel-mock 2、clearing 2），0 失败/0 错误/0 跳过，1:11 min。新增真实链路 E2E（隔离 MySQL + Redis + IAM/Gateway/Ledger 独立 JAR 端口 18091/18090/18092）**98 项检查全部通过（退出码 0）**。

## 2. 权限矩阵（ledger 适配层实际执行；gateway 仅做认证/租户推导与限流防重放，资源授权在服务端）

角色：`ENTERPRISE_OPERATOR`、`PERSONAL_CUSTOMER`、`TELLER`、`OPS_MAKER`、`OPS_CHECKER`、`AUDITOR`、`ADMIN`。授权来自 IAM `iam_grant(CUSTOMER|ACCOUNT)`；`accountGrant` = 账户 ID 直接匹配或账户所属 `customer_id` 命中。`ADMIN` 对 ledger 所有 `/v1/**` 默认拒绝（无资金/查账权，仅 IAM 管理）。

| 入口 | 允许角色 | 资源/归属约束（E2E 实测） |
| --- | --- | --- |
| POST `/v1/customers`、`/v1/accounts`（开户） | TELLER | 企业操作员被拒 403；柜员经网关成功开户 |
| GET `/v1/accounts/{id}/balance`、`/entries`（查账） | ENTERPRISE_OPERATOR、PERSONAL_CUSTOMER、TELLER、OPS_MAKER、OPS_CHECKER、AUDITOR（非 ADMIN） | 需 `accountGrant`；EntA 读自己 200 / 读 EntB、个人 403；EntB 读 EntA 403；个人读自己 200 / 读 EntA 403；Ops maker 有授权 200；Ops checker 无授权 403；Auditor 有授权 200；Admin 403 |
| POST `/v1/transfers` | ENTERPRISE_OPERATOR、PERSONAL_CUSTOMER | 付款账户需 `accountGrant`；EntA 付自己 200、用未授权 B 付款 403；EntB 付自己 200；个人付自己 200、用 A 付款 403；柜员/Ops/Auditor/Admin 均 403 |
| POST `/v1/holds`、`/holds/{id}/releases`、GET `/holds/{id}` | 写：ENTERPRISE_OPERATOR/PERSONAL_CUSTOMER/TELLER；读：READERS | 需冻结账户 `accountGrant`；EntB 冻结 EntA 403；Auditor 冻结 403 |
| POST `/v1/accounts/{id}/restrictions`、`/closures` | TELLER | 需 `accountGrant`；仅柜面角色（本 E2E 未单列该两入口正例，规则与代码路径同授权过滤器） |
| POST `/v1/tills`、`GET /tills/{id}`、`POST /tills/{id}/sessions`、`/closures` | TELLER | `tellerId`/钱箱 `teller_ref`/班次 `teller_ref` 必须等于认证主体；TELLER-01 以 TELLER-02 开钱箱/开班 403 |
| POST `/v1/cash-deposits`、`/v1/cash-withdrawals`、`/cash-withdrawals/{slipNo}/delivery`、GET `/cash-withdrawals/{slipNo}` | TELLER | 需账户 `accountGrant` 且班次/单据所属钱箱归认证柜员；柜员存 A（已授权）200、存 B（未授权）403 |
| GET `/v1/transactions/{bizNo}?type=...` | READERS（非 ADMIN） | 调用方范围 = 认证租户（`X-Client-Id` 覆盖为认证租户）；同租户可重试查原结果；EntB 查 EntA 交易 404；直连同令牌同样 404 |
| 其他 `/v1/**`（未映射受保护入口） | 默认拒绝 | 403 `ACCESS_DENIED` |

令牌/边界负例（E2E 与 ledger JUnit 实测）：无令牌 + 伪造 `X-Client-Id`/`X-Auth-Subject`/`X-Auth-Roles` → 401 `UNAUTHENTICATED`（不信任自报头）；篡改签名 → 401 `INVALID_TOKEN`；过期 → 401 `TOKEN_EXPIRED`（网关与直连 ledger 均验）；错误受众 `bank-payment` → 401 `INVALID_AUDIENCE`（网关与直连）；错误签发者 → 401 `INVALID_ISSUER`；直连 ledger 持有效 EntA 令牌读 B → 403、读自己 → 200；IAM 不可用（JUnit 指向不可达 introspection）→ 503 `AUTH_UNAVAILABLE`（`retryable=true`），转账请求零 DB 残留。响应体不回显令牌/口令。

## 3. 变更清单

- **bank-contracts**：`pom.xml`（jackson-databind 编译依赖 + starter-test test 范围）；新增 `AuthHeaders.java`、`PrincipalClaims.java`、`TokenCodec.java`、`TokenException.java`、`src/test/.../TokenCodecTest.java`（5）。
- **bank-iam**：`pom.xml`（security/jdbc/mysql/contracts）；`application.yml`（IAM DB 环境变量、最小密钥占位空值、健康不依赖 DB、排除默认用户自动配置）；新增 `IamProperties/IamSecurityConfig/IamException/ApiError/IamExceptionHandler/IamRepository/IamDtos/IamService/AuthController/InternalAuthController/AdminController`。
- **bank-gateway**：`pom.xml`（Spring Cloud BOM 2025.0.3、starter-gateway、data-redis-reactive、contracts）；`application.yml`（Redis/IAM/Ledger 回环地址、密钥占位、限流/防重参数）；新增 `GatewayProperties`、`GatewayAuthProperties`、`GatewayRoutesConfig`、`GatewaySecurityFilter`；新增 `src/test/resources/e2e/a04-e2e.ps1`（真实链路 E2E 脚本，仅测试资源，非生产配置）。
- **bank-ledger**：`pom.xml`（contracts）；`application.yml`（`bank.auth.*`，`enforce` 默认 true，密钥空值 fail-closed）；`application-test.yml`（**仅 test profile** 显式 `bank.auth.enforce=false` 保留历史 70 个账务测试）；新增 `auth/LedgerAuthProperties`、`auth/LedgerAuthConfiguration`、`auth/LedgerAuthFilter`、`src/test/.../LedgerAuthEnforcementTest.java`（3）。
- **sql/mysql/iam**（新目录）：`V1__iam_schema.sql`（`iam_tenant`、`iam_principal`（BCrypt 散列、`authz_version`、状态）、`iam_role`、`iam_grant`、`iam_auth_audit` 只追加）；`runtime-grants.sql`（iam_auth_audit 仅 SELECT/INSERT；iam_grant 可 DELETE 供撤权；ASCII 注释）。**无测试账号/口令/密钥进入迁移或主配置。**
- 本报告。共 35 个代码/配置/迁移/测试文件 + 报告。未改：根 POM、ledger V1–V5、`sql/mysql/ledger/**`、根 README、`docs/agents/*`、A00–A03-R1 报告、其他模块源码、既有 70 个 ledger 测试。

## 4. 可复验命令、退出码与测试计数

```powershell
Set-Location 'D:\java--files\Bank'
$env:JAVA_HOME='D:\soft\openjdk17'; $env:Path="$env:JAVA_HOME\bin;D:\soft\Maven\apache-maven-3.9.16\bin;$env:Path"
# 隔离 MySQL（自有临时实例 127.0.0.1:13306，随机口令，仓库外 env 文件）
powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action init   # 或 reset
Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-ledger-test-mysql\test-db.env.ps1")
mvn.cmd -B clean verify
# 真实 E2E（需先 package 出 JAR；Redis 已下载到仓库外 D:\DeepSeekWork\bank-a04-tools\redis-5.0.14.1）
powershell -NoProfile -ExecutionPolicy Bypass -File bank-gateway\src\test\resources\e2e\a04-e2e.ps1
```

| 检查 | 退出码 / 结果 |
| --- | --- |
| `mvn.cmd -B -pl bank-contracts,bank-iam,bank-gateway -am test`（含下载依赖） | 0：contracts 5/5、gateway 2/2、iam 2/2 |
| `mvn.cmd -B -pl bank-ledger -am test`（隔离 MySQL 运行） | 0：**ledger 73/73**（原 70 + `LedgerAuthEnforcementTest` 3） |
| 真实 E2E `a04-e2e.ps1`（3 个 JAR + 隔离 Redis + 隔离 MySQL） | **0：PASS=98 FAIL=0**（日志 `D:\DeepSeekWork\bank-a04-logs\e2e-a04.log`） |
| 最终 `mvn.cmd -B clean verify` | **0**，8 项 SUCCESS，**88/88**：contracts 5、gateway 2、iam 2、ledger 73、payment 2、channel-mock 2、clearing 2；0 失败/0 错误/0 跳过；1:11 min；Finished 2027-01-01T17:36:34+08:00（`full-verify-a04.log`） |
| 新增测试耗时 | `TokenCodecTest` 5（0.210 s）、`GatewayApplicationTests` 2（6.977 s）、`IamApplicationTests` 2（4.973 s）、`LedgerAuthEnforcementTest` 3（0.523 s） |

## 5. 真实链路 E2E 证据（合成身份、运行期随机口令/密钥，均不在仓库或正常运行配置）

- 隔离环境：MySQL 8.4.11 临时实例端口 13306（IAM 独立 schema `bank_iam_test`，`bank_iam_app` 最小权限）；Redis 5.0.14.1（`tporadowski/redis` release v5.0.14.1 zip，SHA-256 `018EA18A35876383CBB5F4CD0258ADFC87747CF9D619BCE1CF73A2E36F720CCF`，仅 `127.0.0.1:16379`，无持久化）；IAM/Gateway/Ledger JAR 端口 18091/18090/18092，全部 `127.0.0.1`。
- 身份：两个企业租户 T-ENT-A/T-ENT-B 各 1 名 ENTERPRISE_OPERATOR；个人 T-PER-1；银行运营租户 T-BANK-OPS 下 TELLER-01、OPS_MAKER、OPS_CHECKER、AUDITOR、ADMIN。登录经网关 → IAM BCrypt；错误口令 401 `INVALID_CREDENTIALS`；9 次成功登录、2 次登录拒绝入 IAM 审计。
- 业务链（经网关）：柜员开户（3 客户、3 账户）、开本人钱箱/班次（为他人开钱箱/开班 403）；管理员授予 10 条 CUSTOMER/ACCOUNT 授权（非管理员/审计员调管理接口 403）；柜员现金存入 A=100000 分、P=20000 分（未授权 B 403）；EntA 转账 A→B 3000 元（携带伪造 `X-Client-Id: T-ENT-B`、`X-Auth-Roles: ADMIN` 仍只成功一次，网关清除伪造头）；EntB 转账 B→A 1000 元；个人 P→A 500 元；柜员/经办/复核/审计/管理员尝试资金命令均 403。
- 幂等与防重放：原 `Idempotency-Key` 重发 → 409 `REQUEST_REPLAYED`（网关短期防重）；换新 key 同业务号同内容 → 200 `replayed=true` 同 `journalNo`；同号异内容 → 409 `IDEMPOTENCY_CONFLICT`；同租户可查原单（200 原凭证），跨租户查 404。
- 令牌负例：篡改/过期/错误受众/错误签发者分别 401 `INVALID_TOKEN`/`TOKEN_EXPIRED`/`INVALID_AUDIENCE`/`INVALID_ISSUER`（网关），过期与错误受众在直连 ledger 同样 401；无令牌伪造身份头直连 ledger 401；直连有效令牌仍做资源授权（EntA→B 403、EntA→A 200）与租户隔离（EntB 查 EntA 交易 404）。
- 撤权：撤销 EntB 的 ACCOUNT B 与 CUSTOMER B 授权（版本递增）→ 旧令牌经网关与直连 ledger 均立即 401 `TOKEN_REVOKED`；重新登录后读 B/从 B 转账 403。撤销个人主体 → 旧令牌 401 `TOKEN_REVOKED`，重新登录 403 `PRINCIPAL_NOT_ACTIVE`。
- Redis 故障/恢复：停掉自建 redis-server 后，新转账写命令 503 `REPLAY_GUARD_UNAVAILABLE`（`retryable=true`），DB 中该业务号凭证数 0；已授权 GET 查余额（A=85000）与查单仍 200；以空内存重启 Redis 后，原 key+原业务号成功一次（`replayed=false`），换新 key 同号返回原 `journalNo`（`replayed=true`），A 仅减少一次到 84000。
- 限流：清空 Redis 计数后以 bank-ops 租户在 ledger 路由突刺 55 次 → **200=40、429=15**；429 响应体 `RATE_LIMITED`、`retryable=true`。
- 最终业务 SQL（E2E 结束后）：`A=84000;B=21000;P=15000;till=120000;journals=6;transfers=4;orders=4`（2 笔现金存入 + 4 笔成功转账，防重占位 4 条）；`replay_mismatch=0, unbalanced=0, thin=0, invalid_balance=0`；`audit_log` 权限拒绝 22 条（`ACCESS_DENIED`）；审计泄露扫描（运行期合成口令、`Bearer`、`eyJ` 片段）IAM 0、ledger 0；IAM 审计：`LOGIN SUCCESS=9/DENIED=2`、`ADMIN_GRANT_ADDED=10`、`ADMIN_GRANT_REVOKED=2`、`ADMIN_PRINCIPAL_REVOKED=1`、`ADMIN_CREATE_TENANT=1`、`ADMIN_ACCESS DENIED=2`。

## 6. 实施过程问题与修正（如实记录）

1. `Set-Content -Encoding UTF8`（Windows PowerShell 5.1）给 Java 文件加了 BOM 导致编译失败 → 对新增文件去 BOM（不改内容）；后续文件用无 BOM 写入。
2. Gateway 防重放 `Mono.map` 成功时返回 `null`，Reactor 抛 NPE 致写命令全部 fail-closed 503 → 改返回 `Guard.PASS`；这是 E2E 首轮真实暴露的实现缺陷（当时 79/99 检查通过，修复后 98/98）。
3. IAM `requireAdmin` 拒绝审计在被 `@Transactional` 管理方法回滚时丢失 → 拒绝审计改 `REQUIRES_NEW` 独立提交（E2E 验证 `ADMIN_ACCESS DENIED=2`）。
4. 测试脚本环境问题（非产品缺陷）：E2E 中环境变量 `BANK_AUTH_AUDIENCE` 直绑 `bank.auth.audience` 覆盖 yml，导致 Gateway 期望受众变成整串（通过显式启动前设置修正）；PS 5.1 `HttpWebRequest` 读取部分错误响应体为空 → HTTP 辅助改 `curl.exe` 读落盘；`-SkipHttpErrorCheck`/`Convert.ToHexString`/静态 `RandomNumberGenerator.GetBytes` 在 PS5.1 不可用 → 兼容实现；脚本对 T_OUT 成功后的余额/凭证期望值起初算错、E2E 复用未重置 schema 导致计数翻倍 → 修正期望并在最终重跑前重置 schema；直连过期令牌脚本初用仅 `bank-gateway` 受众令牌（先报 INVALID_AUDIENCE）→ 改用含 `bank-ledger` 受众的过期令牌。
5. IAM 排除 `UserDetailsServiceAutoConfiguration`（启动时 Spring Security 默认生成随机口令并写日志）→ 不再输出任何生成口令。

## 7. 未验项、残余风险与边界

- **未严格先写失败测试再实现**：A04 为先实现组件并同步编写测试；新增 JUnit（contracts 5、ledger auth 3、既有 gateway/iam 健康 2+2）在首次运行即通过，无实现前红灯记录；真实缺陷（Gateway 重放 NPE、IAM 拒绝审计回滚）由 E2E 迭代暴露并修复。与任务要求“先写失败测试”存在流程偏差，如实记录。
- **令牌算法 HS256 共享密钥**：非对称签名/国密属 A05；密钥轮换/多密钥版本未实现；无 refresh token/登出入口；令牌默认 300s 短期；所有服务共享同一签名密钥（经环境变量注入，E2E 运行期随机生成）。
- **调用方范围 = 认证租户**：同一租户内多个主体共享 `X-Client-Id=tenantId` 的幂等/查单作用域（符合“同企业重试可查原结果，跨企业失败”）；个人租户各为独立租户。租户内更细粒度的操作员级幂等隔离未做。
- **IAM introspection 每次请求同步 HTTP 调用**（Gateway WebClient 2s 超时；ledger JDK HttpClient 1s 连接/2s 请求超时）：IAM 不可用时 gateway/ledger 均 fail-closed 503；未做缓存（保证撤权即时），未测高并发下 introspection 性能/连接池耗尽。
- **资源授权在 ledger 过滤器集中实现**：规则覆盖 00-core/05-operations 所列入口；`/v1/tills`、`/v1/holds`、`/v1/accounts` 等已按调用方/角色/归属约束；`restrictions/closures` 的正例在本 E2E 未单列（代码路径与其它账户入口同一授权函数）。A05/A10 的复核/自审（经办不能复核自己申请）尚无对应业务接口，未实现。
- **Redis 限流固定窗口**：非滑动窗口/令牌桶；INCR+EXPIRE 非 Lua 原子（首计数与设过期之间极端失败可能留下无 TTL 键）；多实例共享同一 Redis 计数；仅测试单 Redis。请求防重放键 `租户+路由+Idempotency-Key`，TTL 默认 600s；Redis 重启/键过期后依赖 ledger 数据库业务幂等（已实测仍只扣一次）。Redis 故障时 GET 查询对限流 fail-open（这是“保留授权查单”的要求；限流保护在故障期间对读不生效）。
- **测试载体**：真实链路验证通过 PowerShell 脚本（`a04-e2e.ps1`）驱动独立 JAR 进程，不是 Maven 生命周期内的自动化集成测试；`mvn clean verify` 的 88 项中服务间链路只有 contracts 单测、gateway/iam 健康、ledger 鉴权负例（无 IAM 正链路），E2E 需按第 4 节手工/脚本复跑。E2E 仅 Windows PowerShell 5.1 实测；脚本内含测试专用合成流程与运行期随机口令/密钥，不进入主配置/迁移。
- **E2E 范围**：覆盖两企业/个人/柜员/经办/复核/审计/管理员与授权边界、伪造头、直连、撤权、过期、错误受众、同号异参、429、Redis 中断/恢复、余额/凭证/审计/SQL；未覆盖：令牌在 300s 内自然过期（用同密钥自签过期令牌验证）、IAM 自身故障切换/多实例、Redis 鉴权密码/TLS、跨主机网络、MySQL/Redis 生产配置、性能压测；仅隔离 Windows + JDK 17 + MySQL 8.4.11 + Redis 5.0.14.1（Windows 移植版）实测。

## 8. 清理

- 自建临时 MySQL 实例已 `test-mysql.ps1 -Action stop` 并删除 `%TEMP%\bank-ledger-test-mysql`（独立 datadir、归属标记、随机口令文件）；E2E 脚本 `finally` 停止自己启动的 Redis 与 IAM/Gateway/Ledger JAR；临时目录 `%TEMP%\bank-a04-e2e` 与仓库外下载的 Redis 工具目录 `D:\DeepSeekWork\bank-a04-tools` 已删除。仅保留仓库外日志 `D:\DeepSeekWork\bank-a04-logs\`（E2E 与构建日志，非交付物）。
- 终检：`java=0、redis-server=0、临时 mysqld=0`；13306/16379/18090/18091/18092 无监听；现有 3306 MySQL 服务 Running，PID **6868/8212** 全程未连接未改动；未改全局环境变量（仅在脚本子进程内设置/清除代理与业务变量）。
- `git status --short --untracked-files=all`：本报告写入前 214 条未跟踪记录（写入后 215），其中 `target/` 0；`git ls-files` 0、提交 0、远端 0。未提交、未推送、未进入 A05。
