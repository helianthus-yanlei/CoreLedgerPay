package com.example.bank.ledger;

import com.example.bank.ledger.api.dto.CustomerResponse;
import com.example.bank.ledger.service.CustomerService;
import com.example.bank.ledger.support.TestFixtures;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A01-R1 P1 回归：
 * 1) credentialRef 只接受明确的模拟引用格式（SIM- 开头且非纯数字、非证件形态），裸数字与证件形态一律 400，
 *    不落库、不回显；
 * 2) 账号在 HTTP 开户、重放、查户中统一掩码（保留前 2 位与后 4 位），内部 accountId 不变，响应不回显完整账号。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class CustomerReferenceAndAccountMaskingTest {

    private static final String MASK_PATTERN = "62\\*{12}\\d{4}";
    private static final String RAW_ACCOUNT_PATTERN = "62\\d{16}";

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CustomerService customerService;

    @Test
    void bareNumericAndIdShapedCredentialRefsAreRejectedWithoutPersistenceOrEcho() {
        String[] rejected = {
                "111111111111111111",          // 18 个 1（Codex 复现输入）
                "110101199001011234",          // 18 位证件形态
                "12345678901234567X",          // 末位 X 的证件形态
                "123456789",                   // 裸数字
                "SIM-111111111111111111",      // SIM- 前缀但后缀为纯数字
                "SIM-110101199001011234",      // SIM- 前缀但后缀为证件形态
                "SIM-12345678",                // SIM- 前缀但后缀为纯数字
                "SIM-REF"                      // 缺少足够的随机部分（长度不足）
        };
        for (String badRef : rejected) {
            String req = "REQ-BADREF-" + TestFixtures.uid();
            String trace = "trace-badref-" + TestFixtures.uid();
            ResponseEntity<JsonNode> response = postJson("/v1/customers",
                    customerBody("PERSONAL", badRef, req), TestFixtures.CLIENT, trace);

            assertThat(response.getStatusCode().value()).as("credentialRef=[%s]", badRef).isEqualTo(400);
            JsonNode error = response.getBody();
            assertThat(error).isNotNull();
            assertThat(error.get("code").asText()).isEqualTo("INVALID_REQUEST");
            assertThat(error.get("traceId").asText()).isEqualTo(trace);
            assertThat(error.get("bizNo").asText()).isEqualTo(req);
            assertThat(error.get("retryable").asBoolean()).isFalse();
            assertThat(error.toString()).as("error body must not echo credentialRef").doesNotContain(badRef);

            // 零落库：客户、指令、审计都没有记录
            assertThat(count("SELECT COUNT(*) FROM customer WHERE credential_lookup = SHA2(CONCAT('PERSONAL|', ?), 256)", badRef)).isZero();
            assertThat(count("SELECT COUNT(*) FROM customer WHERE credential_ref = ?", badRef)).isZero();
            assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'CUSTOMER_OPEN' AND biz_no = ?", req)).isZero();
            assertThat(count("SELECT COUNT(*) FROM audit_log WHERE biz_no = ?", req)).isZero();
        }

        // 正向对照：明确的 SIM- 前缀模拟引用（非纯数字）可以建档，且响应不回显引用原文
        String goodRef = "SIM-REF-" + TestFixtures.uid();
        ResponseEntity<JsonNode> ok = postJson("/v1/customers",
                customerBody("PERSONAL", goodRef, "REQ-GOODREF-" + TestFixtures.uid()),
                TestFixtures.CLIENT, TestFixtures.trace());
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertThat(ok.getBody().get("customerId").asText()).isNotBlank();
        assertThat(ok.getBody().toString()).doesNotContain(goodRef);
    }

    @Test
    void accountNumberIsMaskedConsistentlyAcrossOpenReplayAndQuery() {
        CustomerResponse customer = TestFixtures.newCustomer(customerService, "PERSONAL");
        String req = "REQ-MASK-" + TestFixtures.uid();
        Map<String, Object> body = accountBody(customer.customerId(), "DEMAND_CNY", "CNY", req);

        // 开户
        ResponseEntity<JsonNode> open = postJson("/v1/accounts", body, TestFixtures.CLIENT, "trace-" + req);
        assertThat(open.getStatusCode().value()).isEqualTo(200);
        JsonNode created = open.getBody();
        String accountId = created.get("accountId").asText();
        String masked = created.get("accountNo").asText();
        assertThat(accountId).isNotBlank();
        assertThat(masked).matches(MASK_PATTERN);
        assertThat(masked).hasSize(18);

        // 内部保留完整合成账号，并与 accountId 关联
        String raw = jdbcTemplate.queryForObject("SELECT account_no FROM account WHERE account_id = ?", String.class, accountId);
        assertThat(raw).matches(RAW_ACCOUNT_PATTERN);
        assertThat(masked).isNotEqualTo(raw);
        assertThat(masked.substring(0, 2)).isEqualTo(raw.substring(0, 2));
        assertThat(masked.substring(masked.length() - 4)).isEqualTo(raw.substring(raw.length() - 4));
        assertThat(masked.replace("*", "")).hasSize(6);
        assertThat(open.getBody().toString()).as("open response must not contain the full account number").doesNotContain(raw);

        // 重放：同一账户、同一掩码、replayed=true，仍无完整账号
        ResponseEntity<JsonNode> replay = postJson("/v1/accounts", body, TestFixtures.CLIENT, "trace-" + req + "-r");
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().get("accountId").asText()).isEqualTo(accountId);
        assertThat(replay.getBody().get("accountNo").asText()).isEqualTo(masked);
        assertThat(replay.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(replay.getBody().toString()).doesNotContain(raw);

        // 查户：同一掩码
        ResponseEntity<JsonNode> detail = restTemplate.getForEntity("/v1/accounts/" + accountId, JsonNode.class);
        assertThat(detail.getStatusCode().value()).isEqualTo(200);
        assertThat(detail.getBody().get("accountId").asText()).isEqualTo(accountId);
        assertThat(detail.getBody().get("accountNo").asText()).isEqualTo(masked);
        assertThat(detail.getBody().toString()).doesNotContain(raw);

        // 查余额：只带 accountId，不出现完整账号
        ResponseEntity<JsonNode> balance = restTemplate.getForEntity("/v1/accounts/" + accountId + "/balance", JsonNode.class);
        assertThat(balance.getStatusCode().value()).isEqualTo(200);
        assertThat(balance.getBody().get("accountId").asText()).isEqualTo(accountId);
        assertThat(balance.getBody().has("accountNo")).isFalse();
        assertThat(balance.getBody().toString()).doesNotContain(raw);

        // 数据库仍保留完整账号（供内部对账），对外无法从响应得到完整账号
        assertThat(count("SELECT COUNT(*) FROM account WHERE account_id = ? AND account_no = ?", accountId, raw)).isEqualTo(1);
    }

    private Map<String, Object> customerBody(String type, String credentialRef, String requestNo) {
        Map<String, Object> body = new HashMap<>();
        body.put("customerType", type);
        body.put("credentialRef", credentialRef);
        body.put("requestNo", requestNo);
        return body;
    }

    private Map<String, Object> accountBody(String customerId, String productCode, String currency, String requestNo) {
        Map<String, Object> body = new HashMap<>();
        body.put("customerId", customerId);
        body.put("productCode", productCode);
        body.put("currency", currency);
        body.put("requestNo", requestNo);
        return body;
    }

    private ResponseEntity<JsonNode> postJson(String path, Map<String, Object> body, String clientId, String traceId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (clientId != null) {
            headers.set("X-Client-Id", clientId);
        }
        if (traceId != null) {
            headers.set("X-Trace-Id", traceId);
        }
        return restTemplate.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbcTemplate.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }
}
