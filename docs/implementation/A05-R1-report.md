# A05-R1 返修报告（部分完成：密码库外部密钥/严格编码 + 账务敏感字段真实链路已完成；payment/channel-mock 适配与双进程 HTTPS E2E 未完成）

- 任务编号：A05-R1（回应 `docs/agents/A05-review.md`）。**状态：仍为部分交付，未达到 A05 全部验收条件。** 未提交、未推送、未进入 A06。
- 本轮保留 A04 交付的 IAM/Gateway/Ledger 鉴权代码与全部既有测试；A04 独立验收待补，A05 未接入 IAM/网关新路由。不进入 A06。

## 1. 本轮完成并实测

### 1.1 bank-crypto（BC 1.80.2，成熟实现；根 POM 已登记模块）
- **受保护外部密钥装载与轮换**：新增 `KeyRingFiles`（密钥目录仅部署环境/运行时临时目录，仓库外）：`<owner>.sign.<keyId>.priv/pub`（SM2 签名）、`<owner>.enc.<keyId>.priv/pub`（SM2 加密，与签名独立）、`<owner>.data.<keyId>.key`、`<owner>.index.key`、`<owner>.trust.<peer>.sign|enc.<keyId>.pub`（可信公钥显式登记，未登记拒绝）、`<owner>.current.properties`（currentSign/currentEnc/currentData）。`ProtocolKeyRing` 增加从文件装载既有密钥（不重新生成）；`DataKeyRing` 增加由索引密钥+多版本数据密钥恢复的构造。新增 `KeyTool`（`init <dir>` / `rotate <dir> <owner> <newSignId> <newEncId> <newDataId>`，只写外部目录、不打印密钥）。**修正**：轮换时不再重新生成 HMAC 索引密钥（索引密钥独立于数据密钥；否则历史盲索引失配，由 ledger 轮换测试暴露并修复）。
- **启用的密钥版本**：`init` 生成 `v1`；`rotate` 生成新版本并更新对端 trust 文件与 current，旧文件保留。**验证**：重新从文件装载两个协议环后，当前签名/加密使用新版本；旧版本封包仍可验签；指定旧签名密钥版本 `seal(ring, signKeyId, …)` 仍被接受（历史验签）；重启式重载数据密钥环后旧字段按旧 keyId 读取、新写用新 keyId。
- **协议编码与严格解析（`SecureEnvelopeCodec` A05-ENV-1）**：规范串改为**长度前缀** `lp(s)=len:value` 固定顺序拼接（version,sender,receiver,signKeyId,encKeyId,requestNo,timestamp,nonce,wrappedKey,iv,ciphertext），消除分隔符歧义；AAD 绑定除 ciphertext/signature 外的全部头字段；签名覆盖全部字段。严格解析：`STRICT_DUPLICATE_DETECTION`、必须恰为 12 个协议字段（未知/缺失/重复均拒）、字段类型严格（timestamp 仅整数或数字串）、标识字段 `[A-Za-z0-9._-]` 且长度上限、Base64 字段字符集与长度上限（nonce≤128、wrappedKey≤1024、iv≤64、ciphertext≤1e6、signature≤512）；标识含 `|` 等注入字符/超长在 seal 与 open 均拒绝。原有 SM2 签名/密钥封装、SM4-GCM、nonce 防重放、时间窗、收件人/可信公钥校验保持。
- **测试** `BankCryptoTests` **10/10**：原 8 项（SM3 向量、SM2 签名/独立密钥封装、SM4-GCM AAD、签封篡改/密文串换、重放/过期/错收件人/未知签名者/错密钥/版本、字段绑定轮换等）全部保留通过；新增 2 项：①外部密钥文件 init→轮换（双方+ledger 数据密钥）→重新装载模拟重启→历史 v1 封包验签、历史签名密钥版本封签、新写 v2、旧数据密钥字段可读、新写用 data-v2、核对通过；②未知字段/重复字段/标识注入/超长 nonce/错误版本全部拒绝。

