# A05-R3 返修报告

- 任务编号：A05-R3（回应 `docs/agents/A05-review.md` R2 退回）。状态：**本轮列出的修复项已实现并通过自动化测试与双独立进程 HTTPS E2E；等待 Codex 复验**。未提交、未推送、未进入 A06。保留 A04、历史迁移、既有测试与报告（仅新增/修改 A05 授权模块与测试、脚本、本报告）。

## 1. 修复与证据

### 1.1 P0 · payment 金额严格 JSON 整数（`POST /v1/payments`）
- 根因：`PaymentRequest.amountFen` 原为 `Long`，Jackson 默认把 10.9/10.0 截断为 10、字符串 "20" 强转，且未启用重复字段检测。
- 修复：`amountFen` 改为 `JsonNode`；`PaymentAdapterService.validate` 只接受 `isIntegralNumber()` 的 JSON 整数（10.9、10.0、字符串、布尔、null、数组、对象全部 400 `INVALID_REQUEST`；超 long/业务上限/≤0 → 400 `AMOUNT_OUT_OF_RANGE`），禁止截断/强转后校验；新增 `PaymentJacksonConfig` 对 MVC ObjectMapper 开启 `STRICT_DUPLICATE_DETECTION`，重复 `amountFen` 字段解析即失败 → 400 `INVALID_REQUEST`（不再 500）。校验发生在任何签封/渠道发送/状态写入之前。
- E2E 实测（原始 HTTP JSON，两独立 JAR HTTPS 链路）：`10.9`、`10.0`、`"20"`、`true`、`null`、`[10]`、`{"v":10}`、`9223372036854775808`、`1000000000000000001`、`-1` 及重复字段 `amountFen:10,amountFen:10` 全部 400 且渠道状态文件无 `PAY-RAW-001` 记录；同一 `channelRequestNo` 纠正为整数 `10` 后 200 ACCEPTED、金额 10、掩码 `622202*********0777`，渠道状态仅 1 条且金额 10。
- 复现前证据（Codex R2 + 本轮代码阅读）：Long 绑定导致 10.9→10/10.0→10/"20"→20 且 200，重复字段无检测。修复后由 E2E 的 `PASS P0 raw JSON amountFen...` 与 `PASS corrected raw JSON...` 覆盖。

### 1.2 P1 · 可信对端当前加密版本显式管理、v10、文件锁与 P0/P1 回归
- `ProtocolKeyRing`：新增 `trustedEncryptionCurrent` 与 `setTrustedEncryptionCurrent`；`latestTrustedEncryption(owner)` 只返回**显式登记**的当前版本，不再取 LinkedHashMap 最后插入（修复 v1→v2→v10 时 v2 字典序大于 v10 被误选）。`KeyRingFiles.publishOwner` 在完整发布新版本密钥/对端可信公钥后，原子写入 `<trustPeer>.peer.<owner>.current.properties`（`currentEnc=<encId>`）与 owner `current.properties`；`loadProtocol` 读取并校验该显式指针（缺失或未登记 → `CONFIG_ERROR`），保留所有旧版本密钥/公钥用于历史读取与历史验签。
- 同 JVM 并发：`KeyRingFiles.lock` 增加按规范化目录路径的进程内 `ReentrantLock`（`ConcurrentHashMap<Path, ReentrantLock>`），再获取跨进程 `FileChannel.lock`；释放幂等（`released[]` 防重复），所有路径 try/finally 释放 FileLock、关闭 channel 并解锁 JVM 锁，修复同 JVM 并发 rotate 抛 `OverlappingFileLockException`；OS 文件锁仍用于跨进程。
- 自动回归（`BankCryptoTests` 11 项全部通过，新增 1 项）：同一 v2 再 rotate → `VERSION_ALREADY_EXISTS` 且 v2 公钥与 current 不变；部分版本冲突（仅预置 `bank-payment.sign.v3.priv`）→ `PARTIAL_VERSION_CONFLICT`、不生成 pub、不切换 current、加载器对不完整版本 `KEY_FILE_INCOMPLETE`；删除部分文件后加载仍为 v2；v1→v2→v10 后 payment 对 channel、channel 对 payment 的显式当前加密版本均为 v10；实际 payment→channel 封包 `encKeyId=v10`、`signKeyId=v10` 且 channel 解封成功；同 JVM 8 线程并发 rotate 同一新版本 `v20` 恰好 1 成功、7 `VERSION_ALREADY_EXISTS`、无 `OverlappingFileLockException`，加载 current=v20 且对端显式 current 更新为 v20；测试在 finally 中删除自身临时密钥目录（旧外部密钥测试亦在 finally 清理 `bank-crypto-keys*` 临时目录）。
- E2E 实测：v1→v2→v10 两次轮换并重启两 JAR 后，旧 payment 按原号查单仍 200 原回执；历史 v1 签名/加密封包仍被 channel 接受；直接投递 v1 封包所得**实际渠道回执签封**解析出 `signKeyId=v10`、`encKeyId=v10`（证明 channel→payment 回执使用显式 payment 当前 v10 而非 v2）。
- 账务 P1（`SensitiveFieldService` + `SensitiveFieldLedgerIntegrationTest`，ledger 74/74 通过）：`backfillLegacyCustomers` 仅迁移通过 `RequestIds.requireCredentialRef` 的合法旧原值 `SIM-…`，跳过 `PRT-` 伪名与非法引用（不把伪名当原文加密）；`reconcileCustomers` 新增 `missingPseudonym/missingLegacy/invalidRows/mismatch/decryptedOk/ok`：PRT 记录严格校验 `credential_ref == PRT-+blindIndex[0..40)` 且 `credential_lookup == sha256(type|credential_ref)`，旧原值校验明文一致与 lookup 一致，同时校验掩码与盲索引；缺失/不一致 `ok=0`。新增测试：模拟 `PRT-000…` 客户无保护行（用唯一记录插入，不使用无权限的 DELETE）→ backfill 迁移数 0、仍无保护行、reconcile `missingPseudonym≥1`、`missing≥1`、`ok=0`；新增合成卡号 `pan=6222021234567890123` 保护落库（密文不含明文、掩码 `622202*********0123`、`reveal`/`reconcile` 正确）；`@AfterAll` 清理测试自建临时密钥目录（最终 `%TEMP%` `bank-crypto-*`/`bank-a05-*` 目录数 0）。

