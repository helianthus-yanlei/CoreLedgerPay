# A05-R2 返修报告（payment/channel-mock 适配与 HTTPS 双进程 E2E 已实跑；P0/P1 代码已修，补充回归测试仍有缺口）

- 任务编号：A05-R2（回应 `docs/agents/A05-review.md` 文末）。**状态：主体已补齐并实跑，但仍有 1 项双进程并发检查未通过、P0/P1 新增回归测试与测试临时密钥清理未补齐，不能宣称全部验收项通过。** 未提交、未推送、未进入 A06。
- 保留既有工作：`bank-crypto`、`bank-ledger` 敏感字段链路、A04 鉴权代码、全部既有测试、历史迁移 V1–V5（新增 V6 为上轮，本轮未改）与既有报告。`git status` 中根 `README.md` 的更新为他人（Codex）改动，非本轮。

## 1. 本轮完成并实际执行

### 1.1 bank-payment 适配层（新增；独立运行，不等 A06/未改 IAM/网关）
- `PaymentAdapterService` + `PaymentController` + `PaymentDtos` + `PaymentException/Handler`：`POST /v1/payments`（本地模拟支付发起）、`GET /v1/payments/{channelRequestNo}`（按原号查单）。
- 请求/应答采用 `bank-crypto` `A05-ENV-1` 双向签封：payment 当前签名密钥签名、渠道当前加密公钥封装随机 SM4 会话密钥、SM4-GCM 加密；回执验签/解密/时间窗/nonce；严格校验回执外层字段与载荷 10 字段（版本 A05-PAY-1、PAYMENT_RESULT、channelId、businessOwner=bank-channel-mock、channelRequestNo 与信封 requestNo 一致、status、CHR- 结果号、金额为整数且与请求**逐分相等**、币种 CNY、掩码必须等于由原 `payeeRef` 派生的掩码；查询 NOT_FOUND 字段必须为空）；不匹配返回 502 `RECEIPT_BINDING_MISMATCH`。HTTPS：从 `BANK_CHANNEL_CA_FILE` 加载渠道证书构建 TrustManagerFactory/SSLContext，校验服务端证书与主机名；网络/超时返回 503 `CHANNEL_UNAVAILABLE`（retryable，提示原号查单，不换号）。响应只返回掩码；统一安全错误不泄露载荷/引用/密钥；日志只含 traceId/channelRequestNo。
- 配置 `bank.payment.channel-*`、`bank.crypto.key-dir` 仅环境变量；无默认密钥。

### 1.2 bank-channel-mock 适配层（新增）
- `ChannelAdapterService` + `ChannelController`（`POST /internal/v1/channel/payments`、`POST /internal/v1/channel/payments/{channelRequestNo}/query`）+ `ChannelStateStore` + `ChannelDtos` + `ChannelException/Handler`。
- 接收签封：SM3withSM2 验签（可信公钥按 sender+keyId）、收件人、±120s 时间窗、**原子 nonce 防重放**（ConcurrentHashMap.compute，同封包并发/重放只消费一次）；解封装、SM4-GCM 认证解密；严格载荷字段集合/类型（重复/未知/缺失字段、小数/字符串金额均 422 PAYLOAD_INVALID）；业务归属（sender=businessOwner=bank-payment、channelId=bank-channel-mock、requestNo 信封=载荷=查询路径）不符拒绝（403/422）。
- **业务幂等存储** `ChannelStateStore`：按 channelRequestNo 唯一保存 `{channelResultNo CHR-…, status ACCEPTED, amountFen, currency, payeeRefMask, digest}`（仅掩码与 SM3 摘要、绝无明文收款引用），可选仓库外状态文件持久化（临时文件+原子替换），同号同内容返回原结果、同号异 content 409 `CHANNEL_IDEMPOTENCY_CONFLICT`（与请求级 nonce 防重放分离）；重启后可从状态文件恢复查询。
- 回执/查单：从存储结果构造 PAYMENT_RESULT 载荷（仅掩码），用渠道当前签名密钥/加密密钥签封给 payment；错误统一 `{code,message,traceId,bizNo,retryable}`，不回显载荷/密文/密钥；日志仅 traceId/channelRequestNo/created/status。
- POM 增加 `bank-crypto` 依赖，`application.yml` 增加 `bank.crypto.*`、`bank.channel.*` 环境变量配置。

### 1.3 可复现双进程 HTTPS E2E 脚本（已实际执行）
- 位置：`bank-crypto/src/test/resources/e2e/a05-e2e.ps1`。运行时在仓库外 `%TEMP%\bank-a05-e2e` 由 `KeyTool init` 生成外部密钥、`keytool` 生成自签 PKCS12 证书（channel/payment，SAN ip:127.0.0.1，随机口令不打印），启动 **两个独立 JAR 进程**：channel-mock HTTPS 18094、payment HTTPS 18093（`SERVER_SSL_*`、`BANK_CRYPTO_KEY_DIR`、`BANK_CHANNEL_CA_FILE`、`BANK_CHANNEL_STATE_FILE`）；辅助 Java `EnvelopeTool` 用库直接构造/篡改/串换/未信任签名封包。执行命令：
  `mvn -B -pl bank-crypto,bank-payment,bank-channel-mock -am package -DskipTests` → `powershell -NoProfile -ExecutionPolicy Bypass -File bank-crypto\src\test\resources\e2e\a05-e2e.ps1`
