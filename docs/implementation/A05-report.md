# A05 国密与敏感字段实施报告（部分交付，待复验/续做）

- 任务编号：A05（国密与敏感字段）。**状态：仅完成 `bank-crypto` 普通库与根模块登记并通过全仓 clean verify；任务卡中 ledger 敏感字段迁移/服务、payment 与 channel-mock 报文适配、双独立进程往返 E2E 及相应数据库/日志/消息检查尚未实施。** 未提交、未推送、未进入 A06。
- 本轮未改动 A04 的 IAM/Gateway/Ledger 鉴权组件；**依赖 A04 的联调结果**：A04 已交付（报告 `docs/implementation/A04-report.md`，独立验收待补），其 E2E 98 项为 A04 交付时的证据，A05 报文适配层尚未接入 ledger/gateway，本轮无新增 A04→A05 联调结果。

## 1. 已完成并实测

### 1.1 依赖与版本
- `bank-crypto` 普通库（无 Spring 启动类），根 `pom.xml` 登记 `<module>bank-crypto</module>` 及 `dependencyManagement` 版本管理。
- Bouncy Castle **`org.bouncycastle:bcprov-jdk18on:1.80.2`**（本机 Maven 仓库已有；版本来自 Maven Central 元数据核对 1.80.2 可用），Jackson 版本由 Boot 3.5.16 管理。未使用自创算法、未提交固定私钥。

### 1.2 密码库实现（`bank-crypto/src/main/java/com/example/bank/crypto/`）
- `Sm3`：SM3 裸摘要（`SM3Digest`）、HMAC-SM3（独立索引密钥）、十六进制/Base64/安全随机工具。
- `Sm2`：sm2p256v1；**SM3withSM2 签名/验签**（`SM2Signer`，DER 签名，未压缩 65 字节公钥/32 字节私钥）；**独立 SM2 公私钥加解密**（`SM2Engine C1C3C2`）仅用于封装随机 SM4 会话密钥（签名与加密密钥对分离）。
- `Sm4Gcm`：SM4/GCM/NoPadding，16 字节密钥、12 字节 IV、128 位标签，密文与标签拼接；AAD 参与认证。
- `ProtocolKeyRing` / `SecureEnvelopeCodec`：签封协议版本 **`A05-ENV-1`**（UTF-8 规范串、固定字段顺序 `version|sender|receiver|signKeyId|encKeyId|requestNo|timestamp|nonce|wrappedKey|iv|ciphertext`，SM2 签名覆盖全部字段；AAD 绑定除密文/签名外的头字段）。验签使用显式登记的可信公钥（按 sender+signKeyId）；校验算法/版本、收件人、时间窗（默认 ±120s）、短窗 nonce 防重放（可插拔 `NonceStore`，内置内存实现）；先验签→时间窗→nonce→解封装→认证解密，任一失败返回稳定错误码（`UNSUPPORTED_VERSION`/`BAD_RECEIVER`/`UNKNOWN_SIGNER`/`BAD_SIGNATURE`/`TIMESTAMP_OUT_OF_WINDOW`/`NONCE_REPLAY`/`UNKNOWN_ENCRYPTION_KEY`/`DECRYPT_FAILED`/`MALFORMED_ENVELOPE`），不回显明文/密钥。
- `DataKeyRing` / `SensitiveFieldCodec`：保护版本 **`A05-FIELD-1`**；SM4-GCM 存储密钥按 keyId 版本化并支持轮换（新写用当前版本，旧密文按 keyId 历史读取）；每字段随机 IV；AAD 绑定 `版本|实体|记录标识|字段|keyId` 防密文串换；输出密文/IV/keyId/掩码/独立 HMAC-SM3 盲索引；`Masking` 卡号保留前 6 后 4、证件类保留前 3 后 4、其他前 2 后 2；`reconcile` 解密后与期望值摘要常量时间比较用于迁移核对。密钥仅运行时生成（`DataKeyRing`/`ProtocolKeyRing`），不含固定测试私钥。

