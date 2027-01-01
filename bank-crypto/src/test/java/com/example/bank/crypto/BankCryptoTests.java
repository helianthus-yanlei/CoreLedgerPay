package com.example.bank.crypto;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A05 国密库正反测试（全部合成数据与运行时临时密钥）。 */
class BankCryptoTests {

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String code(Runnable r) {
        return assertThrows(CryptoException.class, r::run).getCode();
    }

    @Test
    void sm3MatchesKnownVectorAndHmacBlindIndexDependsOnKey() {
        assertEquals("66c7f0f462eeedd9d1f2d46bdc10e4e24167c4875cf2f7a2297da02b8f4ba8e0", Sm3.digestHex("abc"));
        byte[] k1 = Sm3.randomBytes(32);
        byte[] k2 = Sm3.randomBytes(32);
        assertEquals(Sm3.hmacHex(k1, "CARD|6222..."), Sm3.hmacHex(k1, "CARD|6222..."));
        assertNotEquals(Sm3.hmacHex(k1, "CARD|6222..."), Sm3.hmacHex(k2, "CARD|6222..."));
    }

    @Test
    void sm2SignatureDetectsTamperedMessageOrWrongPublicKey() {
        Sm2.KeyPair a = Sm2.generate();
        Sm2.KeyPair b = Sm2.generate();
        byte[] msg = utf8("A05|pay|amountFen=10000|currency=CNY");
        byte[] sig = Sm2.sign(a.privateKey(), msg);
        assertTrue(Sm2.verify(a.publicKey(), msg, sig));
        assertFalse(Sm2.verify(a.publicKey(), utf8("A05|pay|amountFen=10001|currency=CNY"), sig));
        assertFalse(Sm2.verify(b.publicKey(), msg, sig));
        byte[] tampered = sig.clone();
        tampered[tampered.length - 1] ^= 0x01;
        assertFalse(Sm2.verify(a.publicKey(), msg, tampered));
    }

    @Test
    void sm2KeyWrapUsesIndependentEncryptionKeyAndRejectsWrongPrivateKey() {
        Sm2.KeyPair enc = Sm2.generate();
        Sm2.KeyPair sign = Sm2.generate();
        Sm2.KeyPair other = Sm2.generate();
        byte[] sessionKey = Sm3.randomBytes(16);
        byte[] wrapped = Sm2.encrypt(enc.publicKey(), sessionKey);
        assertNotEquals(Sm3.hex(sessionKey), Sm3.hex(wrapped));
        assertEquals(Sm3.hex(sessionKey), Sm3.hex(Sm2.decrypt(enc.privateKey(), wrapped)));
        assertEquals("KEY_UNWRAP_FAILED", code(() -> Sm2.decrypt(other.privateKey(), wrapped)));
        assertEquals("KEY_UNWRAP_FAILED", code(() -> Sm2.decrypt(sign.privateKey(), wrapped)));
    }

    @Test
    void sm4GcmRoundTripAndAuthenticatesAadAndCiphertext() {
        byte[] key = Sm3.randomBytes(16);
        byte[] iv = Sm3.randomBytes(12);
        byte[] aad = utf8("A05-FIELD-1|CUSTOMER|C1|pan|k1");
        byte[] plain = utf8("synthetic-sensitive-value");
        byte[] cipher = Sm4Gcm.seal(key, iv, aad, plain);
        assertNotEquals(Sm3.hex(plain), Sm3.hex(cipher));
        assertEquals("synthetic-sensitive-value", new String(Sm4Gcm.open(key, iv, aad, cipher), StandardCharsets.UTF_8));
        assertEquals("DECRYPT_FAILED", code(() -> Sm4Gcm.open(key, iv, utf8("A05-FIELD-1|CUSTOMER|C2|pan|k1"), cipher)));
        byte[] tampered = cipher.clone();
        tampered[0] ^= 0x01;
        assertEquals("DECRYPT_FAILED", code(() -> Sm4Gcm.open(key, iv, aad, tampered)));
    }

