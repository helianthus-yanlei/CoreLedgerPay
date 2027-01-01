package com.example.bank.ledger.service;

import com.example.bank.crypto.CryptoException;
import com.example.bank.crypto.DataKeyRing;
import com.example.bank.crypto.KeyRingFiles;
import com.example.bank.crypto.SensitiveFieldCodec;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.support.Digests;
import com.example.bank.ledger.support.RequestIds;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A05 ledger 敏感字段保护服务：SM4-GCM 加密落库到 sensitive_field（无明文），读写掩码/盲索引，
 * 密钥来自仓库外受保护目录（KeyRingFiles），支持重启恢复、数据密钥轮换后的新写旧读、显式重加密与存量迁移核对。
 * 字段绑定：entityType|recordId|fieldName|keyId 通过 AAD 绑定，跨记录/跨字段串换解密失败。
 */
@Service
public class SensitiveFieldService {

    public record StoredField(String entityType, String recordId, String fieldName, String protectionVersion,
                              String keyId, String iv, String ciphertext, String mask, String blindIndex) {
    }

    private final JdbcTemplate jdbc;
    private final String keyDir;
    private final String owner;
    private final boolean required;
    private volatile DataKeyRing ring;

    public SensitiveFieldService(JdbcTemplate jdbc,
                                 @Value("${bank.crypto.key-dir:}") String keyDir,
                                 @Value("${bank.crypto.owner:bank-ledger}") String owner,
                                 @Value("${bank.crypto.require:true}") boolean required) {
        this.jdbc = jdbc;
        this.keyDir = keyDir == null ? "" : keyDir.trim();
        this.owner = owner;
        this.required = required;
    }

    public boolean cryptoEnabled() {
        return !keyDir.isEmpty();
    }

    public boolean cryptoRequired() {
        return required;
    }

    /** 重新从外部受保护密钥目录装载（模拟重启/轮换后恢复；不缓存明文）。 */
    public void reloadRing() {
        this.ring = null;
        if (!keyDir.isEmpty()) {
            this.ring = KeyRingFiles.loadData(Paths.get(keyDir), owner);
        }
    }

    private DataKeyRing ring() {
        DataKeyRing r = ring;
        if (r == null) {
            if (keyDir.isEmpty()) {
                throw new LedgerException(503, "CRYPTO_NOT_CONFIGURED", "敏感字段保护密钥未配置（需部署环境提供受保护密钥目录）", null, false);
            }
            r = KeyRingFiles.loadData(Paths.get(keyDir), owner);
            ring = r;
        }
        return r;
    }

    public String blindIndex(String entityType, String fieldName, String plaintext) {
        return SensitiveFieldCodec.blindIndex(ring(), entityType, fieldName, plaintext);
    }

    /** 加密并落库（同记录字段 upsert）；返回密文对象（含掩码/盲索引，不含明文）。 */
    public SensitiveFieldCodec.ProtectedField protectAndStore(String entityType, String recordId, String fieldName, String plaintext) {
        SensitiveFieldCodec.ProtectedField pf = SensitiveFieldCodec.protect(ring(), entityType, recordId, fieldName, plaintext);
        jdbc.update("INSERT INTO sensitive_field (entity_type, record_id, field_name, protection_version, key_id, iv, ciphertext, mask, blind_index, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3)) "
                        + "ON DUPLICATE KEY UPDATE protection_version = VALUES(protection_version), key_id = VALUES(key_id), iv = VALUES(iv), "
                        + "ciphertext = VALUES(ciphertext), mask = VALUES(mask), blind_index = VALUES(blind_index), updated_at = UTC_TIMESTAMP(3)",
                entityType, recordId, fieldName, pf.version(), pf.keyId(), pf.iv(), pf.ciphertext(), pf.mask(), pf.blindIndex());
        return pf;
    }

    private StoredField find(String entityType, String recordId, String fieldName) {
        List<StoredField> rows = jdbc.query("SELECT entity_type, record_id, field_name, protection_version, key_id, iv, ciphertext, mask, blind_index "
                        + "FROM sensitive_field WHERE entity_type = ? AND record_id = ? AND field_name = ?",
                (rs, n) -> new StoredField(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9)), entityType, recordId, fieldName);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public boolean exists(String entityType, String recordId, String fieldName) {
        return find(entityType, recordId, fieldName) != null;
    }

