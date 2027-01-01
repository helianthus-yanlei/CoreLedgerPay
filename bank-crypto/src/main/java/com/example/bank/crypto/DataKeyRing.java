package com.example.bank.crypto;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 敏感字段数据密钥环：SM4-GCM 存储密钥按 keyId 版本化（轮换后新写用当前版本、旧密文按 keyId 历史读取）；
 * HMAC-SM3 等值检索索引密钥与存储密钥独立。密钥仅运行时生成/由受保护外部文件装载，不出现在仓库、日志或数据库明文中。
 */
public final class DataKeyRing {

    private final Map<String, byte[]> dataKeys = new LinkedHashMap<>();
    private final byte[] indexKey;
    private String currentKeyId;

    public DataKeyRing(String initialKeyId) {
        this.indexKey = Sm3.randomBytes(32);
        rotateTo(initialKeyId);
    }

    /** 从受保护外部密钥文件恢复（重启后读取旧密文、轮换后历史读取）；校验索引密钥与每个数据密钥长度。 */
    public DataKeyRing(byte[] indexKey, Map<String, byte[]> keys, String currentKeyId) {
        if (indexKey == null || indexKey.length != 32) {
            throw new CryptoException("CONFIG_ERROR", "索引密钥长度非法");
        }
        if (keys == null || keys.isEmpty() || currentKeyId == null || !keys.containsKey(currentKeyId)) {
            throw new CryptoException("CONFIG_ERROR", "数据密钥环配置非法");
        }
        this.indexKey = indexKey.clone();
        for (Map.Entry<String, byte[]> e : keys.entrySet()) {
            if (e.getValue() == null || e.getValue().length != Sm4Gcm.KEY_BYTES) {
                throw new CryptoException("CONFIG_ERROR", "数据密钥长度非法");
            }
            this.dataKeys.put(e.getKey(), e.getValue().clone());
        }
        this.currentKeyId = currentKeyId;
    }

    public String currentKeyId() {
        return currentKeyId;
    }

    /** 轮换：新增随机 SM4 密钥并设为当前；旧 keyId 保留用于历史解密/核对。 */
    public synchronized void rotateTo(String newKeyId) {
        if (newKeyId == null || newKeyId.isBlank() || newKeyId.length() > 48) {
            throw new CryptoException("CONFIG_ERROR", "数据密钥 keyId 非法");
        }
        if (!dataKeys.containsKey(newKeyId)) {
            dataKeys.put(newKeyId, Sm3.randomBytes(Sm4Gcm.KEY_BYTES));
        }
        currentKeyId = newKeyId;
    }

    synchronized byte[] key(String keyId) {
        byte[] key = dataKeys.get(keyId);
        if (key == null) {
            throw new CryptoException("UNKNOWN_DATA_KEY", "数据密钥版本不存在");
        }
        return key;
    }

    byte[] indexKey() {
        return indexKey.clone();
    }
}