    private ProtocolKeyRing paymentRing() {
        return new ProtocolKeyRing("bank-payment").addOwnSigning("pay-sign-v1", true).addOwnEncryption("pay-enc-v1", true);
    }

    private ProtocolKeyRing channelRing() {
        return new ProtocolKeyRing("bank-channel-mock").addOwnSigning("chan-sign-v1", true).addOwnEncryption("chan-enc-v1", true);
    }

    private void trustEachOther(ProtocolKeyRing payment, ProtocolKeyRing channel, String paySignId, String chanSignId) {
        channel.trustSigning("bank-payment", paySignId, payment.signingPublic(paySignId));
        payment.trustSigning("bank-channel-mock", chanSignId, channel.signingPublic(chanSignId));
        channel.trustEncryption("bank-payment", "pay-enc-v1", payment.encryptionPublic("pay-enc-v1"));
        payment.trustEncryption("bank-channel-mock", "chan-enc-v1", channel.encryptionPublic("chan-enc-v1"));
    }

    @Test
    void envelopeRoundTripAndTamperingAmountByOneFenOrSwappingCiphertextFails() {
        ProtocolKeyRing payment = paymentRing();
        ProtocolKeyRing channel = channelRing();
        trustEachOther(payment, channel, "pay-sign-v1", "chan-sign-v1");
        long now = 1_800_000_000L;
        String req = "CH-REQ-001";
        String payload = "{\"channelRequestNo\":\"CH-REQ-001\",\"payeeAccountRef\":\"SYN-PAYEE-1\",\"amountFen\":10000,\"currency\":\"CNY\"}";
        String env = SecureEnvelopeCodec.seal(payment, "bank-channel-mock", "chan-enc-v1", channel.encryptionPublic("chan-enc-v1"), req, utf8(payload), now);
        assertFalse(env.contains("10000"));
        assertFalse(env.contains("SYN-PAYEE-1"));
        SecureEnvelopeCodec.Opened opened = SecureEnvelopeCodec.open(channel, env, now + 1, SecureEnvelopeCodec.MAX_SKEW_SECONDS, new SecureEnvelopeCodec.InMemoryNonceStore());
        assertEquals("bank-payment", opened.sender());
        assertEquals(req, opened.requestNo());
        assertEquals(payload, new String(opened.plaintext(), StandardCharsets.UTF_8));

        // 金额在密文中改一分（或任何密文/签名篡改）都会被认证/验签拒绝
        String changed = env.replace("\"ciphertext\":\"", "\"ciphertext\":\"A");
        assertEquals("BAD_SIGNATURE", code(() -> SecureEnvelopeCodec.open(channel, changed, now + 1, 120, new SecureEnvelopeCodec.InMemoryNonceStore())));

        // 密文串换：把另一请求的 ciphertext 复制到本封包（签名不再匹配）
        String env2 = SecureEnvelopeCodec.seal(payment, "bank-channel-mock", "chan-enc-v1", channel.encryptionPublic("chan-enc-v1"), "CH-REQ-002", utf8(payload.replace("10000", "20000")), now);
        com.fasterxml.jackson.databind.ObjectMapper m = new com.fasterxml.jackson.databind.ObjectMapper();
        try {
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> a = m.readValue(env, java.util.LinkedHashMap.class);
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> b = m.readValue(env2, java.util.LinkedHashMap.class);
            a.put("ciphertext", b.get("ciphertext"));
            String swapped = m.writeValueAsString(a);
            assertEquals("BAD_SIGNATURE", code(() -> SecureEnvelopeCodec.open(channel, swapped, now + 1, 120, new SecureEnvelopeCodec.InMemoryNonceStore())));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void envelopeRejectsReplayStaleWrongReceiverUnknownSignerWrongKeyAndVersion() {
        ProtocolKeyRing payment = paymentRing();
        ProtocolKeyRing channel = channelRing();
        trustEachOther(payment, channel, "pay-sign-v1", "chan-sign-v1");
        long now = 1_800_000_000L;
        String env = SecureEnvelopeCodec.seal(payment, "bank-channel-mock", "chan-enc-v1", channel.encryptionPublic("chan-enc-v1"), "R1", utf8("{\"amountFen\":100}"), now);
        SecureEnvelopeCodec.InMemoryNonceStore nonces = new SecureEnvelopeCodec.InMemoryNonceStore();
        assertTrue(SecureEnvelopeCodec.open(channel, env, now, 120, nonces).plaintext().length > 0);
        assertEquals("NONCE_REPLAY", code(() -> SecureEnvelopeCodec.open(channel, env, now, 120, nonces)));
        assertEquals("NONCE_REPLAY", code(() -> SecureEnvelopeCodec.open(channel, env, now, 120, null)));
        // 新封包但时间戳超出窗口（用同一时间戳签名、观察时 now+1000）
        assertEquals("TIMESTAMP_OUT_OF_WINDOW", code(() -> SecureEnvelopeCodec.open(channel, env, now + 1000, 120, new SecureEnvelopeCodec.InMemoryNonceStore())));
        // 收件人不符：给 payment 的签封让 channel 打开
        String wrongReceiver = SecureEnvelopeCodec.seal(payment, "bank-payment", "pay-enc-v1", payment.encryptionPublic("pay-enc-v1"), "R2", utf8("{}"), now);
        assertEquals("BAD_RECEIVER", code(() -> SecureEnvelopeCodec.open(channel, wrongReceiver, now, 120, new SecureEnvelopeCodec.InMemoryNonceStore())));
        // 未信任的发送方签名公钥
        ProtocolKeyRing stranger = new ProtocolKeyRing("bank-payment").addOwnSigning("untrusted-sign-v9", true).addOwnEncryption("pay-enc-v1", true);
        String unknownSigner = SecureEnvelopeCodec.seal(stranger, "bank-channel-mock", "chan-enc-v1", channel.encryptionPublic("chan-enc-v1"), "R3", utf8("{}"), now);
        assertEquals("UNKNOWN_SIGNER", code(() -> SecureEnvelopeCodec.open(channel, unknownSigner, now, 120, new SecureEnvelopeCodec.InMemoryNonceStore())));
        // 错密钥：channel 信任的签名公钥是另一把
        ProtocolKeyRing wrongTrust = channelRing().addOwnSigning("chan-sign-v1", true).addOwnEncryption("chan-enc-v1", true);
        wrongTrust.trustSigning("bank-payment", "pay-sign-v1", Sm2.generate().publicKey());
        String good = SecureEnvelopeCodec.seal(payment, "bank-channel-mock", "chan-enc-v1", channel.encryptionPublic("chan-enc-v1"), "R4", utf8("{}"), now);
        assertEquals("BAD_SIGNATURE", code(() -> SecureEnvelopeCodec.open(wrongTrust, good, now, 120, new SecureEnvelopeCodec.InMemoryNonceStore())));
        // 未知接收方加密密钥版本
        String badEncId = SecureEnvelopeCodec.seal(payment, "bank-channel-mock", "missing-enc", channel.encryptionPublic("chan-enc-v1"), "R5", utf8("{}"), now);
        assertEquals("UNKNOWN_ENCRYPTION_KEY", code(() -> SecureEnvelopeCodec.open(channel, badEncId, now, 120, new SecureEnvelopeCodec.InMemoryNonceStore())));
        // 不支持版本 / 非法格式
        assertEquals("UNSUPPORTED_VERSION", code(() -> SecureEnvelopeCodec.open(channel, env.replace("A05-ENV-1", "A05-ENV-0"), now, 120, new SecureEnvelopeCodec.InMemoryNonceStore())));
        assertEquals("MALFORMED_ENVELOPE", code(() -> SecureEnvelopeCodec.open(channel, "not-json", now, 120, new SecureEnvelopeCodec.InMemoryNonceStore())));
    }

    @Test
    void keyRotationNewWritesUseNewVersionWhileHistoricalEnvelopesStillVerify() {
        ProtocolKeyRing payment = paymentRing();
        ProtocolKeyRing channel = channelRing();
        trustEachOther(payment, channel, "pay-sign-v1", "chan-sign-v1");
        long now = 1_800_000_000L;
        // 轮换前生成、尚未被接收的历史签封（签名密钥版本 v1）
        String historical = SecureEnvelopeCodec.seal(payment, "bank-channel-mock", "chan-enc-v1", channel.encryptionPublic("chan-enc-v1"), "OLD-1", utf8("{\"amountFen\":500}"), now);
        // 轮换：payment 新增并启用签名密钥 v2，channel 的可信公钥同时保留 v1 并登记 v2
        payment.addOwnSigning("pay-sign-v2", true);
        channel.trustSigning("bank-payment", "pay-sign-v2", payment.signingPublic("pay-sign-v2"));
        String fresh = SecureEnvelopeCodec.seal(payment, "bank-channel-mock", "chan-enc-v1", channel.encryptionPublic("chan-enc-v1"), "NEW-1", utf8("{\"amountFen\":700}"), now + 5);
        assertTrue(fresh.contains("pay-sign-v2"));
        SecureEnvelopeCodec.Opened oldOpened = SecureEnvelopeCodec.open(channel, historical, now + 10, 120, new SecureEnvelopeCodec.InMemoryNonceStore());
        assertEquals("pay-sign-v1", oldOpened.signKeyId());
        assertEquals("{\"amountFen\":500}", new String(oldOpened.plaintext(), StandardCharsets.UTF_8));
        SecureEnvelopeCodec.Opened newOpened = SecureEnvelopeCodec.open(channel, fresh, now + 10, 120, new SecureEnvelopeCodec.InMemoryNonceStore());
        assertEquals("pay-sign-v2", newOpened.signKeyId());
        assertEquals("{\"amountFen\":700}", new String(newOpened.plaintext(), StandardCharsets.UTF_8));
    }

    @Test
    void sensitiveFieldMaskBindingRotationBlindIndexAndReconcile() {
        DataKeyRing ring = new DataKeyRing("data-v1");
        String syntheticPan = "6222021234567890123";
        String syntheticId = "110101199001011234";
        SensitiveFieldCodec.ProtectedField panV1 = SensitiveFieldCodec.protect(ring, "CUSTOMER", "CUST-001", "pan", syntheticPan);
        SensitiveFieldCodec.ProtectedField idV1 = SensitiveFieldCodec.protect(ring, "CUSTOMER", "CUST-001", "idNo", syntheticId);
        // 密文对象与掩码不含明文
        assertNotEquals(syntheticPan, panV1.ciphertext());
        assertFalse(panV1.ciphertext().contains(syntheticPan));
        assertEquals("622202*********0123", panV1.mask());
        assertEquals("110***********1234", idV1.mask());
        assertFalse(idV1.mask().equals(syntheticId));
        assertEquals("data-v1", panV1.keyId());
        assertEquals(syntheticPan, SensitiveFieldCodec.reveal(ring, "CUSTOMER", "CUST-001", "pan", panV1));
        assertTrue(SensitiveFieldCodec.reconcile(ring, "CUSTOMER", "CUST-001", "pan", panV1, syntheticPan));
        assertFalse(SensitiveFieldCodec.reconcile(ring, "CUSTOMER", "CUST-001", "pan", panV1, syntheticPan + "9"));
        // 盲索引：同字段同值稳定，不同字段不同；不含明文
        SensitiveFieldCodec.ProtectedField sameAgain = SensitiveFieldCodec.protect(ring, "CUSTOMER", "CUST-001", "pan", syntheticPan);
        assertEquals(panV1.blindIndex(), sameAgain.blindIndex());
        assertNotEquals(panV1.blindIndex(), idV1.blindIndex());
        assertFalse(panV1.blindIndex().contains(syntheticPan));
        // 字段绑定：跨记录/跨实体/跨字段串换密文均失败
        String m1 = code(() -> SensitiveFieldCodec.reveal(ring, "CUSTOMER", "CUST-002", "pan", panV1));
        String m2 = code(() -> SensitiveFieldCodec.reveal(ring, "ACCOUNT", "CUST-001", "pan", panV1));
        String m3 = code(() -> SensitiveFieldCodec.reveal(ring, "CUSTOMER", "CUST-001", "idNo", panV1));
        assertEquals("FIELD_BINDING_MISMATCH", m1);
        assertEquals("FIELD_BINDING_MISMATCH", m2);
        assertEquals("FIELD_BINDING_MISMATCH", m3);
        // 轮换：新写用 data-v2；旧密文仍按 keyId 历史读取；新密钥环无法解旧密文
        ring.rotateTo("data-v2");
        SensitiveFieldCodec.ProtectedField panV2 = SensitiveFieldCodec.protect(ring, "CUSTOMER", "CUST-001", "pan", syntheticPan);
        assertEquals("data-v2", panV2.keyId());
        assertNotEquals(panV1.ciphertext(), panV2.ciphertext());
        assertEquals(syntheticPan, SensitiveFieldCodec.reveal(ring, "CUSTOMER", "CUST-001", "pan", panV1));
        assertEquals(syntheticPan, SensitiveFieldCodec.reveal(ring, "CUSTOMER", "CUST-001", "pan", panV2));
        assertEquals("UNKNOWN_DATA_KEY", code(() -> SensitiveFieldCodec.reveal(new DataKeyRing("data-v2"), "CUSTOMER", "CUST-001", "pan", panV1)));
        assertEquals("FIELD_VERSION_UNSUPPORTED", code(() -> SensitiveFieldCodec.reveal(ring, "CUSTOMER", "CUST-001", "pan",
                new SensitiveFieldCodec.ProtectedField("A05-FIELD-0", panV2.keyId(), panV2.iv(), panV2.ciphertext(), panV2.mask(), panV2.blindIndex()))));
    }

    @Test
    void externalKeyFilesLoadRotateAndRestartRestoreOldSensitiveDataAndHistoricalEnvelopes(@TempDir Path dir) {
        KeyRingFiles.init(dir);
        ProtocolKeyRing pay1 = KeyRingFiles.loadProtocol(dir, "bank-payment");
        ProtocolKeyRing chan1 = KeyRingFiles.loadProtocol(dir, "bank-channel-mock");
        long now = 1_800_000_000L;
        String oldEnv = SecureEnvelopeCodec.seal(pay1, "bank-channel-mock", "v1", chan1.encryptionPublic("v1"), "OLD-ENV", utf8("{\"amountFen\":100}"), now);
        DataKeyRing ledger1 = KeyRingFiles.loadData(dir, "bank-ledger");
        SensitiveFieldCodec.ProtectedField oldField = SensitiveFieldCodec.protect(ledger1, "CUSTOMER", "C1", "pan", "6222021234567890123");
        assertEquals("v1", oldField.keyId());
        // 轮换（两方 + ledger 数据密钥），随后重新从文件装载，模拟进程重启
        KeyRingFiles.rotate(dir, "bank-payment", "v2", "v2", "v2");
        KeyRingFiles.rotate(dir, "bank-channel-mock", "v2", "v2", "v2");
        KeyRingFiles.rotate(dir, "bank-ledger", "v2", "v2", "data-v2");
        ProtocolKeyRing pay2 = KeyRingFiles.loadProtocol(dir, "bank-payment");
        ProtocolKeyRing chan2 = KeyRingFiles.loadProtocol(dir, "bank-channel-mock");
        assertEquals("v2", pay2.currentSignKeyId());
        assertEquals("v2", chan2.currentEncKeyId());
        // 历史 v1 封包在重启+轮换后仍可验签（可信旧公钥与旧加密私钥保留）
        SecureEnvelopeCodec.Opened oldOpened = SecureEnvelopeCodec.open(chan2, oldEnv, now + 5, 120, new SecureEnvelopeCodec.InMemoryNonceStore());
        assertEquals("v1", oldOpened.signKeyId());
        // 新写入使用新版本签名/加密密钥
        String newEnv = SecureEnvelopeCodec.seal(pay2, "bank-channel-mock", chan2.currentEncKeyId(), chan2.encryptionPublic("v2"), "NEW-ENV", utf8("{\"amountFen\":200}"), now + 6);
        assertTrue(newEnv.contains("\"signKeyId\":\"v2\""));
        assertEquals("v2", SecureEnvelopeCodec.open(chan2, newEnv, now + 7, 120, new SecureEnvelopeCodec.InMemoryNonceStore()).signKeyId());
        // 用旧签名密钥版本签发（历史验签/重放测试）仍被接受
        String historicalSigned = SecureEnvelopeCodec.seal(pay2, "v1", "bank-channel-mock", "v1", chan2.encryptionPublic("v1"), "HIST-ENV", utf8("{}"), now + 1);
        assertEquals("v1", SecureEnvelopeCodec.open(chan2, historicalSigned, now + 2, 120, new SecureEnvelopeCodec.InMemoryNonceStore()).signKeyId());
        // 数据密钥：重启后旧密文按 data-v1 历史读取，新写入用 data-v2
        DataKeyRing ledger2 = KeyRingFiles.loadData(dir, "bank-ledger");
        assertEquals("data-v2", ledger2.currentKeyId());
        assertEquals("6222021234567890123", SensitiveFieldCodec.reveal(ledger2, "CUSTOMER", "C1", "pan", oldField));
        SensitiveFieldCodec.ProtectedField newField = SensitiveFieldCodec.protect(ledger2, "CUSTOMER", "C1", "pan", "6222021234567890123");
        assertEquals("data-v2", newField.keyId());
        assertTrue(SensitiveFieldCodec.reconcile(ledger2, "CUSTOMER", "C1", "pan", oldField, "6222021234567890123"));
    }

    @Test
    void envelopeRejectsUnknownDuplicateAndInjectionFields() {
        ProtocolKeyRing payment = paymentRing();
        ProtocolKeyRing channel = channelRing();
        trustEachOther(payment, channel, "pay-sign-v1", "chan-sign-v1");
        long now = 1_800_000_000L;
        assertEquals("BAD_REQUEST_NO", code(() -> SecureEnvelopeCodec.seal(payment, "bank-channel-mock", "chan-enc-v1", channel.encryptionPublic("chan-enc-v1"), "REQ|INJECT", utf8("{}"), now)));
        String env = SecureEnvelopeCodec.seal(payment, "bank-channel-mock", "chan-enc-v1", channel.encryptionPublic("chan-enc-v1"), "REQ-1", utf8("{}"), now);
        String extra = env.replaceFirst("\\{", "{\"extra\":\"x\",");
        assertEquals("MALFORMED_ENVELOPE", code(() -> SecureEnvelopeCodec.open(channel, extra, now, 120, new SecureEnvelopeCodec.InMemoryNonceStore())));
        String dup = env.replaceFirst("\"version\":\"A05-ENV-1\"", "\"version\":\"A05-ENV-1\",\"version\":\"A05-ENV-1\"");
        assertEquals("MALFORMED_ENVELOPE", code(() -> SecureEnvelopeCodec.open(channel, dup, now, 120, new SecureEnvelopeCodec.InMemoryNonceStore())));
        String injected = env.replaceFirst("\"sender\":\"bank-payment\"", "\"sender\":\"bank-payment|evil\"");
        assertEquals("BAD_SENDER", code(() -> SecureEnvelopeCodec.open(channel, injected, now, 120, new SecureEnvelopeCodec.InMemoryNonceStore())));
        String hugeNonce = env.replaceFirst("\"nonce\":\"[^\"]+\"", "\"nonce\":\"" + "A".repeat(200) + "\"");
        assertEquals("MALFORMED_ENVELOPE", code(() -> SecureEnvelopeCodec.open(channel, hugeNonce, now, 120, new SecureEnvelopeCodec.InMemoryNonceStore())));
        assertEquals("UNSUPPORTED_VERSION", code(() -> SecureEnvelopeCodec.open(channel, env.replaceFirst("A05-ENV-1", "A05-ENV-9"), now, 120, new SecureEnvelopeCodec.InMemoryNonceStore())));
    }

    @Test
    void rotateVersionsAreImmutablePartialConflictsConcurrentSafeAndPeerCurrentIsExplicit(@TempDir Path dir) throws Exception {
        KeyRingFiles.init(dir);
        KeyRingFiles.rotate(dir, "bank-payment", "v2", "v2", "v2");
        byte[] pubV2 = KeyRingFiles.loadProtocol(dir, "bank-payment").signingPublic("v2");
        assertEquals("VERSION_ALREADY_EXISTS", code(() -> KeyRingFiles.rotate(dir, "bank-payment", "v2", "v2", "v2")));
        ProtocolKeyRing pAfter = KeyRingFiles.loadProtocol(dir, "bank-payment");
        assertEquals("v2", pAfter.currentSignKeyId());
        assertTrue(java.util.Arrays.equals(pubV2, pAfter.signingPublic("v2")));
        // 部分版本冲突：仅有目标版本的一个文件时拒绝且不覆盖、不切换 current
        java.nio.file.Files.write(dir.resolve("bank-payment.sign.v3.priv"), Sm3.hex(Sm3.randomBytes(32)).getBytes(StandardCharsets.UTF_8));
        assertEquals("PARTIAL_VERSION_CONFLICT", code(() -> KeyRingFiles.rotate(dir, "bank-payment", "v3", "v3", "v3")));
        assertFalse(java.nio.file.Files.exists(dir.resolve("bank-payment.sign.v3.pub")));
        java.nio.file.Files.delete(dir.resolve("bank-payment.sign.v3.priv"));
        assertEquals("v2", KeyRingFiles.loadProtocol(dir, "bank-payment").currentSignKeyId());
        KeyRingFiles.rotate(dir, "bank-payment", "v10", "v10", "v10");
        KeyRingFiles.rotate(dir, "bank-channel-mock", "v10", "v10", "v10");
        ProtocolKeyRing p = KeyRingFiles.loadProtocol(dir, "bank-payment");
        ProtocolKeyRing c = KeyRingFiles.loadProtocol(dir, "bank-channel-mock");
        Object[] chanCurrent = p.latestTrustedEncryption("bank-channel-mock");
        Object[] payCurrent = c.latestTrustedEncryption("bank-payment");
        assertEquals("v10", chanCurrent[0]);
        assertEquals("v10", payCurrent[0]);
        long now = 1_800_000_000L;
        String env = SecureEnvelopeCodec.seal(p, "bank-channel-mock", (String) chanCurrent[0], (byte[]) chanCurrent[1], "ROT-10", utf8("{}"), now);
        assertTrue(env.contains("\"encKeyId\":\"v10\""));
        assertTrue(env.contains("\"signKeyId\":\"v10\""));
        assertEquals("v10", SecureEnvelopeCodec.open(c, env, now, 120, new SecureEnvelopeCodec.InMemoryNonceStore()).encKeyId());
        // 同 JVM 8 线程并发轮换同一新版本：恰好 1 个成功，其余 VERSION_ALREADY_EXISTS，不抛 OverlappingFileLockException
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<String>> fs = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) {
            fs.add(pool.submit(() -> {
                go.await();
                try {
                    KeyRingFiles.rotate(dir, "bank-channel-mock", "v20", "v20", "v20");
                    return "OK";
                } catch (CryptoException e) {
                    return e.getCode();
                }
            }));
        }
        go.countDown();
        int ok = 0;
        int conflict = 0;
        for (java.util.concurrent.Future<String> f : fs) {
            String r = f.get();
            if ("OK".equals(r)) {
                ok++;
            } else if ("VERSION_ALREADY_EXISTS".equals(r)) {
                conflict++;
            }
        }
        pool.shutdownNow();
        assertEquals(1, ok);
        assertEquals(7, conflict);
        assertEquals("v20", KeyRingFiles.loadProtocol(dir, "bank-channel-mock").currentEncKeyId());
        assertEquals("v20", KeyRingFiles.loadProtocol(dir, "bank-payment").latestTrustedEncryption("bank-channel-mock")[0]);
    }
}