- 结果：**退出码 1，PASS=26、FAIL=1**（日志 `D:\DeepSeekWork\bank-a05-logs\a05r2-e2e.log`）。已通过项：
  - TLS 证书未被 curl 静默信任（无 CA 非 200），payment 通过显式 CA 文件信任 channel 证书并成功发起 HTTPS；
  - payment→channel HTTPS 往返 200 ACCEPTED、CHR 结果号、掩码 `622202*********0123`、金额 12345；payment 响应不含完整合成收款引用；
  - payment 按原 channelRequestNo 查询返回原回执结果（掩码）；重启+轮换后仍从渠道状态文件查到原结果；
  - 直接签封到渠道 200，同封包精确重放 409 `NONCE_REPLAY`；
  - 密文篡改（改 1 分/1 字符）401 `BAD_SIGNATURE`；过期时间戳 400 `TIMESTAMP_OUT_OF_WINDOW`；两封包密文串换 401 `BAD_SIGNATURE`；未受信任/rogue 签名密钥 401 `UNKNOWN_SIGNER`；
  - 同 channelRequestNo 新 nonce 同内容 → 200 幂等同结果；同号金额 +1 分（合法重签不同内容）→ 409 `CHANNEL_IDEMPOTENCY_CONFLICT`；
  - 轮换 v2 并重启（旧 v1 密钥保留）：新支付使用 v2 成功；历史 v1 签名/加密封包仍被接受（历史验签）；nonce 缓存因重启丢失后重放旧封包被业务幂等吸收（200 原结果，不重复受理）；
  - 日志/异常/渠道状态文件/响应扫描：完整合成收款引用出现 **0** 次；状态文件仅掩码（mask 出现 5 次、5 条结果，无 payeeRef 明文字段），结果=5、plaintextHits=0；渠道应用日志仅记录 channelRequestNo/状态。
- **未通过项（1 项）**：`FAIL 8 concurrent identical envelopes -> exactly 1 accepted (CHR receipt), 7 rejected NONCE_REPLAY (atomic)`。脚本以 8 个并行 curl 发送同一封包，断言 1×200 + 7×409 未满足（渠道状态中 CH-CONC-001 只出现 1 条、无重复状态文件，说明业务侧仅受理一次，但脚本侧状态采集/并发返回分布未按断言取得）。**因此“服务级并发重放原子性”在双进程 E2E 中尚未取得通过证据**；需继续排查（或改用 Java 并发客户端测试），不得视为已通过。库级 `InMemoryNonceStore` 原子性此前由 Codex 独立 32 并发验证 1 成功/31 重放。

### 1.4 P0 / P1 代码修复（已完成实现，但**未补新增回归测试**）
- **P0（密钥版本不可覆盖/完整发布后切换）**：重写 `KeyRingFiles`：目录级文件锁（`.keyring.lock` FileChannel.lock）串行化 init/rotate；发布前检查目标版本全部文件（owner sign/enc/data priv+pub、对端 trust sign/enc pub）——全部已存在 → `VERSION_ALREADY_EXISTS`，部分存在 → `PARTIAL_VERSION_CONFLICT`，**绝不覆盖已有版本文件**；新密钥/数据密钥/可信公钥先用临时文件生成后以无 REPLACE 的 ATOMIC_MOVE 发布，全部成功后才以 ATOMIC_MOVE REPLACE 切换 `current.properties`；发布中失败回滚本次新建文件且不切换 current。load 校验 current 对应 priv/pub 完整、缺失报 `KEY_FILE_INCOMPLETE`/`CONFIG_ERROR`。因此同一版本 `v2` 再 rotate 会拒绝且旧 v2 密钥与 current 不受影响；旧版本保留历史读取/验签。
- **P1（迁移与派生值严格核对）**：`SensitiveFieldService.backfillLegacyCustomers` 仅迁移经 `RequestIds.requireCredentialRef` 校验通过的合法旧原值（`SIM-...`），**跳过 `PRT-` 伪名与非法引用，不把伪名当原文加密**；`reconcileCustomers` 报告 `missingPseudonym`、`missingLegacy`、`invalidRows`、`mismatch`、`decryptedOk`、`ok`（0/1）；对 PRT 记录严格校验 `credential_ref == "PRT-"+blindIndex前40位` 且 `credential_lookup == sha256(type|credential_ref)`；对旧原值校验等于解密明文且 lookup 一致；此外校验掩码、盲索引、解密成功；任何缺失/不一致 `ok=0`。
- 既有测试：`BankCryptoTests` 10/10、`SensitiveFieldLedgerIntegrationTest` 1/1（真实 HTTP+MySQL：建户加密落库/响应掩码/伪名/同证件复用/跨记录绑定失败/存量回填与核对/轮换重载新写旧读/轮换后新开户 data-v2）继续通过。**缺口**：本轮未新增 P0 回归测试（重复同版本 rotate 拒绝、部分版本冲突、并发 rotate、发布失败回滚/恢复）与 P1 回归测试（PRT 伪名缺失保护行时 backfill 不迁移且 reconcile 报告非零、合成卡号 `pan` 入库掩码与历史核对），也未为测试临时密钥目录补 `@AfterAll` 清理；现有 BankCryptoTests/SensitiveFieldLedgerIntegrationTest 仍创建临时目录未删除（位于 `%TEMP%`，脚本 E2E 的密钥目录已清理）。

