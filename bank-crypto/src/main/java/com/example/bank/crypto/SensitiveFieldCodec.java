package com.example.bank.crypto;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 敏感字段保护（版本 A05-FIELD-1）：SM4-GCM 加密（密文含认证标签）、独立 IV、密钥 keyId、AAD 绑定
 * 记录标识|实体|字段|版本，防止密文跨记录/跨实体/跨字段串换；同时给出掩码与独立 HMAC-SM3 盲索引（等值检索用）。
 * 明文只在调用方内存中出现，密文对象不包含明文。
 */
public final class SensitiveFieldCodec {

    public static final String VERSION = "A05-FIELD-1";

    private SensitiveFieldCodec() {
    }

    public record ProtectedField(String version, String keyId, String iv, String ciphertext, String mask, String blindIndex) {
    }

    private static String aad(String entity, String recordId, String field, String keyId) {
        return VERSION + "|" + entity + "|" + recordId + "|" + field + "|" + keyId;
    }

    public static ProtectedField protect(DataKeyRing ring, String entity, String recordId, String field, String plaintext) {
        require(entity, recordId, field);
        if (plaintext == null || plaintext.isEmpty()) {
            throw new CryptoException("FIELD_EMPTY", "敏感字段不能为空");
        }
        String keyId = ring.currentKeyId();
        byte[] iv = Sm3.randomBytes(Sm4Gcm.IV_BYTES);
        byte[] cipher = Sm4Gcm.seal(ring.key(keyId), iv, aad(entity, recordId, field, keyId).getBytes(StandardCharsets.UTF_8),
                plaintext.getBytes(StandardCharsets.UTF_8));
        String blind = blindIndex(ring, entity, field, plaintext);
        return new ProtectedField(VERSION, keyId, Sm3.b64(iv), Sm3.b64(cipher), Masking.mask(field, plaintext), blind);
    }

    /** 独立 HMAC-SM3 盲索引（等值检索用；不暴露明文，不用于验证发送者身份）。 */
    public static String blindIndex(DataKeyRing ring, String entity, String field, String plaintext) {
        return Sm3.hmacHex(ring.indexKey(), entity + "|" + field + "|" + plaintext);
    }

    public static String reveal(DataKeyRing ring, String entity, String recordId, String field, ProtectedField protectedField) {
        require(entity, recordId, field);
        if (protectedField == null || !VERSION.equals(protectedField.version())) {
            throw new CryptoException("FIELD_VERSION_UNSUPPORTED", "敏感字段保护版本不受支持");
        }
        byte[] key = ring.key(protectedField.keyId());
        try {
            byte[] plain = Sm4Gcm.open(key, Sm3.unb64(protectedField.iv()),
                    aad(entity, recordId, field, protectedField.keyId()).getBytes(StandardCharsets.UTF_8),
                    Sm3.unb64(protectedField.ciphertext()));
            return new String(plain, StandardCharsets.UTF_8);
        } catch (CryptoException e) {
            throw new CryptoException("FIELD_BINDING_MISMATCH", "敏感字段密文绑定校验失败（记录/实体/字段/密钥不符或密文被篡改）");
        }
    }

    /** 迁移核对：解密后与期望明文的摘要常量时间比较（不输出明文）。 */
    public static boolean reconcile(DataKeyRing ring, String entity, String recordId, String field, ProtectedField protectedField, String expectedPlaintext) {
        String actual = reveal(ring, entity, recordId, field, protectedField);
        return MessageDigest.isEqual(Sm3.digest(actual.getBytes(StandardCharsets.UTF_8)), Sm3.digest(expectedPlaintext.getBytes(StandardCharsets.UTF_8)));
    }

    private static void require(String entity, String recordId, String field) {
        if (entity == null || entity.isBlank() || recordId == null || recordId.isBlank() || field == null || field.isBlank()) {
            throw new CryptoException("FIELD_BINDING_MISSING", "敏感字段缺少绑定标识（实体/记录/字段）");
        }
    }

    /** 掩码：卡号保留前 6 后 4；证件类保留前 3 后 4；其他保留前 2 后 2；短值全部掩盖。不返回完整明文。 */
    public static final class Masking {
        private Masking() {
        }

        public static String mask(String field, String value) {
            if (value == null || value.isEmpty()) {
                return "****";
            }
            String f = field == null ? "" : field.toLowerCase();
            int first;
            int last;
            if (f.contains("pan") || f.contains("card")) {
                first = 6;
                last = 4;
            } else if (f.contains("id") || f.contains("credential") || f.contains("cert")) {
                first = 3;
                last = 4;
            } else {
                first = 2;
                last = 2;
            }
            if (value.length() <= first + last) {
                return "****";
            }
            StringBuilder sb = new StringBuilder();
            sb.append(value, 0, first);
            for (int i = 0; i < value.length() - first - last; i++) {
                sb.append('*');
            }
            sb.append(value.substring(value.length() - last));
            return sb.toString();
        }
    }
}
