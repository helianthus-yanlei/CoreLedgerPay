package com.example.bank.crypto;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * A05 渠道报文签封协议（版本 A05-ENV-1）。编码：所有字段以 UTF-8 长度前缀编码 lp(s)=s.length()+":"+s，
 * 固定顺序拼接（无分隔符歧义）：version,sender,receiver,signKeyId,encKeyId,requestNo,timestamp,nonce,wrappedKey,iv,ciphertext；
 * 签名覆盖全部字段的 lp 串；SM4-GCM AAD 绑定除 ciphertext/signature 外的全部头字段。
 * 严格解析：重复字段/未知字段/缺失字段/超长/非法字符/非规范 Base64 一律拒绝；可信公钥与密钥版本显式校验。
 */
public final class SecureEnvelopeCodec {

    public static final String VERSION = "A05-ENV-1";
    public static final long MAX_SKEW_SECONDS = 120L;
    private static final Set<String> ENVELOPE_KEYS = Set.of("version", "sender", "receiver", "signKeyId", "encKeyId", "requestNo",
            "timestamp", "nonce", "wrappedKey", "iv", "ciphertext", "signature");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern B64 = Pattern.compile("[A-Za-z0-9+/]+={0,2}");
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    private SecureEnvelopeCodec() {
    }

    public record Opened(String sender, String receiver, String signKeyId, String encKeyId, String requestNo,
                         long timestamp, String nonce, byte[] plaintext) {
    }

    public interface NonceStore {
        boolean consume(String sender, String nonce, long ttlSeconds);
    }

    public static final class InMemoryNonceStore implements NonceStore {
        private final Map<String, Long> seen = new ConcurrentHashMap<>();

        @Override
        public boolean consume(String sender, String nonce, long ttlSeconds) {
            long now = System.currentTimeMillis();
            long exp = now + ttlSeconds * 1000L;
            boolean[] fresh = {false};
            seen.compute(sender + "|" + nonce, (k, old) -> {
                if (old == null || old < now) {
                    fresh[0] = true;
                    return exp;
                }
                return old;
            });
            if (seen.size() > 50_000) {
                seen.entrySet().removeIf(e -> e.getValue() < now);
            }
            return fresh[0];
        }
    }

    private static String lp(String v) {
        return v.length() + ":" + v;
    }

    private static String canonical(String version, String sender, String receiver, String signKeyId, String encKeyId,
                                    String requestNo, long timestamp, String nonce, String wrappedKey, String iv, String ciphertext) {
        return lp(version) + lp(sender) + lp(receiver) + lp(signKeyId) + lp(encKeyId) + lp(requestNo)
                + lp(Long.toString(timestamp)) + lp(nonce) + lp(wrappedKey) + lp(iv) + lp(ciphertext);
    }

    private static byte[] aad(String version, String sender, String receiver, String signKeyId, String encKeyId,
                              String requestNo, long timestamp, String nonce, String wrappedKey, String iv) {
        return (lp(version) + lp(sender) + lp(receiver) + lp(signKeyId) + lp(encKeyId) + lp(requestNo)
                + lp(Long.toString(timestamp)) + lp(nonce) + lp(wrappedKey) + lp(iv)).getBytes(StandardCharsets.UTF_8);
    }

    private static void requireId(String code, String value) {
        if (value == null || !ID.matcher(value).matches()) {
            throw new CryptoException(code, "签封标识字段非法");
        }
    }

    private static void requireB64(String value, int maxLen) {
        if (value == null || value.isEmpty() || value.length() > maxLen || !B64.matcher(value).matches()) {
            throw new CryptoException("MALFORMED_ENVELOPE", "签封编码字段非法");
        }
    }

    public static String seal(ProtocolKeyRing senderRing, String receiverOwner, String receiverEncKeyId,
                              byte[] receiverEncPublicKey, String requestNo, byte[] plaintext, long timestamp) {
        return seal(senderRing, senderRing.currentSignKeyId(), receiverOwner, receiverEncKeyId, receiverEncPublicKey, requestNo, plaintext, timestamp);
    }