### 1.3 E2E 脚本修复与新增断言（`bank-crypto/src/test/resources/e2e/a05-e2e.ps1`）
- 去掉第 133 行“在加密回执响应明文里查 CHR-”的错误断言：并发检查改为 8 路并行提交同一封包 → 断言状态码 1×200 + 7×409、7 个响应体均含 `NONCE_REPLAY`、渠道状态文件中 `CH-CONC-001` 恰好 1 条，并通过 payment `GET /v1/payments/CH-CONC-001` 断言回执号 `CHR-*`、金额 600、掩码 `622202*********0888` 与持久化结果一致。
- 新增 P0 原始 JSON 金额负例/纠正；新增 v1→v2→v10 阶段与回执 `signKeyId/encKeyId=v10` 校验；日志扫描覆盖 a/b/c 三次启动日志与状态文件。
- **实际执行结果：退出码 0，PASS=32、FAIL=0**（日志 `D:\DeepSeekWork\bank-a05-logs\a05r3-e2e.log`）。SQL/载荷/日志脱敏：完整合成收款引用在日志、异常、渠道状态、响应中命中 **0**；渠道状态文件 7 条结果全部仅掩码（掩码出现 7 次、`plaintextHits=0`、无明文 payeeRef 字段），渠道日志仅含 traceId/channelRequestNo/created/status。
- 其他通过项：TLS 无 CA 不信任/显式 CA 信任成功；payment↔channel 双向签封往返 ACCEPTED+掩码；按原号查单；直接签封受理；精确重放 409 NONCE_REPLAY；密文篡改/串换 401 BAD_SIGNATURE；过期 400 TIMESTAMP_OUT_OF_WINDOW；未信任/rogue 签名 401 UNKNOWN_SIGNER；同号新 nonce 同内容幂等、同号金额 +1（合法重签不同内容）409 CHANNEL_IDEMPOTENCY_CONFLICT；轮换+重启后旧单可查、新写 v2/v10、历史 v1 验签；nonce 缓存因重启丢失后重放旧封包被业务幂等吸收（200 原结果、不重复受理）；E2E 结束时停止自建 payment/channel JAR 并删除 `%TEMP%\bank-a05-e2e`（运行时密钥/TLS/状态）。

