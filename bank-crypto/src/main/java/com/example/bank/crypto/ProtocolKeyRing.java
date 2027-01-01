package com.example.bank.crypto;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 协议密钥环：每个参与方持有独立的签名密钥对与加密密钥对（按 keyId 版本化，可轮换，旧公钥保留用于验历史签名）。
 * 可信公钥通过 trustSigning/trustEncryption 显式登记（部署方从受保护密钥文件/密钥服务装载），未登记一律拒绝。
 */
public final class ProtocolKeyRing {

    private final String owner;
    private final Map<String, Sm2.KeyPair> signingKeys = new LinkedHashMap<>();
    private final Map<String, Sm2.KeyPair> encryptionKeys = new LinkedHashMap<>();
    private final Map<String, Map<String, byte[]>> trustedSigners = new LinkedHashMap<>();
    private final Map<String, Map<String, byte[]>> trustedEncryption = new LinkedHashMap<>();
    private final Map<String, String> trustedEncryptionCurrent = new LinkedHashMap<>();
    private String currentSignKeyId;
    private String currentEncKeyId;

    public ProtocolKeyRing(String owner) {
        if (owner == null || owner.isBlank()) {
            throw new CryptoException("CONFIG_ERROR", "参与方标识不能为空");
        }
        this.owner = owner;
    }

    public String owner() {
        return owner;
    }

    public ProtocolKeyRing addOwnSigning(String keyId, boolean makeCurrent) {
        requireKeyId(keyId);
        signingKeys.put(keyId, Sm2.generate());
        if (makeCurrent || currentSignKeyId == null) {
            currentSignKeyId = keyId;
        }
        return this;
    }

    /** 从外部受保护密钥文件装载现有签名密钥（不重新生成）。 */
    public ProtocolKeyRing addOwnSigningFrom(String keyId, byte[] privateKey, byte[] publicKey, boolean makeCurrent) {
        requireKeyId(keyId);
        if (privateKey == null || privateKey.length != 32 || publicKey == null || publicKey.length != 65) {
            throw new CryptoException("CONFIG_ERROR", "签名密钥长度非法");
        }
        signingKeys.put(keyId, new Sm2.KeyPair(privateKey.clone(), publicKey.clone()));
        if (makeCurrent) {
            currentSignKeyId = keyId;
        }
        return this;
    }

    /** 从外部受保护密钥文件装载现有加密密钥（不重新生成）。 */
    public ProtocolKeyRing addOwnEncryptionFrom(String keyId, byte[] privateKey, byte[] publicKey, boolean makeCurrent) {
        requireKeyId(keyId);
        if (privateKey == null || privateKey.length != 32 || publicKey == null || publicKey.length != 65) {
            throw new CryptoException("CONFIG_ERROR", "加密密钥长度非法");
        }
        encryptionKeys.put(keyId, new Sm2.KeyPair(privateKey.clone(), publicKey.clone()));
        if (makeCurrent) {
            currentEncKeyId = keyId;
        }
        return this;
    }

    public ProtocolKeyRing addOwnEncryption(String keyId, boolean makeCurrent) {
        requireKeyId(keyId);
        encryptionKeys.put(keyId, Sm2.generate());
        if (makeCurrent || currentEncKeyId == null) {
            currentEncKeyId = keyId;
        }
        return this;
    }

    public ProtocolKeyRing trustSigning(String owner, String keyId, byte[] publicKey) {
        trustedSigners.computeIfAbsent(owner, k -> new LinkedHashMap<>()).put(keyId, publicKey.clone());
        return this;
    }

    public ProtocolKeyRing trustEncryption(String owner, String keyId, byte[] publicKey) {
        trustedEncryption.computeIfAbsent(owner, k -> new LinkedHashMap<>()).put(keyId, publicKey.clone());
        return this;
    }

    public String currentSignKeyId() {
        if (currentSignKeyId == null) {
            throw new CryptoException("CONFIG_ERROR", "未配置当前签名密钥");
        }
        return currentSignKeyId;
    }

    public String currentEncKeyId() {
        if (currentEncKeyId == null) {
            throw new CryptoException("CONFIG_ERROR", "未配置当前加密密钥");
        }
        return currentEncKeyId;
    }

    public byte[] signingPrivate(String keyId) {
        Sm2.KeyPair pair = signingKeys.get(keyId);
        if (pair == null) {
            throw new CryptoException("CONFIG_ERROR", "签名密钥不存在: " + keyId);
        }
        return pair.privateKey();
    }

    public byte[] signingPublic(String keyId) {
        Sm2.KeyPair pair = signingKeys.get(keyId);
        if (pair == null) {
            throw new CryptoException("CONFIG_ERROR", "签名密钥不存在: " + keyId);
        }
        return pair.publicKey();
    }

    public byte[] encryptionPrivate(String keyId) {
        Sm2.KeyPair pair = encryptionKeys.get(keyId);
        return pair == null ? null : pair.privateKey();
    }

    public byte[] encryptionPublic(String keyId) {
        Sm2.KeyPair pair = encryptionKeys.get(keyId);
        return pair == null ? null : pair.publicKey();
    }

    public byte[] trustedSigning(String owner, String keyId) {
        Map<String, byte[]> keys = trustedSigners.get(owner);
        return keys == null ? null : keys.get(keyId);
    }

    public byte[] trustedEncryption(String owner, String keyId) {
        Map<String, byte[]> keys = trustedEncryption.get(owner);
        return keys == null ? null : keys.get(keyId);
    }

    /** 显式登记可信对端当前使用的加密密钥版本（由密钥目录的 peer/current 配置驱动，避免按 keyId 排序误选 v2 而非 v10）。 */
    public ProtocolKeyRing setTrustedEncryptionCurrent(String owner, String keyId) {
        if (keyId == null || trustedEncryption(owner, keyId) == null) {
            throw new CryptoException("CONFIG_ERROR", "可信对端当前加密密钥版本未登记");
        }
        trustedEncryptionCurrent.put(owner, keyId);
        return this;
    }

    /** 最近登记的可信加密公钥（轮换后新写入使用），返回 [keyId, publicKey]；未登记返回 null。 */
    public Object[] latestTrustedEncryption(String owner) {
        String keyId = trustedEncryptionCurrent.get(owner);
        if (keyId == null) {
            return null;
        }
        byte[] pub = trustedEncryption(owner, keyId);
        return pub == null ? null : new Object[]{keyId, pub};
    }

    private void requireKeyId(String keyId) {
        if (keyId == null || keyId.isBlank() || keyId.length() > 48) {
            throw new CryptoException("CONFIG_ERROR", "keyId 非法");
        }
    }
}
