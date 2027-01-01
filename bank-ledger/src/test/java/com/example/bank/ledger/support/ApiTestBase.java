package com.example.bank.ledger.support;

import com.fasterxml.jackson.databind.JsonNode;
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

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A02 HTTP 集成测试基类：随机端口真实 Spring 上下文 + 真实 HTTP + 隔离 MySQL 8 测试库。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
public abstract class ApiTestBase {

    protected static final String CLIENT = "a02-client";
    protected static final String TELLER = "TELLER-01";
    protected static final String BIZ_DATE = "2027-01-01";

    @Autowired
    protected TestRestTemplate restTemplate;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    protected static Map<String, Object> body(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    protected static String uid() {
        return TestFixtures.uid();
    }

    protected ResponseEntity<JsonNode> post(String path, Map<String, Object> body, String traceId) {
        return post(path, body, CLIENT, traceId);
    }

    protected ResponseEntity<JsonNode> post(String path, Map<String, Object> body, String clientId, String traceId) {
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

    /** 发送原始 JSON 文本（用于小数、错误类型、重复字段等严格绑定反例）。 */
    protected ResponseEntity<JsonNode> postRaw(String path, String rawJson, String traceId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Client-Id", CLIENT);
        if (traceId != null) {
            headers.set("X-Trace-Id", traceId);
        }
        return restTemplate.exchange(path, HttpMethod.POST, new HttpEntity<>(rawJson, headers), JsonNode.class);
    }

    protected ResponseEntity<JsonNode> get(String path) {
        return getAs(path, CLIENT);
    }

    /** 以指定调用方（X-Client-Id）发起 GET，用于查单隔离等按调用方范围的查询。 */
    protected ResponseEntity<JsonNode> getAs(String path, String clientId) {
        HttpHeaders headers = new HttpHeaders();
        if (clientId != null) {
            headers.set("X-Client-Id", clientId);
        }
        return restTemplate.exchange(path, HttpMethod.GET, new HttpEntity<Void>(headers), JsonNode.class);
    }

    /** 真实 HTTP：建档 + 零余额开户，返回 accountId。 */
    protected String newCustomerAccount(String customerType) {
        String u = uid();
        ResponseEntity<JsonNode> customer = post("/v1/customers",
                body("customerType", customerType, "credentialRef", "SIM-REF-" + u, "requestNo", "REQ-CUS-" + u),
                "trace-" + u);
        if (customer.getStatusCode().value() != 200) {
            throw new IllegalStateException("customer open failed: " + customer.getStatusCode() + " " + customer.getBody());
        }
        ResponseEntity<JsonNode> account = post("/v1/accounts",
                body("customerId", customer.getBody().get("customerId").asText(), "productCode", "DEMAND_CNY",
                        "currency", "CNY", "requestNo", "REQ-ACC-" + u),
                "trace-" + u + "-a");
        if (account.getStatusCode().value() != 200) {
            throw new IllegalStateException("account open failed: " + account.getStatusCode() + " " + account.getBody());
        }
        return account.getBody().get("accountId").asText();
    }

    /** 真实 HTTP：创建柜员钱箱（归属 TELLER）。 */
    protected JsonNode newTill() {
        String u = uid();
        ResponseEntity<JsonNode> response = post("/v1/tills",
                body("tellerId", TELLER, "currency", "CNY", "requestNo", "REQ-TILL-" + u), "trace-" + u);
        if (response.getStatusCode().value() != 200) {
            throw new IllegalStateException("till create failed: " + response.getStatusCode() + " " + response.getBody());
        }
        return response.getBody();
    }

    /** 真实 HTTP：为钱箱开立 OPEN 班次（营业日 2027-01-01）。 */
    protected JsonNode newSession(String tillId) {
        return newSession(tillId, TELLER);
    }

    protected JsonNode newSession(String tillId, String tellerId) {
        String u = uid();
        ResponseEntity<JsonNode> response = post("/v1/tills/" + tillId + "/sessions",
                body("tellerId", tellerId, "bizDate", BIZ_DATE, "requestNo", "REQ-SES-" + u), "trace-" + u);
        if (response.getStatusCode().value() != 200) {
            throw new IllegalStateException("session open failed: " + response.getStatusCode() + " " + response.getBody());
        }
        return response.getBody();
    }

    protected ResponseEntity<JsonNode> deposit(String slipNo, String accountId, long amountFen, String sessionId, String traceId) {
        return post("/v1/cash-deposits", body("slipNo", slipNo, "accountId", accountId, "amountFen", amountFen,
                "sessionId", sessionId, "authorizationRef", "AUTH-RCPT-" + uid()), traceId);
    }

    protected ResponseEntity<JsonNode> withdraw(String slipNo, String accountId, long amountFen, String sessionId, String traceId) {
        return post("/v1/cash-withdrawals", body("slipNo", slipNo, "accountId", accountId, "amountFen", amountFen,
                "sessionId", sessionId, "authorizationRef", "AUTH-WD-" + uid()), traceId);
    }

    protected ResponseEntity<JsonNode> hold(String holdNo, String accountId, long amountFen, String traceId) {
        return post("/v1/holds", body("holdNo", holdNo, "accountId", accountId, "amountFen", amountFen, "currency", "CNY",
                "reason", "manual hold test", "approvalRef", "APR-" + uid()), traceId);
    }

    protected ResponseEntity<JsonNode> restrict(String accountId, String action, String requestNo, String traceId) {
        return post("/v1/accounts/" + accountId + "/restrictions",
                body("requestNo", requestNo, "action", action, "reason", "restriction test " + action,
                        "approvalNo", "APR-" + uid()), traceId);
    }

    protected int count(String sql, Object... args) {
        Integer value = jdbcTemplate.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }

    protected long longValue(ResponseEntity<JsonNode> response, String field) {
        return response.getBody() == null ? 0L : response.getBody().get(field).asLong();
    }
}