## 2. 新增适配层测试
- `PaymentAdapterTest`（bank-payment，1 项通过）：用受信任渠道密钥（从运行时密钥目录装载）签发**错单回执**——金额 +1 分 → `RECEIPT_BINDING_MISMATCH` 502；错 channelRequestNo → `RECEIPT_BINDING_MISMATCH`；正确回执接受且响应仅掩码；清理自身临时密钥目录。
- `ChannelReplayGuardTest`（bank-channel-mock，1 项通过）：防重放存储不可用（`replayProtectionEnabled=false`）时新支付写命令 503 `REPLAY_GUARD_UNAVAILABLE`、不产生状态；已签名只读查单仍可解封并返回 `NOT_FOUND`（无状态副作用）；清理自身临时密钥目录。
- 既有 `PaymentApplicationTests` 2、`ChannelMockApplicationTests` 2、`BankCryptoTests` 11、`SensitiveFieldLedgerIntegrationTest` 1 全部通过。

## 3. 全仓验证与复现
```powershell
$env:JAVA_HOME='D:\soft\openjdk17'; $env:Path="$env:JAVA_HOME\bin;D:\soft\Maven\apache-maven-3.9.16\bin;$env:Path"
# 隔离 MySQL（仅回环 13306，仓库外临时目录/随机口令）
powershell -File sql\mysql\ledger\test-mysql.ps1 -Action init
Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-ledger-test-mysql\test-db.env.ps1")
mvn.cmd -B clean verify
# 双进程 HTTPS E2E（先 package 生成 JAR）
powershell -NoProfile -ExecutionPolicy Bypass -File bank-crypto\src\test\resources\e2e\a05-e2e.ps1
```
- 最终 `mvn.cmd -B clean verify`：**退出码 0**，9 个 reactor 项全部 SUCCESS，**102/102 测试**：bank-contracts 5、bank-crypto 11、bank-gateway 2、bank-iam 2、bank-ledger 74、bank-payment 3、bank-channel-mock 3、bank-clearing 2；0 失败/0 错误/0 跳过（日志 `full-verify-a05r3.log`）。模块打包/测试日志 `a05r3-package-3.log`。
- E2E：**退出码 0，PASS=32 FAIL=0**（`a05r3-e2e.log`）。
- 清理：临时 MySQL `-Action stop` 并删除 `%TEMP%\bank-ledger-test-mysql`；`java=0`、临时 `mysqld=0`；临时密钥/工作目录（`bank-crypto-*`、`bank-a05-*`）数量 0；现有 3306 MySQL 服务 Running、PID 6868/8212 未连接未改动；未触碰真实渠道、未输出密钥；仓库外日志保留于 `D:\DeepSeekWork\bank-a05-logs\`。未提交、未推送。

## 4. 变更清单与剩余局限
- 修改：`bank-payment/.../PaymentDtos.java`、`PaymentAdapterService.java`；新增 `PaymentJacksonConfig.java`；`bank-crypto/.../ProtocolKeyRing.java`、`KeyRingFiles.java`、`SecureEnvelopeCodec.java`、`BankCryptoTests.java`；`bank-channel-mock/.../ChannelAdapterService.java`；`bank-ledger/.../SensitiveFieldService.java`、`SensitiveFieldLedgerIntegrationTest.java`；`bank-crypto/src/test/resources/e2e/a05-e2e.ps1`；新增 `bank-payment/src/test/.../PaymentAdapterTest.java`、`bank-channel-mock/src/test/.../ChannelReplayGuardTest.java`、本报告。未改历史迁移 V1–V6、既有报告、A04 IAM/Gateway/Ledger 鉴权、其他模块。
- 剩余局限：① 错单回执测试使用本地伪渠道 HTTP 服务（真实密钥签发错误回执）验证 payment 的拒绝分支，未在 HTTPS 双进程链路中注入错单回执；② channel 防重放存储不可用通过服务构造参数（`replayProtectionEnabled=false`）在 JUnit 中验证，未做双进程运行期故障注入；③ `ChannelStateStore` 为单进程内存 + 本地 JSON 文件（非数据库），防重放 nonce 存储为进程内内存（重启丢失时由业务幂等与持久化状态兜底，已 E2E 验证不重复受理）；④ 仅 Bouncy Castle 1.80.2 软件实现，未经 FIPS/商密认证；仅 Windows 11、JDK 17、回环 HTTPS 自签证书实测；payment/channel 未接入 gateway/IAM 路由（A06 前置，范围外）。⑤ 现有密钥文件保护依赖部署方目录/文件权限（Windows ACL 未验证）。
