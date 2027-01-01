package com.example.bank.ledger;

import com.example.bank.crypto.CryptoException;
import com.example.bank.crypto.KeyRingFiles;
import com.example.bank.ledger.service.SensitiveFieldService;
import com.example.bank.ledger.support.Digests;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A05 账务真实读写链路：开启敏感字段保护（运行时临时密钥目录，bank.crypto.require=true）后，
 * 客户建档在同一事务写入 SM4-GCM 密文/掩码/盲索引，customer.credential_ref 仅存不可逆伪名；
 * 重复证件复用、跨记录密文串换失败、存量客户迁移补写与数量/解密核对、重启式密钥重载、轮换新写旧读。
 * 保留 A04 鉴权（test profile 显式 enforce=false）与全部既有账务回归。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class SensitiveFieldLedgerIntegrationTest {

    @TempDir
    static Path KEY_DIR;
    private static final String PLAIN = "SIM-REF-A05-ID-110101199001011234";
    private static final String LEGACY = "SIM-REF-A05-LEGACY-6222021234567890123";

    @DynamicPropertySource
    static void cryptoProps(DynamicPropertyRegistry registry) {
        KeyRingFiles.init(KEY_DIR);
        registry.add("bank.crypto.key-dir", KEY_DIR::toString);
        registry.add("bank.crypto.owner", () -> "bank-ledger");
        registry.add("bank.crypto.require", () -> "true");
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private SensitiveFieldService service;

    private ResponseEntity<JsonNode> open(String credentialRef, String requestNo) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("customerType", "PERSONAL");
        body.put("credentialRef", credentialRef);
        body.put("requestNo", requestNo);
        return rest.postForEntity("/v1/customers", body, JsonNode.class);
    }

    @Test
    void customerOpenEncryptsSensitiveFieldMasksReconcilesLegacyAndRotatesKeys() {
        String req = "REQ-A05-C-" + UUID.randomUUID();
        ResponseEntity<JsonNode> opened = open(PLAIN, req);
        assertThat(opened.getStatusCode().value()).isEqualTo(200);
        String customerId = opened.getBody().get("customerId").asText();
        String mask = opened.getBody().get("credentialMask").asText();
        assertThat(mask).startsWith("SIM").endsWith("1234").contains("*").doesNotContain(PLAIN).isNotEqualTo(PLAIN);

        // 落库证据：sensitive_field 仅密文/IV/keyId/掩码/盲索引；customer.credential_ref 为不可逆伪名，不含明文证件引用
        assertThat(count("SELECT COUNT(*) FROM sensitive_field WHERE entity_type='CUSTOMER' AND record_id=? AND field_name='credentialRef'", customerId)).isEqualTo(1);
        SensitiveFieldService.StoredField stored = service.stored("CUSTOMER", customerId, "credentialRef");
        assertThat(stored.ciphertext()).isNotBlank().doesNotContain(PLAIN);
        assertThat(stored.iv()).isNotBlank();
        assertThat(stored.keyId()).isEqualTo("v1");
        assertThat(stored.protectionVersion()).isEqualTo("A05-FIELD-1");
        assertThat(stored.mask()).isEqualTo(mask);
        assertThat(stored.blindIndex()).hasSize(64).doesNotContain(PLAIN);
        String customerRefColumn = jdbc.queryForObject("SELECT credential_ref FROM customer WHERE customer_id = ?", String.class, customerId);
        assertThat(customerRefColumn).startsWith("PRT-").isNotEqualTo(PLAIN).doesNotContain(PLAIN);
        assertThat(service.reveal("CUSTOMER", customerId, "credentialRef")).isEqualTo(PLAIN);
        assertThat(service.findRecordIdsByPlaintext("CUSTOMER", "credentialRef", PLAIN)).contains(customerId);

        // 同证件新申请号：按伪名查找值复用同一客户，重复提交不新增档案/敏感行（幂等复用）
        ResponseEntity<JsonNode> reused = open(PLAIN, "REQ-A05-C2-" + UUID.randomUUID());
        assertThat(reused.getStatusCode().value()).isEqualTo(200);
        assertThat(reused.getBody().get("customerId").asText()).isEqualTo(customerId);
        assertThat(count("SELECT COUNT(*) FROM sensitive_field WHERE entity_type='CUSTOMER' AND record_id=? AND field_name='credentialRef'", customerId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM customer WHERE credential_ref = ?", customerRefColumn)).isEqualTo(1);

        // 字段/记录绑定：把同一密文/IV 复制到另一记录标识下，解密必须失败（AAD 绑定 recordId）
        String swappedId = "CUS-SWAPPED-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO sensitive_field (entity_type, record_id, field_name, protection_version, key_id, iv, ciphertext, mask, blind_index, created_at, updated_at) "
                        + "VALUES ('CUSTOMER',?,'credentialRef',?,?,?,?,?,?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))",
                swappedId,
                stored.protectionVersion(), stored.keyId(), stored.iv(), stored.ciphertext(), stored.mask(), stored.blindIndex());
        assertThatThrownBy(() -> service.reveal("CUSTOMER", swappedId, "credentialRef"))
                .isInstanceOf(CryptoException.class).extracting("code").isEqualTo("FIELD_BINDING_MISMATCH");

        // 存量迁移兼容：模拟升级前客户（customer.credential_ref 为原合成引用，无 sensitive_field 行）
        String legacyId = "CUS-LEGACY-" + UUID.randomUUID().toString().substring(0, 8);
        String legacyLookup = Digests.sha256Hex("PERSONAL|" + LEGACY);
        jdbc.update("INSERT INTO customer (customer_id, customer_type, credential_ref, credential_lookup, status, created_at, updated_at) VALUES (?, 'PERSONAL', ?, ?, 'ACTIVE', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", legacyId, LEGACY, legacyLookup);
        Map<String, Integer> before = service.reconcileCustomers();
        assertThat(before.get("missing")).isGreaterThanOrEqualTo(1);
        int backfilled = service.backfillLegacyCustomers();
        assertThat(backfilled).isGreaterThanOrEqualTo(1);
        Map<String, Integer> after = service.reconcileCustomers();
        assertThat(after.get("missing")).isZero();
        assertThat(after.get("mismatch")).isZero();
        assertThat(after.get("decryptedOk")).isEqualTo(after.get("customers"));
        assertThat(after.get("protectedRows")).isEqualTo(after.get("customers"));
        assertThat(service.reveal("CUSTOMER", legacyId, "credentialRef")).isEqualTo(LEGACY);
        assertThat(service.reconcile("CUSTOMER", legacyId, "credentialRef", LEGACY)).isTrue();
        // 历史客户经真实开户链路复用：旧查找值命中同一 legacyId，响应掩码、历史 customer 行未被改写
        ResponseEntity<JsonNode> legacyReused = open(LEGACY, "REQ-A05-LEGACY-" + UUID.randomUUID());
        assertThat(legacyReused.getStatusCode().value()).isEqualTo(200);
        assertThat(legacyReused.getBody().get("customerId").asText()).isEqualTo(legacyId);
        assertThat(legacyReused.getBody().get("credentialMask").asText()).startsWith("SIM").endsWith("0123").contains("*");
        assertThat(jdbc.queryForObject("SELECT credential_ref FROM customer WHERE customer_id = ?", String.class, legacyId)).isEqualTo(LEGACY);

        // 数据密钥轮换 + 重新从受保护外部密钥目录装载（模拟重启）：旧密文仍按 keyId=v1 历史读取；显式重加密新写用 v2
        KeyRingFiles.rotate(KEY_DIR, "bank-ledger", "led-sign-v2", "led-enc-v2", "data-v2");
        service.reloadRing();
        assertThat(service.reveal("CUSTOMER", customerId, "credentialRef")).isEqualTo(PLAIN);
        assertThat(service.reveal("CUSTOMER", legacyId, "credentialRef")).isEqualTo(LEGACY);
        assertThat(service.rotateStored("CUSTOMER", customerId, "credentialRef")).isEqualTo("data-v2");
        SensitiveFieldService.StoredField rotated = service.stored("CUSTOMER", customerId, "credentialRef");
        assertThat(rotated.keyId()).isEqualTo("data-v2");
        assertThat(rotated.ciphertext()).isNotEqualTo(stored.ciphertext());
        assertThat(service.reveal("CUSTOMER", customerId, "credentialRef")).isEqualTo(PLAIN);
        assertThat(service.reveal("CUSTOMER", legacyId, "credentialRef")).isEqualTo(LEGACY);
        Map<String, Integer> rotatedReport = service.reconcileCustomers();
        assertThat(rotatedReport.get("missing")).isZero();
        assertThat(rotatedReport.get("mismatch")).isZero();
        assertThat(rotatedReport.get("decryptedOk")).isEqualTo(rotatedReport.get("customers"));
        // 新开户写入直接使用轮换后的当前数据密钥版本
        String req3 = "REQ-A05-C3-" + UUID.randomUUID();
        String plain3 = "SIM-REF-A05-NEW-6222021234567890999";
        ResponseEntity<JsonNode> newAfterRotate = open(plain3, req3);
        assertThat(newAfterRotate.getStatusCode().value()).isEqualTo(200);
        String id3 = newAfterRotate.getBody().get("customerId").asText();
        assertThat(service.stored("CUSTOMER", id3, "credentialRef").keyId()).isEqualTo("data-v2");
        assertThat(service.reveal("CUSTOMER", id3, "credentialRef")).isEqualTo(plain3);
        assertThat(service.maskFor("CUSTOMER", id3, "credentialRef")).endsWith("0999");

        // P1：PRT 伪名缺失保护行 —— backfill 仅允许合法旧原值迁移，绝不把伪名当原文加密；reconcile 必须报告缺失/ok=0
        String prtRef = "PRT-" + "0".repeat(40);
        String prtId = "CUS-PRT-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO customer (customer_id, customer_type, credential_ref, credential_lookup, status, created_at, updated_at) VALUES (?, 'PERSONAL', ?, ?, 'ACTIVE', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
                prtId, prtRef, Digests.sha256Hex("PERSONAL|" + prtRef));
        int migratedBefore = service.backfillLegacyCustomers();
        assertThat(service.exists("CUSTOMER", prtId, "credentialRef")).isFalse();
        Map<String, Integer> prtReport = service.reconcileCustomers();
        assertThat(prtReport.get("missingPseudonym")).isGreaterThanOrEqualTo(1);
        assertThat(prtReport.get("missing")).isGreaterThanOrEqualTo(1);
        assertThat(prtReport.get("ok")).isZero();
        assertThat(migratedBefore).isZero();

        // 合成卡号入库：加密存储、掩码、无明文、历史读取/核对
        String pan = "6222021234567890123";
        service.protectAndStore("CUSTOMER", customerId, "pan", pan);
        SensitiveFieldService.StoredField panRow = service.stored("CUSTOMER", customerId, "pan");
        assertThat(panRow.mask()).isEqualTo("622202*********0123");
        assertThat(panRow.ciphertext()).doesNotContain(pan);
        assertThat(service.reveal("CUSTOMER", customerId, "pan")).isEqualTo(pan);
        assertThat(service.reconcile("CUSTOMER", customerId, "pan", pan)).isTrue();
    }

    private int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }
}