    public StoredField stored(String entityType, String recordId, String fieldName) {
        return find(entityType, recordId, fieldName);
    }

    public String maskFor(String entityType, String recordId, String fieldName) {
        StoredField row = find(entityType, recordId, fieldName);
        return row == null ? null : row.mask();
    }

    /** 仅内部核对/迁移校验使用；不通过公开 HTTP 接口暴露明文。 */
    public String reveal(String entityType, String recordId, String fieldName) {
        StoredField row = find(entityType, recordId, fieldName);
        if (row == null) {
            throw new LedgerException(404, "PROTECTED_FIELD_NOT_FOUND", "受保护敏感字段不存在", null, false);
        }
        return SensitiveFieldCodec.reveal(ring(), entityType, recordId, fieldName, toProtected(row));
    }

    public boolean reconcile(String entityType, String recordId, String fieldName, String expectedPlaintext) {
        StoredField row = find(entityType, recordId, fieldName);
        if (row == null) {
            return false;
        }
        return SensitiveFieldCodec.reconcile(ring(), entityType, recordId, fieldName, toProtected(row), expectedPlaintext);
    }

    private SensitiveFieldCodec.ProtectedField toProtected(StoredField row) {
        return new SensitiveFieldCodec.ProtectedField(row.protectionVersion(), row.keyId(), row.iv(), row.ciphertext(), row.mask(), row.blindIndex());
    }

    /** 等值检索：使用独立 HMAC-SM3 盲索引（不比较明文密文）。 */
    public List<String> findRecordIdsByPlaintext(String entityType, String fieldName, String plaintext) {
        String blind = blindIndex(entityType, fieldName, plaintext);
        return jdbc.queryForList("SELECT record_id FROM sensitive_field WHERE entity_type = ? AND field_name = ? AND blind_index = ? ORDER BY record_id",
                String.class, entityType, fieldName, blind);
    }

    /** 显式重加密：解密旧 keyId 密文并用当前数据密钥版本写回（用于轮换后迁移）；不返回明文。 */
    public String rotateStored(String entityType, String recordId, String fieldName) {
        String plaintext = reveal(entityType, recordId, fieldName);
        SensitiveFieldCodec.ProtectedField updated = protectAndStore(entityType, recordId, fieldName, plaintext);
        return updated.keyId();
    }

    public int countStored() {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM sensitive_field", Integer.class);
        return n == null ? 0 : n;
    }

    /**
     * 存量迁移：为尚未受保护的既有客户（升级前已建档，credential_ref 为合成引用明文）补写加密字段；
     * 不改写历史 customer 行。返回补写数量。已保护的记录不重复处理。
     */
    public int backfillLegacyCustomers() {
        if (!cryptoEnabled()) {
            return 0;
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT c.customer_id, c.credential_ref FROM customer c "
                + "LEFT JOIN sensitive_field s ON s.entity_type = 'CUSTOMER' AND s.record_id = c.customer_id AND s.field_name = 'credentialRef' "
                + "WHERE s.record_id IS NULL ORDER BY c.customer_id");
        int migrated = 0;
        for (Map<String, Object> row : rows) {
            String customerId = String.valueOf(row.get("customer_id"));
            String legacyRef = String.valueOf(row.get("credential_ref"));
            // P1：只允许合法旧原值（合成证件引用 SIM-...）迁移；PRT- 伪名缺失保护行属于不一致，禁止把伪名当原文加密，必须报告
            if (!isLegalLegacyCredential(legacyRef)) {
                continue;
            }
            protectAndStore("CUSTOMER", customerId, "credentialRef", legacyRef);
            migrated++;
        }
        return migrated;
    }