### 1.2 bank-ledger 敏感字段真实读写链路（非独立示例）
- **新增 V6 迁移** `sql/mysql/ledger/V6__sensitive_fields.sql`（不改 V1–V5）：`sensitive_field(entity_type, record_id, field_name, protection_version, key_id, iv, ciphertext, mask, blind_index, created_at, updated_at)` 主键 `(entity_type,record_id,field_name)`、盲索引索引；仅存密文/IV/keyId/掩码/HMAC 盲索引，无明文。`runtime-grants.sql` 追加 ASCII 注释的 `GRANT SELECT, INSERT, UPDATE`（**无 DELETE**；测试实际证明运行账号 DELETE 被 MySQL 1142 拒绝）。`test-mysql.ps1 reset` 自动应用 V1–V6（`tables=18`）。
- **`SensitiveFieldService`**：按 `bank.crypto.key-dir`（仓库外受保护目录，运行时/部署提供）装载 `DataKeyRing`；`protectAndStore` 加密并 upsert；`maskFor`、`reveal`（仅内部核对，不暴露 HTTP）、`reconcile`、`findRecordIdsByPlaintext`（HMAC 盲索引等值检索）、`rotateStored`（显式解密旧 keyId 后用当前数据密钥重加密，不返回明文）、`backfillLegacyCustomers`（存量迁移补写，不改写历史 customer 行）、`reconcileCustomers`（客户数/受保护行数/缺失/解密成功/不一致统计与掩码/盲索引一致性核对）、`reloadRing`（模拟重启恢复）。主配置 `bank.crypto.{key-dir,owner,require}`，默认 `require=true` 且无密钥目录时敏感写入 fail-closed 503 `CRYPTO_NOT_CONFIGURED`；`application-test.yml`（仅 test profile）显式 `require=false` 保留既有 73 个账务回归。
- **接入实际客户建档/查询链路（`CustomerService` + `CustomerResponse`）**：启用保护时 `openCustomer` 计算 HMAC-SM3 盲索引，`customer.credential_ref` 仅落不可逆伪名 `PRT-<盲索引前40位>`、`credential_lookup=sha256(type|伪名)`；同一事务内写 `sensitive_field` 密文/掩码/盲索引；同证件再次开户按伪名复用原客户（幂等不重复行）。`CustomerResponse` 新增 `credentialMask`（仅掩码，不回显明文/密文）。历史兼容：按旧查找值 `sha256(type|raw)` 回退命中升级前客户、复用同一 customerId、不改写历史行并补写密文；旧客户可经真实开户接口复用并返回掩码。未启用保护的既有测试/旧行为保持。
- **测试** `SensitiveFieldLedgerIntegrationTest`（真实 Spring Boot HTTP + MySQL，动态属性开启 `require=true` 并指向运行时临时密钥目录，1 项大流程）：经真实 `POST /v1/customers` 建户 → 响应掩码 `SIM…1234`、DB `sensitive_field` 1 行仅密文/IV/keyId=v1/掩码/64 位盲索引、customer.credential_ref 为 `PRT-` 伪名不含明文；`reveal` 与盲索引检索命中；同证件新申请号复用同一客户且行数不变；把密文/IV 复制到另一记录标识 → `FIELD_BINDING_MISMATCH`；插入模拟升级前客户（raw `SIM-REF-…`）→ 迁移前 missing≥1 → `backfillLegacyCustomers` → 核对 `missing=0、mismatch=0、decryptedOk=customers、protectedRows=customers`；旧客户经真实开户接口命中同一 legacyId、返回掩码、历史行未改写；轮换 ledger 数据密钥为 `data-v2` + `reloadRing()`（重启式恢复）→ 旧密文仍可按 `v1` 读取、`rotateStored` 重加密后 keyId=data-v2、密文变化、再核对 mismatch=0；轮换后新建户直接写 `data-v2`。测试中误用 DELETE 清理被运行账号 1142 拒绝（证明无 DELETE 权限），已改为唯一记录且不删除。
- **测试配置**：`application-test.yml` 仅测试 profile 将 Hikari `maximum-pool-size` 调为 6，避免多 Spring 上下文缓存连接池超过临时 MySQL `max_connections`（现象：`Too many connections` 导致既有 `TransferHttpFaultIntegrationTest` 失败；调整后全部通过）。未改主配置连接池。

### 1.3 全仓验证（真实执行）
- 命令：`test-mysql.ps1 -Action init`（隔离回环 13306，随机口令）→ `Invoke-Expression test-db.env.ps1` → `mvn.cmd -B clean verify`（JDK 17.0.2 / Maven 3.9.16）。最终日志 `D:\DeepSeekWork\bank-a05-logs\full-verify-a05r1-3.log`：**退出码 0**，9 个 reactor 项全部 SUCCESS，**99/99 测试**：contracts 5、**crypto 10**、gateway 2、iam 2、**ledger 74**（原 73 + `SensitiveFieldLedgerIntegrationTest` 1）、payment 2、channel-mock 2、clearing 2；0 失败/0 错误/0 跳过，总耗时约 1:18。修复过程日志：`crypto-ledger-test-1/2/3.log`、`ledger-test-4.log`、`full-verify-a05r1(-2).log`（失败记录真实保留：SM2 受检异常、测试 keyId 命名、ledger 缺依赖、DELETE 权限、连接池上限、索引密钥被误轮换导致失配，均已修复）。
- A04 回归：`LedgerAuthEnforcementTest` 3 项、`TransferIntegrationTest` 7 项（含 100 并发/竞争/双向守恒）、A03-R1 防重、A02-R2 现金/销户等全部通过；`application-test.yml` 仅测试 profile 关闭鉴权/加密要求，主配置 `bank.auth.enforce=true`、`bank.crypto.require=true` 不复核放宽。

