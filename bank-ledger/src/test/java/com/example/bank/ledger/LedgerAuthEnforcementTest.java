package com.example.bank.ledger;

import com.example.bank.contracts.PrincipalClaims;
import com.example.bank.contracts.TokenCodec;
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

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A04 ledger 服务端鉴权反例（enforce=true + 仅测试用密钥；测试 profile 覆盖 enforce=false 但本类显式开启）：
 * 无令牌/伪造身份头、过期、错误受众、错误签发者、篡改签名均 401；IAM 不可用时 fail-closed 503 且无资金副作用。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "bank.auth.enforce=true",
        "bank.auth.issuer=bank-iam",
        "bank.auth.audience=bank-ledger",
        "bank.auth.jwt-secret=a04-ledger-junit-only-secret-0123456789",
        "bank.auth.internal-secret=a04-ledger-junit-internal-0123456789",
        "bank.auth.introspect-url=http://127.0.0.1:1/internal/v1/authz/introspect"
})
@ActiveProfiles("test")
class LedgerAuthEnforcementTest {

    private static final String SECRET = "a04-ledger-junit-only-secret-0123456789";

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private ResponseEntity<JsonNode> get(String path, String authorization, String traceId, String... extraHeaders) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Trace-Id", traceId);
        headers.set("X-Client-Id", "FORGED-CLIENT");
        headers.set("X-Auth-Subject", "FORGED-ADMIN");
        headers.set("X-Auth-Roles", "ADMIN,TELLER,ENTERPRISE_OPERATOR");
        headers.set("X-Auth-Tenant", "T-ENT-B");
        headers.set("X-Auth-Account-Ids", "ACC-VICTIM");
        if (authorization != null) {
            headers.set("Authorization", authorization);
        }
        for (int i = 0; i + 1 < extraHeaders.length; i += 2) {
            headers.set(extraHeaders[i], extraHeaders[i + 1]);
        }
        return restTemplate.exchange(path, HttpMethod.GET, new HttpEntity<Void>(headers), JsonNode.class);
    }

    private String token(long iat, long exp, String iss, Set<String> aud) {
        PrincipalClaims claims = new PrincipalClaims("P-ENT-A-01", "T-ENT-A", "USER", Set.of("ENTERPRISE_OPERATOR"),
                Set.of("CUST-A"), Set.of("ACC-A"), UUID.randomUUID().toString(), 0L, iat, exp, iss, aud);
        return TokenCodec.sign(claims, SECRET);
    }

    @Test
    void missingTokenAndForgedIdentityHeadersAreRejectedWithoutTrustingSelfAssertedHeaders() {
        String trace = "trace-noauth-" + UUID.randomUUID();
        ResponseEntity<JsonNode> r = get("/v1/accounts/ACC-A/balance", null, trace);
        assertThat(r.getStatusCode().value()).isEqualTo(401);
        assertThat(r.getBody().get("code").asText()).isEqualTo("UNAUTHENTICATED");
        assertThat(r.getBody().get("traceId").asText()).isEqualTo(trace);
        assertThat(r.getBody().get("retryable").asBoolean()).isFalse();
        assertThat(r.getBody().has("bizNo")).isTrue();
    }

    @Test
    void expiredWrongAudienceWrongIssuerAndTamperedTokensAreRejected() {
        long now = Instant.now().getEpochSecond();
        ResponseEntity<JsonNode> expired = get("/v1/accounts/ACC-A/balance", "Bearer " + token(now - 120, now - 1, "bank-iam", Set.of("bank-ledger")), "trace-exp-" + UUID.randomUUID());
        assertThat(expired.getStatusCode().value()).isEqualTo(401);
        assertThat(expired.getBody().get("code").asText()).isEqualTo("TOKEN_EXPIRED");

        ResponseEntity<JsonNode> wrongAud = get("/v1/accounts/ACC-A/balance", "Bearer " + token(now - 5, now + 120, "bank-iam", Set.of("bank-payment")), "trace-aud-" + UUID.randomUUID());
        assertThat(wrongAud.getStatusCode().value()).isEqualTo(401);
        assertThat(wrongAud.getBody().get("code").asText()).isEqualTo("INVALID_AUDIENCE");

        ResponseEntity<JsonNode> wrongIss = get("/v1/accounts/ACC-A/balance", "Bearer " + token(now - 5, now + 120, "evil-issuer", Set.of("bank-ledger")), "trace-iss-" + UUID.randomUUID());
        assertThat(wrongIss.getStatusCode().value()).isEqualTo(401);
        assertThat(wrongIss.getBody().get("code").asText()).isEqualTo("INVALID_ISSUER");

        String valid = token(now - 5, now + 120, "bank-iam", Set.of("bank-ledger"));
        String tampered = valid.substring(0, valid.length() - 2) + (valid.endsWith("AA") ? "BB" : "AA");
        ResponseEntity<JsonNode> bad = get("/v1/accounts/ACC-A/balance", "Bearer " + tampered, "trace-tamper-" + UUID.randomUUID());
        assertThat(bad.getStatusCode().value()).isEqualTo(401);
        assertThat(bad.getBody().get("code").asText()).isEqualTo("INVALID_TOKEN");
        assertThat(bad.getBody().toString()).doesNotContain(valid).doesNotContain(tampered);
    }

    @Test
    void validTokenButIamIntrospectionUnavailableFailsClosedWithoutAnyLedgerSideEffect() {
        long now = Instant.now().getEpochSecond();
        String valid = token(now - 5, now + 120, "bank-iam", Set.of("bank-ledger"));
        ResponseEntity<JsonNode> read = get("/v1/accounts/ACC-A/balance", "Bearer " + valid, "trace-iamdown-" + UUID.randomUUID());
        assertThat(read.getStatusCode().value()).isEqualTo(503);
        assertThat(read.getBody().get("code").asText()).isEqualTo("AUTH_UNAVAILABLE");
        assertThat(read.getBody().get("retryable").asBoolean()).isTrue();
        assertThat(read.getBody().toString()).doesNotContain(valid);

        String transferNo = "TRF-AUTH-DOWN-" + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("transferNo", transferNo);
        body.put("payerAccountId", "ACC-A");
        body.put("payeeRef", "ACC-B");
        body.put("amountFen", 1000L);
        body.put("currency", "CNY");
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Authorization", "Bearer " + valid);
        headers.set("X-Trace-Id", "trace-iamdown-tx-" + UUID.randomUUID());
        headers.set("X-Client-Id", "FORGED-TENANT");
        ResponseEntity<JsonNode> transfer = restTemplate.exchange("/v1/transfers", HttpMethod.POST, new HttpEntity<>(body, headers), JsonNode.class);
        assertThat(transfer.getStatusCode().value()).isEqualTo(503);
        assertThat(transfer.getBody().get("code").asText()).isEqualTo("AUTH_UNAVAILABLE");
        Integer commands = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ledger_command WHERE biz_no = ?", Integer.class, transferNo);
        Integer journals = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM journal WHERE biz_no = ?", Integer.class, transferNo);
        assertThat(commands).isZero();
        assertThat(journals).isZero();
    }
}
