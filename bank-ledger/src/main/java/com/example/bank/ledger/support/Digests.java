package com.example.bank.ledger.support;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/** 规范化请求指纹与证件检索值：SHA-256 十六进制小写。 */
public final class Digests {

    private Digests() {
    }

    public static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /**
     * A03：业务号/调用方/账户标识的大小写规范化。数据库唯一键使用 utf8mb4_0900_ai_ci（大小写不敏感），
     * 幂等请求指纹对标识类字段统一转大写后再计算，使“大小写不同的同一业务号”被一致地视为同一指令：
     * 相同内容重放、不同内容冲突；存储保留首次提交原文。
     */
    public static String canonicalKey(String value) {
        return value == null ? "" : value.toUpperCase(Locale.ROOT);
    }
}