    private boolean isLegalLegacyCredential(String value) {
        if (value == null || value.startsWith("PRT-")) {
            return false;
        }
        try {
            RequestIds.requireCredentialRef(value, null);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** P1：迁移数量核对 + 严格派生值/检索值/盲索引/掩码核对（不输出明文）。PRT 伪名缺失保护行单独报告且 ok=0。 */
    public Map<String, Integer> reconcileCustomers() {
        Integer customers = jdbc.queryForObject("SELECT COUNT(*) FROM customer", Integer.class);
        Integer protectedCount = jdbc.queryForObject("SELECT COUNT(*) FROM sensitive_field s JOIN customer c ON c.customer_id = s.record_id "
                + "WHERE s.entity_type = 'CUSTOMER' AND s.field_name = 'credentialRef'", Integer.class);
        int missing = 0;
        int missingPseudonym = 0;
        int missingLegacy = 0;
        int invalidRows = 0;
        int mismatch = 0;
        int decryptedOk = 0;
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT c.customer_id, c.customer_type, c.credential_ref, c.credential_lookup, s.protection_version, s.key_id, s.iv, s.ciphertext, s.mask, s.blind_index "
                + "FROM customer c LEFT JOIN sensitive_field s ON s.entity_type = 'CUSTOMER' AND s.record_id = c.customer_id AND s.field_name = 'credentialRef'");
        for (Map<String, Object> row : rows) {
            String customerId = String.valueOf(row.get("customer_id"));
            String customerType = String.valueOf(row.get("customer_type"));
            String legacyRef = String.valueOf(row.get("credential_ref"));
            String lookup = String.valueOf(row.get("credential_lookup"));
            boolean pseudonymShaped = legacyRef.startsWith("PRT-");
            boolean legalLegacy = !pseudonymShaped && isLegalLegacyCredential(legacyRef);
            if (row.get("ciphertext") == null) {
                missing++;
                if (pseudonymShaped) {
                    missingPseudonym++;
                } else if (legalLegacy) {
                    missingLegacy++;
                } else {
                    invalidRows++;
                }
                continue;
            }
            try {
                StoredField sf = new StoredField("CUSTOMER", customerId, "credentialRef",
                        String.valueOf(row.get("protection_version")), String.valueOf(row.get("key_id")), String.valueOf(row.get("iv")),
                        String.valueOf(row.get("ciphertext")), String.valueOf(row.get("mask")), String.valueOf(row.get("blind_index")));
                String plain = SensitiveFieldCodec.reveal(ring(), "CUSTOMER", sf.recordId(), "credentialRef", toProtected(sf));
                String expectedBlind = SensitiveFieldCodec.blindIndex(ring(), "CUSTOMER", "credentialRef", plain);
                String expectedMask = SensitiveFieldCodec.Masking.mask("credentialRef", plain);
                boolean derivedOk = expectedBlind.equals(sf.blindIndex()) && expectedMask.equals(sf.mask());
                boolean refOk;
                if (pseudonymShaped) {
                    // 伪名必须严格等于由当前索引密钥与明文派生出的 PRT-+盲索引前 40 位；检索值必须等于 type|伪名 的摘要
                    String expectedPseudonym = "PRT-" + expectedBlind.substring(0, 40);
                    String expectedLookup = Digests.sha256Hex(customerType + "|" + legacyRef);
                    refOk = legacyRef.equals(expectedPseudonym) && lookup.equals(expectedLookup);
                } else if (legalLegacy) {
                    refOk = legacyRef.equals(plain) && lookup.equals(Digests.sha256Hex(customerType + "|" + legacyRef));
                } else {
                    invalidRows++;
                    mismatch++;
                    continue;
                }
                if (derivedOk && refOk) {
                    decryptedOk++;
                } else {
                    mismatch++;
                }
            } catch (RuntimeException e) {
                mismatch++;
            }
        }
        Map<String, Integer> report = new LinkedHashMap<>();
        report.put("customers", customers == null ? 0 : customers);
        report.put("protectedRows", protectedCount == null ? 0 : protectedCount);
        report.put("missing", missing);
        report.put("missingPseudonym", missingPseudonym);
        report.put("missingLegacy", missingLegacy);
        report.put("invalidRows", invalidRows);
        report.put("decryptedOk", decryptedOk);
        report.put("mismatch", mismatch);
        report.put("storedTotal", countStored());
        report.put("ok", (missing == 0 && mismatch == 0 && invalidRows == 0) ? 1 : 0);
        return report;
    }
}