    /** 可指定签名密钥版本（仅用于验证历史版本密钥仍可信；正常新写入使用 currentSignKeyId）。 */
    public static String seal(ProtocolKeyRing senderRing, String signKeyId, String receiverOwner, String receiverEncKeyId,
                              byte[] receiverEncPublicKey, String requestNo, byte[] plaintext, long timestamp) {
        String sender = senderRing.owner();
        requireId("BAD_SENDER", sender);
        requireId("BAD_RECEIVER", receiverOwner);
        requireId("BAD_KEY_ID", signKeyId);
        requireId("BAD_KEY_ID", receiverEncKeyId);
        requireId("BAD_REQUEST_NO", requestNo);
        String nonce = Sm3.b64(Sm3.randomBytes(18));
        byte[] sessionKey = Sm3.randomBytes(Sm4Gcm.KEY_BYTES);
        byte[] iv = Sm3.randomBytes(Sm4Gcm.IV_BYTES);
        String wrappedKey = Sm3.b64(Sm2.encrypt(receiverEncPublicKey, sessionKey));
        String ivB64 = Sm3.b64(iv);
        byte[] cipher = Sm4Gcm.seal(sessionKey, iv, aad(VERSION, sender, receiverOwner, signKeyId, receiverEncKeyId,
                requestNo, timestamp, nonce, wrappedKey, ivB64), plaintext);
        String ciphertext = Sm3.b64(cipher);
        String canonical = canonical(VERSION, sender, receiverOwner, signKeyId, receiverEncKeyId, requestNo,
                timestamp, nonce, wrappedKey, ivB64, ciphertext);
        String signature = Sm3.b64(Sm2.sign(senderRing.signingPrivate(signKeyId), canonical.getBytes(StandardCharsets.UTF_8)));
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("version", VERSION);
        env.put("sender", sender);
        env.put("receiver", receiverOwner);
        env.put("signKeyId", signKeyId);
        env.put("encKeyId", receiverEncKeyId);
        env.put("requestNo", requestNo);
        env.put("timestamp", timestamp);
        env.put("nonce", nonce);
        env.put("wrappedKey", wrappedKey);
        env.put("iv", ivB64);
        env.put("ciphertext", ciphertext);
        env.put("signature", signature);
        try {
            return MAPPER.writeValueAsString(env);
        } catch (Exception e) {
            throw new CryptoException("SEAL_FAILED", "签封序列化失败");
        }
    }

    public static Opened open(ProtocolKeyRing receiverRing, String envelopeJson, long nowEpochSeconds,
                              long maxSkewSeconds, NonceStore nonceStore) {
        return open(receiverRing, envelopeJson, nowEpochSeconds, maxSkewSeconds, nonceStore, true);
    }