### 1.5 全仓验证（真实执行）
- `test-mysql.ps1 -Action init`（隔离 13306，V1–V6，18 表）→ `Invoke-Expression test-db.env.ps1` → `mvn.cmd -B clean verify`：**退出码 0**，9 个 reactor 项全部 SUCCESS，**99/99 测试**：contracts 5、crypto 10、gateway 2、iam 2、ledger 74、payment 2、channel-mock 2、clearing 2；0 失败/0 错误/0 跳过（日志 `D:\DeepSeekWork\bank-a05-logs\full-verify-a05r2.log`）。既有 A03-R1/A04/A02 回归全部保留通过。注意：payment/channel-mock 目前仅在 `mvn` 中跑原有健康测试 2+2；新适配层由双进程脚本覆盖，尚无模块内 JUnit 适配测试。
- 编译/运行过程中修复的问题：`PaymentAdapterService` 对 Object 映射误用 JsonNode.isNull（改 null 判断）；E2E 脚本 PS5.1 keytool stderr/函数名 `Curl` 与内置别名冲突/Java helper classpath 缺 BC jar/日志文件锁/并发状态采集等均已逐项修复，最终 E2E 仅剩上述 1 项未通过。

## 2. 变更清单
- 修改：`bank-crypto/.../KeyRingFiles.java`（P0 不可覆盖/锁/完整发布/回滚/完整性校验）；`bank-ledger/.../SensitiveFieldService.java`（P1 严格迁移与核对）；`bank-payment/pom.xml`（已加 bank-crypto）、`bank-payment/src/main/resources/application.yml`、`bank-channel-mock/pom.xml`、`bank-channel-mock/src/main/resources/application.yml`；`bank-crypto/src/test/resources/e2e/a05-e2e.ps1`（新增后多轮修正）；根 `pom.xml`（上轮已登记 bank-crypto）。
- 新增：`bank-payment/src/main/java/com/example/bank/payment/{PaymentAdapterService,PaymentController,PaymentDtos,PaymentException,PaymentExceptionHandler}.java`；`bank-channel-mock/src/main/java/com/example/bank/channelmock/{ChannelAdapterService,ChannelController,ChannelDtos,ChannelStateStore,ChannelException,ChannelExceptionHandler}.java`；本报告。
- 未改动：历史迁移 V1–V6、既有报告、A04 IAM/Gateway/Ledger 鉴权代码、`bank-contracts`/`bank-clearing`、根 `README.md`（他人改动）、验收记录；未提交、未推送。

## 3. 清理与剩余限制
- 清理：E2E 脚本 `finally` 停止自己启动的两个 JAR（payment/channel-mock）并删除 `%TEMP%\bank-a05-e2e`（运行时密钥/TLS/状态文件）；终检 `java=0`、18093/18094 无监听、E2E 工作目录已删除；临时 MySQL 已 `-Action stop` 并删除 `%TEMP%\bank-ledger-test-mysql`（`tempDir=False`、临时 `mysqld=0`）；现有 3306 服务 Running、PID 6868/8212 未连接未改动；未启动 Redis；日志保留在仓库外 `D:\DeepSeekWork\bank-a05-logs\`；未输出密钥/口令。**未清理**：JUnit 测试（BankCryptoTests、SensitiveFieldLedgerIntegrationTest）创建的 `%TEMP%\bank-a05-ledger-keys*`/`bank-crypto-keys*` 临时密钥目录（需补 `@AfterAll` 删除，列入剩余工作）。
- 剩余限制/未验：① 双进程 E2E 并发 8 同封包检查未通过（脚本采集层，需修复/复验）；② P0/P1 缺新增自动化回归（重复/部分/并发/恢复与 PRT 缺失/卡号掩码场景）；③ 无错单回执的双进程注入测试（payment 代码已实现严格回执绑定/金额/币种/掩码校验，但仅经代码审查、未以伪渠道进程实跑错单回执；`PaymentAdapterService` 的 `RECEIPT_BINDING_MISMATCH` 分支未覆盖）；④ payment/channel-mock 接口未接入 gateway/IAM（A06 前置范围外）；⑤ channel 状态文件为本地 JSON 文件（非数据库），并发仅进程内 `synchronized`；⑥ 未经 FIPS/商密认证、仅 BC 1.80.2 软件实现；仅 Windows/JDK17/临时自签证书实测。
- 停止点：A05-R2 已推进到双进程实跑与 P0/P1 代码修复，但上述未通过/未补测试项仍存在；等待决定是否继续补齐这些项后复验。未提交、未推送、未进入 A06。