### 1.3 测试（正反例）— `BankCryptoTests` 8 项，全部通过
1. SM3 已知向量 `abc` → `66c7f0f4…8f4ba8e0`；HMAC-SM3 同键稳定、异键不同。
2. SM2 签名正确验签；消息改 1 分/换公钥/签名篡改均验签失败。
3. SM2 密钥封装往返；错私钥（签名密钥对或另生成密钥对）解封装失败 `KEY_UNWRAP_FAILED`（签名与加密密钥独立）。
4. SM4-GCM 往返；AAD 变化或密文改 1 位 → `DECRYPT_FAILED`。
5. 签封往返（密文/JSON 不含明文金额与收款人引用）；密文改 1 字符 → `BAD_SIGNATURE`；**两请求密文串换** → `BAD_SIGNATURE`（签名覆盖密文；GCM AAD 另由第 4 项验证绑定）。
6. 重放（同封包二次打开 / nonce store 缺失）→ `NONCE_REPLAY`；超出时间窗 → `TIMESTAMP_OUT_OF_WINDOW`；错误收件人 → `BAD_RECEIVER`；未信任发送方签名公钥 → `UNKNOWN_SIGNER`；可信公钥不符 → `BAD_SIGNATURE`；未知接收加密密钥版本 → `UNKNOWN_ENCRYPTION_KEY`；错误版本 → `UNSUPPORTED_VERSION`；非法 JSON → `MALFORMED_ENVELOPE`。
7. 签名密钥轮换：轮换前签发的 v1 封包在轮换后仍可验（历史验签），新封包使用 v2 且被接受（可信公钥按 owner+keyId 保留多版本）。
8. 敏感字段：掩码断言（合成卡号 `6222021234567890123` → `622202*********0123`、证件 → `110***********1234`）、密文/盲索引不含明文、盲索引同字段同值稳定且跨字段不同；跨记录/跨实体/跨字段揭示均 `FIELD_BINDING_MISMATCH`；数据密钥轮换后新写 `data-v2`、旧密文仍按 `data-v1` 读取，新密钥环无法解旧密文 `UNKNOWN_DATA_KEY`；迁移核对正确/错误明文分别 true/false；错误保护版本 `FIELD_VERSION_UNSUPPORTED`。

## 2. 全仓验证

命令（JDK 17.0.2 / Maven 3.9.16，隔离临时 MySQL，与 A04 相同脚本）：

```powershell
$env:JAVA_HOME='D:\soft\openjdk17'; $env:Path="$env:JAVA_HOME\bin;D:\soft\Maven\apache-maven-3.9.16\bin;$env:Path"
powershell -ExecutionPolicy Bypass -File sql\mysql\ledger\test-mysql.ps1 -Action init
Invoke-Expression (Get-Content -Raw "$env:TEMP\bank-ledger-test-mysql\test-db.env.ps1")
mvn.cmd -B -pl bank-crypto -am test
mvn.cmd -B clean verify
```

| 项 | 退出码 / 结果 |
| --- | --- |
| `mvn.cmd -B -pl bank-crypto -am test` | 历史：首次编译失败（`SM2Signer.generateSignature()` 受检异常未捕获，已改 `catch(Exception)`）；第二次 8 项中 1 失败（测试构造“未信任签名者”误用已信任 keyId，改未登记 keyId 后通过）；最终 **8/8 通过、退出码 0** |
| `mvn.cmd -B clean verify`（最终） | **退出码 0**，9 个 reactor 项全部 SUCCESS：parent、contracts（5）、**crypto（8）**、gateway（2）、iam（2）、ledger（73）、payment（2）、channel-mock（2）、clearing（2）；**96/96 测试**，0 失败/0 错误/0 跳过；1:35 min（日志 `D:\DeepSeekWork\bank-a05-logs\full-verify-a05.log`） |
| 环境 | 仅合成数据与运行时生成密钥；临时 MySQL 实例 `init` 后已 `stop` 并删除 `%TEMP%\bank-ledger-test-mysql`；本轮未使用 Redis/真实渠道 |

## 3. 未完成范围（未实施、未验证，不得视为 A05 已交付）

以下任务卡/提示词要求本轮**没有完成**，需要后续续做或另派返修：