    /**
     * requireNonceProtection=true：写命令/回执必须原子防重放（存储缺失即拒绝 NONCE_REPLAY）；
     * false：仅用于已签名验签的只读查单（防重放存储不可用时仍保留授权查单能力，不产生资金/状态效果）。
     */
    public static Opened open(ProtocolKeyRing receiverRing, String envelopeJson, long nowEpochSeconds,
                              long maxSkewSeconds, NonceStore nonceStore, boolean requireNonceProtection) {
        Object parsed;
        try {
            parsed = MAPPER.readValue(envelopeJson == null ? "" : envelopeJson, Object.class);
        } catch (Exception e) {
            throw new CryptoException("MALFORMED_ENVELOPE", "签封格式非法");
        }
        if (!(parsed instanceof Map<?, ?> rawMap)) {
            throw new CryptoException("MALFORMED_ENVELOPE", "签封必须为 JSON 对象");
        }
        if (rawMap.size() != ENVELOPE_KEYS.size() || !rawMap.keySet().containsAll(ENVELOPE_KEYS)) {
            throw new CryptoException("MALFORMED_ENVELOPE", "签封字段集合不符合协议（缺失或未知字段）");
        }
        Object tsObj = rawMap.get("timestamp");
        long timestamp;
        if (tsObj instanceof Integer || tsObj instanceof Long) {
            timestamp = ((Number) tsObj).longValue();
        } else if (tsObj instanceof String s && s.matches("[0-9]{1,19}")) {
            timestamp = Long.parseLong(s);
        } else {
            throw new CryptoException("MALFORMED_ENVELOPE", "时间戳类型非法");
        }
        String version = str(rawMap, "version");
        if (!VERSION.equals(version)) {
            throw new CryptoException("UNSUPPORTED_VERSION", "签封协议版本不受支持");
        }
        String sender = str(rawMap, "sender");
        String receiver = str(rawMap, "receiver");
        String signKeyId = str(rawMap, "signKeyId");
        String encKeyId = str(rawMap, "encKeyId");
        String requestNo = str(rawMap, "requestNo");
        String nonce = str(rawMap, "nonce");
        String wrappedKey = str(rawMap, "wrappedKey");
        String iv = str(rawMap, "iv");
        String ciphertext = str(rawMap, "ciphertext");
        String signature = str(rawMap, "signature");
        requireId("BAD_SENDER", sender);
        requireId("BAD_RECEIVER", receiver);
        requireId("BAD_KEY_ID", signKeyId);
        requireId("BAD_KEY_ID", encKeyId);
        requireId("BAD_REQUEST_NO", requestNo);
        requireB64(nonce, 128);
        requireB64(wrappedKey, 1024);
        requireB64(iv, 64);
        requireB64(ciphertext, 1_000_000);
        requireB64(signature, 512);
        if (!receiverRing.owner().equals(receiver)) {
            throw new CryptoException("BAD_RECEIVER", "签封收件人与本服务不符");
        }
        byte[] signerPub = receiverRing.trustedSigning(sender, signKeyId);
        if (signerPub == null) {
            throw new CryptoException("UNKNOWN_SIGNER", "发送方签名公钥未受信任");
        }
        String canonical = canonical(version, sender, receiver, signKeyId, encKeyId, requestNo, timestamp, nonce, wrappedKey, iv, ciphertext);
        boolean ok;
        try {
            ok = Sm2.verify(signerPub, canonical.getBytes(StandardCharsets.UTF_8), Sm3.unb64(signature));
        } catch (RuntimeException e) {
            ok = false;
        }
        if (!ok) {
            throw new CryptoException("BAD_SIGNATURE", "签封签名校验失败（内容被篡改或密钥不符）");
        }
        if (Math.abs(nowEpochSeconds - timestamp) > maxSkewSeconds) {
            throw new CryptoException("TIMESTAMP_OUT_OF_WINDOW", "签封时间超出允许窗口");
        }
        if (requireNonceProtection) {
            if (nonceStore == null || !nonceStore.consume(sender, nonce, maxSkewSeconds * 2)) {
                throw new CryptoException("NONCE_REPLAY", "签封 nonce 重放或防重放不可用");
            }
        }
        byte[] priv = receiverRing.encryptionPrivate(encKeyId);
        if (priv == null) {
            throw new CryptoException("UNKNOWN_ENCRYPTION_KEY", "接收方加密密钥版本不存在");
        }
        try {
            byte[] sessionKey = Sm2.decrypt(priv, Sm3.unb64(wrappedKey));
            byte[] plain = Sm4Gcm.open(sessionKey, Sm3.unb64(iv), aad(version, sender, receiver, signKeyId, encKeyId, requestNo,
                    timestamp, nonce, wrappedKey, iv), Sm3.unb64(ciphertext));
            return new Opened(sender, receiver, signKeyId, encKeyId, requestNo, timestamp, nonce, plain);
        } catch (RuntimeException e) {
            throw new CryptoException("DECRYPT_FAILED", "签封认证解密失败");
        }
    }

    private static String str(Map<?, ?> env, String key) {
        Object v = env.get(key);
        if (!(v instanceof String s)) {
            throw new CryptoException("MALFORMED_ENVELOPE", "签封字段类型非法");
        }
        return s;
    }
}