## 2. 仍未完成（不得视为 A05 全部通过）
1. **bank-payment 适配层未实现**：仅 POM 增加 `bank-crypto` 依赖；无密钥装载配置、无签封发送/响应验签解密/超时未知/按原单查单的 Controller/Service、无业务归属与回执绑定校验、无适配测试。
2. **bank-channel-mock 适配层未实现**：仅 POM 增加 `bank-crypto` 依赖；无接收验签/解封装/严格业务解析/幂等存储/应答签封/查单/并发原子防重放/持久化状态文件代码。
3. **双独立 JAR 进程 HTTPS 往返 E2E 未完成**：未实跑 payment↔channel-mock 的 HTTPS 请求、回执、查单；未覆盖并发重放、缓存失效、改一分、错密钥、密文串换、错单回执、密钥轮换；未采集真实进程日志/异常/消息载荷脱敏统计与 channel 状态持久化重启读取。当前仅有库级正反测试 + ledger 真实服务写入/查询/迁移/轮换测试。
4. 未提供 A05 的复现 E2E 脚本（payment/channel 适配未存在）；仅有 `sql/mysql/ledger/test-mysql.ps1` 与 `mvn clean verify` 复现。
5. **A04 联调**：未将 payment/channel 接口接入 gateway 路由/IAM 权限（A06 前置，待协调）；本轮未改 A04 组件。

## 3. 变更清单
- 修改：根 `pom.xml`（上一轮已加 bank-crypto 模块与版本管理）；`bank-crypto/.../SecureEnvelopeCodec.java`（长度前缀严格协议）、`DataKeyRing.java`（外部恢复构造）、`ProtocolKeyRing.java`（从文件装载）、`SensitiveFieldCodec.java`（blindIndex 静态方法）、`BankCryptoTests.java`（10 项）；`bank-ledger/pom.xml`、`bank-ledger/src/main/resources/application.yml`、`bank-ledger/src/test/resources/application-test.yml`、`bank-ledger/.../api/dto/CustomerResponse.java`、`bank-ledger/.../service/CustomerService.java`；`sql/mysql/ledger/runtime-grants.sql`（追加 sensitive_field 最小授权）；`bank-payment/pom.xml`、`bank-channel-mock/pom.xml`（仅加 bank-crypto 依赖）。
- 新增：`bank-crypto/.../KeyRingFiles.java`、`KeyTool.java`；`sql/mysql/ledger/V6__sensitive_fields.sql`；`bank-ledger/.../service/SensitiveFieldService.java`；`bank-ledger/src/test/.../SensitiveFieldLedgerIntegrationTest.java`；本报告。
- 未改动：`bank-ledger` V1–V5、`bank-iam`/`bank-gateway`/`bank-contracts`/`bank-clearing` 源码、`bank-payment`/`bank-channel-mock` 源码与配置（仅 POM 依赖）、根 `README.md`（他人更新）、`docs/agents/*`、A00–A05 既有报告、历史迁移。`git status` 记录数见清理节；`target/` 未跟踪。

## 4. 局限、风险与清理
- 本轮仍未满足任务“补齐全部缺项、避免再次停在库级”的要求：payment/channel-mock 服务往返与 HTTPS 双进程验收缺失，A05 仍应被视为**退回未清**。已交付的密码库与 ledger 链路可独立复验。
- 国密实现为 BC 1.80.2 软件实现，未经 FIPS/商密认证；HS256/A04 令牌与 A05 国密报文是两套独立机制（A05 未并入网关鉴权）。ledger 敏感字段仅在客户 `credentialRef` 接入；账户号/卡号字段以合成 `account_no` 仍存明文（合成数据基线，真实卡号登记流程属后续任务，需明确映射后再接入）；`KeyRingFiles` 依赖外部目录文件权限（Windows 上未验证 ACL）；`sensitive_field` 的 `reveal` 为内部核对接口未暴露 HTTP。
- 清理：临时 MySQL 实例已 `-Action stop` 并删除 `%TEMP%\bank-ledger-test-mysql`（`tempDir=False`）；`java=0`、临时 `mysqld=0`；现有 3306 服务 Running、PID 6868/8212 未动；未启动 Redis/渠道/网关进程；本轮日志保留在仓库外 `D:\DeepSeekWork\bank-a05-logs\`；未输出任何私钥/口令；测试只使用运行时随机密钥与合成证件/卡号样例。
- 停止点：**A05-R1 仍未完整交付，等待决定是否继续补齐 payment/channel-mock 适配与 HTTPS 双进程 E2E 后再复验**；未提交、未推送、未进入 A06。
