package com.example.bank.ledger;

import com.example.bank.ledger.api.dto.AccountResponse;
import com.example.bank.ledger.api.dto.CustomerResponse;
import com.example.bank.ledger.service.AccountService;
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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A01 开户与查户的真实 HTTP 集成测试（随机端口 + 真实 Spring 上下文 + 隔离 MySQL 8 测试库）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class AccountOpeningIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CustomerService customerService;

    @Autowired
    private AccountService accountService;

    @Test
    void openCustomerIsIdempotentAndSameCredentialIsReusedAcrossRequestNos() {
        String u = TestFixtures.uid();
        String credentialRef = "SIM-REF-" + u;
        String req1 = "REQ-CUS1-" + u;
        String req2 = "REQ-CUS2-" + u;
        String trace1 = "trace-" + u;
        Map<String, Object> body = customerBody("PERSONAL", credentialRef, req1);

        ResponseEntity<JsonNode> first = postJson("/v1/customers", body, TestFixtures.CLIENT, trace1);
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        JsonNode created = first.getBody();
        assertThat(created).isNotNull();
        String customerId = created.get("customerId").asText();
        assertThat(customerId).isNotBlank();
        assertThat(created.get("customerType").asText()).isEqualTo("PERSONAL");
        assertThat(created.get("status").asText()).isEqualTo("ACTIVE");
        assertThat(created.get("replayed").asBoolean()).isFalse();
        assertThat(created.get("createdAt").asText()).isNotBlank();
        assertThat(created.has("credentialRef")).isFalse();

        // 同一业务号、同一内容重放：返回同一客户，replayed=true，不重复建档
        ResponseEntity<JsonNode> replay = postJson("/v1/customers", body, TestFixtures.CLIENT, trace1 + "-r");
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().get("customerId").asText()).isEqualTo(customerId);
        assertThat(replay.getBody().get("replayed").asBoolean()).isTrue();

        // 不同申请号、同类型同证件：复用已有客户
        ResponseEntity<JsonNode> reuse = postJson("/v1/customers", customerBody("PERSONAL", credentialRef, req2),
                TestFixtures.CLIENT, trace1 + "-2");
        assertThat(reuse.getStatusCode().value()).isEqualTo(200);
        assertThat(reuse.getBody().get("customerId").asText()).isEqualTo(customerId);
        assertThat(reuse.getBody().get("replayed").asBoolean()).isFalse();

        // 独立 SQL 校验：证件检索值 = SHA-256("PERSONAL|credentialRef")，数据库里只有一份客户档案
        Integer customers = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM customer WHERE customer_type = 'PERSONAL' AND credential_lookup = SHA2(CONCAT('PERSONAL|', ?), 256)",
                Integer.class, credentialRef);
        assertThat(customers).isEqualTo(1);

        Integer commands = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ledger_command WHERE client_id = ? AND action = 'CUSTOMER_OPEN' AND biz_no IN (?, ?) AND result_ref = ?",
                Integer.class, TestFixtures.CLIENT, req1, req2, customerId);
        assertThat(commands).isEqualTo(2);

        assertThat(auditCount("CUSTOMER", customerId, "CUSTOMER_CREATED")).isEqualTo(1);
        assertThat(auditCount("CUSTOMER", customerId, "CUSTOMER_REUSED")).isEqualTo(1);
        assertThat(auditCount("CUSTOMER", customerId, "IDEMPOTENT_REPLAY")).isEqualTo(1);
    }

    @Test
    void sameRequestNoWithDifferentPayloadIsRejectedAndAudited() {
        String u = TestFixtures.uid();
        String req = "REQ-CUS-" + u;
        String credentialA = "SIM-A-" + u;
        String credentialB = "SIM-B-" + u;
        String traceConflict = "trace-conflict-" + u;

        ResponseEntity<JsonNode> first = postJson("/v1/customers", customerBody("PERSONAL", credentialA, req),
                TestFixtures.CLIENT, "trace-" + u);
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        String customerId = first.getBody().get("customerId").asText();

        // 同一业务号换证件：409，不改写原客户，也不新建客户
        ResponseEntity<JsonNode> conflict = postJson("/v1/customers", customerBody("PERSONAL", credentialB, req),
                TestFixtures.CLIENT, traceConflict);
        assertThat(conflict.getStatusCode().value()).isEqualTo(409);
        JsonNode error = conflict.getBody();
        assertThat(error.get("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(error.get("bizNo").asText()).isEqualTo(req);
        assertThat(error.get("traceId").asText()).isEqualTo(traceConflict);
        assertThat(error.get("retryable").asBoolean()).isFalse();
        assertThat(error.get("message").asText()).isNotBlank();

        assertThat(customerCountByCredential(credentialA)).isEqualTo(1);
        assertThat(customerCountByCredential(credentialB)).isZero();
        Integer conflicts = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_log WHERE entity_type = 'LEDGER_COMMAND' AND action = 'IDEMPOTENCY_CONFLICT' AND actor = ? AND biz_no = ? AND trace_id = ?",
                Integer.class, TestFixtures.CLIENT, req, traceConflict);
        assertThat(conflicts).isEqualTo(1);

        // 原内容重放仍然返回原客户
        ResponseEntity<JsonNode> replay = postJson("/v1/customers", customerBody("PERSONAL", credentialA, req),
                TestFixtures.CLIENT, "trace-" + u + "-r");
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().get("customerId").asText()).isEqualTo(customerId);
        assertThat(replay.getBody().get("replayed").asBoolean()).isTrue();
    }

    @Test
    void invalidCustomerRequestsAreRejectedWith400() {
        String u = TestFixtures.uid();

        ResponseEntity<JsonNode> badType = postJson("/v1/customers", customerBody("ALIEN", "SIM-REF-" + u, "REQ-" + u),
                TestFixtures.CLIENT, "trace-" + u);
        assertThat(badType.getStatusCode().value()).isEqualTo(400);
        assertThat(badType.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");

        ResponseEntity<JsonNode> blankCredential = postJson("/v1/customers", customerBody("PERSONAL", " ", "REQ-" + u + "-2"),
                TestFixtures.CLIENT, "trace-" + u);
        assertThat(blankCredential.getStatusCode().value()).isEqualTo(400);
        assertThat(blankCredential.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");

        ResponseEntity<JsonNode> badRequestNo = postJson("/v1/customers", customerBody("PERSONAL", "SIM-REF-" + u, "bad no"),
                TestFixtures.CLIENT, "trace-" + u);
        assertThat(badRequestNo.getStatusCode().value()).isEqualTo(400);
        assertThat(badRequestNo.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");

        // 非模拟标识（含空白/特殊字符）被拒，避免把非合成敏感信息送进内核
        ResponseEntity<JsonNode> badCredential = postJson("/v1/customers", customerBody("PERSONAL", "SIM 123/456", "REQ-" + u + "-3"),
                TestFixtures.CLIENT, "trace-" + u);
        assertThat(badCredential.getStatusCode().value()).isEqualTo(400);

        assertThat(customerCountByCredential("SIM-REF-" + u)).isZero();
    }

    @Test
    void openAccountCreatesZeroBalanceAccountAndIsIdempotent() {
        CustomerResponse customer = TestFixtures.newCustomer(customerService, "PERSONAL");
        String u = TestFixtures.uid();
        String req = "REQ-ACC-" + u;
        Map<String, Object> body = accountBody(customer.customerId(), "DEMAND_CNY", "CNY", req);

        ResponseEntity<JsonNode> first = postJson("/v1/accounts", body, TestFixtures.CLIENT, "trace-" + u);
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        JsonNode account = first.getBody();
        String accountId = account.get("accountId").asText();
        assertThat(accountId).isNotBlank();
        // 对外只返回掩码账号：保留前 2 位与后 4 位，中间 12 位为 *（A01-R1）
        assertThat(account.get("accountNo").asText()).matches("62\\*{12}\\d{4}");
        assertThat(account.get("customerId").asText()).isEqualTo(customer.customerId());
        assertThat(account.get("ownerType").asText()).isEqualTo("CUSTOMER");
        assertThat(account.get("productCode").asText()).isEqualTo("DEMAND_CNY");
        assertThat(account.get("currency").asText()).isEqualTo("CNY");
        assertThat(account.get("subjectCode").asText()).isEqualTo("2001");
        assertThat(account.get("normalSide").asText()).isEqualTo("CREDIT");
        assertThat(account.get("bookFen").asLong()).isZero();
        assertThat(account.get("frozenFen").asLong()).isZero();
        assertThat(account.get("availableFen").asLong()).isZero();
        assertThat(account.get("status").asText()).isEqualTo("ACTIVE");
        assertThat(account.get("version").asLong()).isZero();
        assertThat(account.get("replayed").asBoolean()).isFalse();

        // 同一业务号、同一内容重放：同一账户，replayed=true
        ResponseEntity<JsonNode> replay = postJson("/v1/accounts", body, TestFixtures.CLIENT, "trace-" + u + "-r");
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().get("accountId").asText()).isEqualTo(accountId);
        assertThat(replay.getBody().get("accountNo").asText()).isEqualTo(account.get("accountNo").asText());
        assertThat(replay.getBody().get("replayed").asBoolean()).isTrue();

        // 独立 SQL 校验：只有 1 个账户、1 条开户事件、1 条开户审计
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM account WHERE customer_id = ? AND owner_type = 'CUSTOMER'", Integer.class,
                customer.customerId())).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM account_event WHERE account_id = ? AND event_type = 'OPENED' AND after_status = 'ACTIVE'",
                Integer.class, accountId)).isEqualTo(1);
        assertThat(auditCount("ACCOUNT", accountId, "ACCOUNT_OPENED")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ledger_command WHERE client_id = ? AND action = 'ACCOUNT_OPEN' AND biz_no = ? AND result_ref = ?",
                Integer.class, TestFixtures.CLIENT, req, accountId)).isEqualTo(1);

        // 查户与查余额（真实 HTTP）
        ResponseEntity<JsonNode> detail = restTemplate.getForEntity("/v1/accounts/" + accountId, JsonNode.class);
        assertThat(detail.getStatusCode().value()).isEqualTo(200);
        assertThat(detail.getBody().get("accountId").asText()).isEqualTo(accountId);
        assertThat(detail.getBody().get("bookFen").asLong()).isZero();

        ResponseEntity<JsonNode> balance = restTemplate.getForEntity("/v1/accounts/" + accountId + "/balance", JsonNode.class);
        assertThat(balance.getStatusCode().value()).isEqualTo(200);
        assertThat(balance.getBody().get("accountId").asText()).isEqualTo(accountId);
        assertThat(balance.getBody().get("currency").asText()).isEqualTo("CNY");
        assertThat(balance.getBody().get("bookFen").asLong()).isZero();
        assertThat(balance.getBody().get("frozenFen").asLong()).isZero();
        assertThat(balance.getBody().get("availableFen").asLong()).isZero();
        assertThat(balance.getBody().get("queriedAt").asText()).matches(".*(Z|[+-]\\d{2}:\\d{2})$");

        ResponseEntity<JsonNode> customerResp = restTemplate.getForEntity("/v1/customers/" + customer.customerId(), JsonNode.class);
        assertThat(customerResp.getStatusCode().value()).isEqualTo(200);
        assertThat(customerResp.getBody().get("customerId").asText()).isEqualTo(customer.customerId());
    }

    @Test
    void corporateAccountUsesCorporateSubjectAndInvalidInputsAreRejected() {
        // 企业客户 -> 2002 企业活期存款
        ResponseEntity<JsonNode> corpCustomer = postJson("/v1/customers",
                customerBody("CORPORATE", "SIM-CORP-" + TestFixtures.uid(), "REQ-CORP-" + TestFixtures.uid()),
                TestFixtures.CLIENT, TestFixtures.trace());
        assertThat(corpCustomer.getStatusCode().value()).isEqualTo(200);
        String corpCustomerId = corpCustomer.getBody().get("customerId").asText();
        AccountResponse corpAccount = TestFixtures.newAccount(accountService, corpCustomerId);
        assertThat(corpAccount.subjectCode()).isEqualTo("2002");
        assertThat(corpAccount.normalSide()).isEqualTo("CREDIT");
        assertThat(corpAccount.bookFen()).isZero();

        String u = TestFixtures.uid();
        // 客户不存在 -> 404
        ResponseEntity<JsonNode> unknownCustomer = postJson("/v1/accounts",
                accountBody("CUS-does-not-exist-" + u, "DEMAND_CNY", "CNY", "REQ-" + u),
                TestFixtures.CLIENT, "trace-" + u);
        assertThat(unknownCustomer.getStatusCode().value()).isEqualTo(404);
        assertThat(unknownCustomer.getBody().get("code").asText()).isEqualTo("CUSTOMER_NOT_FOUND");

        // 不支持的产品 / 币种 -> 400
        ResponseEntity<JsonNode> badProduct = postJson("/v1/accounts",
                accountBody(corpCustomerId, "SAVING", "CNY", "REQ-" + u + "-p"),
                TestFixtures.CLIENT, "trace-" + u);
        assertThat(badProduct.getStatusCode().value()).isEqualTo(400);
        assertThat(badProduct.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");

        ResponseEntity<JsonNode> badCurrency = postJson("/v1/accounts",
                accountBody(corpCustomerId, "DEMAND_CNY", "USD", "REQ-" + u + "-c"),
                TestFixtures.CLIENT, "trace-" + u);
        assertThat(badCurrency.getStatusCode().value()).isEqualTo(400);
        assertThat(badCurrency.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");

        // 同一申请号换客户 -> 409
        CustomerResponse other = TestFixtures.newCustomer(customerService, "PERSONAL");
        String req = "REQ-CONFLICT-" + u;
        ResponseEntity<JsonNode> first = postJson("/v1/accounts",
                accountBody(corpCustomerId, "DEMAND_CNY", "CNY", req), TestFixtures.CLIENT, "trace-" + u);
        assertThat(first.getStatusCode().value()).isEqualTo(200);
        ResponseEntity<JsonNode> conflict = postJson("/v1/accounts",
                accountBody(other.customerId(), "DEMAND_CNY", "CNY", req), TestFixtures.CLIENT, "trace-" + u + "-x");
        assertThat(conflict.getStatusCode().value()).isEqualTo(409);
        assertThat(conflict.getBody().get("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM account WHERE customer_id = ?", Integer.class,
                other.customerId())).isZero();

        // 查不存在的账户 / 余额 -> 404
        ResponseEntity<JsonNode> missingAccount = restTemplate.getForEntity("/v1/accounts/ACC-missing-" + u, JsonNode.class);
        assertThat(missingAccount.getStatusCode().value()).isEqualTo(404);
        assertThat(missingAccount.getBody().get("code").asText()).isEqualTo("ACCOUNT_NOT_FOUND");
        ResponseEntity<JsonNode> missingBalance = restTemplate.getForEntity("/v1/accounts/ACC-missing-" + u + "/balance", JsonNode.class);
        assertThat(missingBalance.getStatusCode().value()).isEqualTo(404);
        ResponseEntity<JsonNode> missingCustomer = restTemplate.getForEntity("/v1/customers/CUS-missing-" + u, JsonNode.class);
        assertThat(missingCustomer.getStatusCode().value()).isEqualTo(404);
        assertThat(missingCustomer.getBody().get("code").asText()).isEqualTo("CUSTOMER_NOT_FOUND");
    }

    @Test
    void noArbitraryPostingHttpEndpointIsExposed() {
        Map<String, Object> body = Map.of("lines", List.of(Map.of("accountId", "ACC-x", "side", "DEBIT", "amountFen", 1)));

        assertThat(postJson("/v1/journals", body, TestFixtures.CLIENT, TestFixtures.trace()).getStatusCode().value()).isEqualTo(404);
        assertThat(postJson("/v1/postings", body, TestFixtures.CLIENT, TestFixtures.trace()).getStatusCode().value()).isEqualTo(404);
        // A02：/v1/accounts/{id}/entries 只映射了 GET（流水分页查询）；POST 记账不落到任何处理器，返回 405
        assertThat(postJson("/v1/accounts/ACC-x/entries", body, TestFixtures.CLIENT, TestFixtures.trace()).getStatusCode().value()).isEqualTo(405);
        assertThat(postJson("/v1/accounts/ACC-x/postings", body, TestFixtures.CLIENT, TestFixtures.trace()).getStatusCode().value()).isEqualTo(404);
        // 账户路径只映射了 GET：PUT 不会落到任何改余额/改版本的处理方法，Spring 返回 405 Method Not Allowed
        assertThat(restTemplate.exchange("/v1/accounts/ACC-x", HttpMethod.PUT,
                new HttpEntity<>(Map.of("bookFen", 1), jsonHeaders()), JsonNode.class).getStatusCode().value()).isEqualTo(405);
    }

    @Test
    void concurrentSameAccountRequestCreatesExactlyOneAccount() throws Exception {
        CustomerResponse customer = TestFixtures.newCustomer(customerService, "PERSONAL");
        String req = "REQ-CONC-ACC-" + TestFixtures.uid();
        Map<String, Object> body = accountBody(customer.customerId(), "DEMAND_CNY", "CNY", req);
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                final int index = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    return postJson("/v1/accounts", new HashMap<>(body), TestFixtures.CLIENT,
                            "trace-" + req + "-" + index);
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            String accountId = null;
            int createdCount = 0;
            int replayCount = 0;
            for (Future<ResponseEntity<JsonNode>> future : futures) {
                ResponseEntity<JsonNode> response = future.get(30, TimeUnit.SECONDS);
                assertThat(response.getStatusCode().value()).isEqualTo(200);
                JsonNode json = response.getBody();
                assertThat(json).isNotNull();
                if (accountId == null) {
                    accountId = json.get("accountId").asText();
                }
                assertThat(json.get("accountId").asText()).isEqualTo(accountId);
                if (json.get("replayed").asBoolean()) {
                    replayCount++;
                } else {
                    createdCount++;
                }
            }
            assertThat(createdCount).isEqualTo(1);
            assertThat(replayCount).isEqualTo(threads - 1);
            assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM account WHERE customer_id = ?",
                    Integer.class, customer.customerId())).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM account_event WHERE account_id = ? AND event_type = 'OPENED'",
                    Integer.class, accountId)).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM ledger_command WHERE client_id = ? AND action = 'ACCOUNT_OPEN' AND biz_no = ?",
                    Integer.class, TestFixtures.CLIENT, req)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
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
        HttpHeaders headers = jsonHeaders();
        if (clientId != null) {
            headers.set("X-Client-Id", clientId);
        }
        if (traceId != null) {
            headers.set("X-Trace-Id", traceId);
        }
        return restTemplate.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
    }

    private HttpHeaders jsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private int customerCountByCredential(String credentialRef) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM customer WHERE credential_lookup = SHA2(CONCAT('PERSONAL|', ?), 256)",
                Integer.class, credentialRef);
        return count == null ? 0 : count;
    }

    private int auditCount(String entityType, String entityId, String action) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_log WHERE entity_type = ? AND entity_id = ? AND action = ?",
                Integer.class, entityType, entityId, action);
        return count == null ? 0 : count;
    }
}