1. **bank-ledger 敏感字段及新增迁移**：未新增 `sql/mysql/ledger/V6__*.sql`、未扩展运行账号权限、未实现 ledger 敏感字段存储/读取/轮换/迁移核对服务与数据库集成测试；未对现有 `customer.credential_ref` 等字段做任何加密改造（现有行为保持不变）。
2. **bank-payment 报文适配层**：未修改 `bank-payment`（pom 未加 `bank-crypto` 依赖、无密钥装载配置、无发送/验签/解密/查单适配 Controller 或客户端、无故障/超时 UNKNOWN 处理、无业务归属校验代码）。
3. **bank-channel-mock 报文适配层**：未修改 `bank-channel-mock`（无接收端验签/解封装/解密/幂等存储/应答签封/查单接口、无 nonce 防重放接入、无日志脱敏改造）。
4. **双独立进程往返 E2E**：未做 payment 与 channel-mock 真实两个 JAR 进程的往返，未实测重放、金额改一分、错密钥、密文串换、轮换、脱敏在进程链路的端到端行为，未检查真实进程日志/异常堆栈/数据库/消息载荷。当前相关证据仅来自 `BankCryptoTests` 内存级正反单测。
5. **密钥文件/外部装载与运维**：`ProtocolKeyRing`/`DataKeyRing` 目前只有程序化装载接口与运行时生成；未实现受保护外部密钥文件读取/轮换脚本/可信公钥配置（下一轮接适配层时需补，且不得写入仓库或普通业务表）。
6. **A04 接入联动**：未把 payment/channel-mock 接口挂到 gateway 路由或 IAM 权限矩阵（A06 范围的前置设计待协调）；本轮未改 A04 交付代码。
7. **敏感字段写入数据库/消息/日志的脱敏扫描**：因 ledger/payment/channel 适配层未实施，本轮没有此类运行证据；仅有库级别的掩码/不泄露断言。

## 4. 变更清单
- 修改：根 `pom.xml`（新增 `<module>bank-crypto</module>` 与 `bank-crypto` dependencyManagement）。注：根 `README.md` 当前 mtime 19:01 为他人（Codex）更新，非本轮改动。
- 新增：`bank-crypto/pom.xml`；`bank-crypto/src/main/java/com/example/bank/crypto/{CryptoException,Sm3,Sm2,Sm4Gcm,ProtocolKeyRing,SecureEnvelopeCodec,DataKeyRing,SensitiveFieldCodec}.java`；`bank-crypto/src/test/java/com/example/bank/crypto/BankCryptoTests.java`；本报告。
- 未改动：`bank-ledger`（含其 pom、迁移 V1–V6 现状、鉴权/账务代码）、`bank-payment`、`bank-channel-mock`、`bank-iam`、`bank-gateway`、`bank-contracts`、其余模块与历史迁移/验收文档/README。

## 5. 残余风险与局限（本轮）
- 国密实现仅覆盖库级正反例；尚未在服务边界验证协议编码在实际 HTTP/JSON 序列化往返、时钟偏差、并发 nonce 竞争、密钥轮换期间新旧版本并存与查单恢复等场景。
- `SecureEnvelopeCodec` 用 SM2 加密随机 SM4 会话密钥（C1C3C2），SM4-GCM AAD 绑定头字段；协议字段以 `|` 连接，字段本身未做转义，若未来业务字段（如 requestNo）含 `|` 需在使用前约束（当前未接入适配层，需在下一轮补充格式校验）。
- `InMemoryNonceStore` 仅单进程内存；多实例/重启场景需接入共享存储（如 Redis）并在不可用时拒绝需防重放的命令（协议层 `nonceStore == null` 已拒绝，但存储适配未实现）。
- `BankCryptoTests` 为单 JVM 测试，不是双进程证据；未宣称通过等保/商用密码合规认证；未验证 Bouncy Castle FIPS 变体、其他 JDK 版本或 Linux。
- 任务要求“先写正反测试”在本轮为先写库实现后补测试并迭代修复（1 次编译修复 + 1 次测试构造修正），无实现前红灯记录，如实记录。

## 6. 复现与清理
- 复现：第 2 节命令；日志 `D:\DeepSeekWork\bank-a05-logs\crypto-test-1..3.log`、`full-verify-a05.log`。测试只使用合成字符串（卡号/证件为明显合成值）与运行时随机密钥，不打印明文敏感信息/私钥。
- 清理：临时 MySQL 已停止并删除 `%TEMP%\bank-ledger-test-mysql`（`tempDir=False`）；`java=0`、临时 `mysqld=0`；现有 3306 MySQL Running、PID 6868/8212 未连接未改动；未启动 Redis/渠道进程；`git status` 225 条未跟踪记录（含本报告），`target/` 条目 0，无提交、无远端。
- 停止点：**A05 部分交付（仅密码库与全仓回归），等待负责人/Codex 明确是续做剩余适配层与双进程 E2E，还是按现状验收**；未提交、未推送、未进入 A06。
