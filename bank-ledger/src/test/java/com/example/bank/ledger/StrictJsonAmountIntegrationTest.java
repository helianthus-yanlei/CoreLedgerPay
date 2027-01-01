package com.example.bank.ledger;

import com.example.bank.ledger.support.ApiTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A02-R1 P0-01 回归：JSON 分金额必须是严格整数（禁止小数截断、字符串/布尔/数组/对象/null 强转、
 * 超出 long 范围、超业务上限、同一字段重复）。所有反例真实 HTTP 400 且零副作用；用原业务号纠正后必须成功。
 */
class StrictJsonAmountIntegrationTest extends ApiTestBase {

    @Test
    void depositAmountFenMustBeStrictIntegerAndCorrectedRequestWithSameSlipSucceeds() {
        JsonNode till = newTill();
        String cashAccountId = till.get("cashAccountId").asText();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountId = newCustomerAccount("PERSONAL");
        String slipNo = "SLIP-STRICT-D-" + uid();

        for (String bad : List.of("10.9", "10.0", "1e2", "\"10\"", "true", "null", "[10]", "{\"v\":10}",
                "9223372036854775808", "99999999999999999999999999", "1000000000000000001", "-1")) {
            ResponseEntity<JsonNode> response = postRaw("/v1/cash-deposits",
                    cashJson(slipNo, accountId, sessionId, bad), "trace-" + uid());
            assertThat(response.getStatusCode().value()).as("amountFen=%s must be rejected", bad).isEqualTo(400);
            assertThat(response.getBody().get("code").asText()).isIn("INVALID_REQUEST", "AMOUNT_OUT_OF_RANGE");
            assertDepositNoSideEffects(slipNo, accountId, cashAccountId);
        }

        // 同一字段重复（两个整数）属于歧义输入，必须拒绝
        String duplicate = "{\"slipNo\":\"" + slipNo + "\",\"accountId\":\"" + accountId
                + "\",\"amountFen\":10,\"amountFen\":11,\"sessionId\":\"" + sessionId
                + "\",\"authorizationRef\":\"AUTH-R-" + slipNo + "\"}";
        ResponseEntity<JsonNode> duplicateResp = postRaw("/v1/cash-deposits", duplicate, "trace-" + uid());
        assertThat(duplicateResp.getStatusCode().value()).isEqualTo(400);
        assertThat(duplicateResp.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");
        assertDepositNoSideEffects(slipNo, accountId, cashAccountId);

        // 原业务号纠正为 10.9 -> 10？不：纠正为严格整数 100 分后必须成功，证明此前无副作用、无幂等残留
        ResponseEntity<JsonNode> corrected = postRaw("/v1/cash-deposits",
                cashJson(slipNo, accountId, sessionId, "100"), "trace-" + uid());
        assertThat(corrected.getStatusCode().value()).isEqualTo(200);
        assertThat(corrected.getBody().get("slipNo").asText()).isEqualTo(slipNo);
        assertThat(corrected.getBody().get("amountFen").asLong()).isEqualTo(100L);
        assertThat(corrected.getBody().get("replayed").asBoolean()).isFalse();
        assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(100L);
        assertThat(get("/v1/accounts/" + cashAccountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(100L);
    }

    @Test
    void withdrawalRejectsFractionalAndMalformedAmountsWithoutSideEffects() {
        JsonNode till = newTill();
        String cashAccountId = till.get("cashAccountId").asText();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountId = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-FUND-" + uid(), accountId, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        String slipNo = "SLIP-STRICT-W-" + uid();

        for (String bad : List.of("10.9", "10.0", "1e1", "\"10\"", "true", "null", "[10]", "{\"v\":10}",
                "9223372036854775808", "1000000000000000001", "-1")) {
            ResponseEntity<JsonNode> response = postRaw("/v1/cash-withdrawals",
                    cashJson(slipNo, accountId, sessionId, bad), "trace-" + uid());
            assertThat(response.getStatusCode().value()).as("amountFen=%s must be rejected", bad).isEqualTo(400);
            assertThat(response.getBody().get("code").asText()).isIn("INVALID_REQUEST", "AMOUNT_OUT_OF_RANGE");
            assertWithdrawNoSideEffects(slipNo, accountId, cashAccountId);
        }
        String duplicate = "{\"slipNo\":\"" + slipNo + "\",\"accountId\":\"" + accountId
                + "\",\"amountFen\":10,\"amountFen\":11,\"sessionId\":\"" + sessionId
                + "\",\"authorizationRef\":\"AUTH-W-" + slipNo + "\"}";
        ResponseEntity<JsonNode> duplicateResp = postRaw("/v1/cash-withdrawals", duplicate, "trace-" + uid());
        assertThat(duplicateResp.getStatusCode().value()).isEqualTo(400);
        assertThat(duplicateResp.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");
        assertWithdrawNoSideEffects(slipNo, accountId, cashAccountId);

        ResponseEntity<JsonNode> corrected = postRaw("/v1/cash-withdrawals",
                cashJson(slipNo, accountId, sessionId, "100"), "trace-" + uid());
        assertThat(corrected.getStatusCode().value()).isEqualTo(200);
        assertThat(corrected.getBody().get("amountFen").asLong()).isEqualTo(100L);
        assertThat(corrected.getBody().get("deliveryState").asText()).isEqualTo("PENDING");
        assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(99900L);
        assertThat(get("/v1/accounts/" + cashAccountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(99900L);
    }

    @Test
    void holdRejectsFractionalAmountsWithoutSideEffects() {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountId = newCustomerAccount("CORPORATE");
        assertThat(deposit("SLIP-FUND-" + uid(), accountId, 10000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        String holdNo = "HLD-STRICT-" + uid();

        for (String bad : List.of("2.9", "2.0", "1e1", "\"2\"", "true", "null", "[2]", "9223372036854775808",
                "1000000000000000001", "-1")) {
            String raw = "{\"holdNo\":\"" + holdNo + "\",\"accountId\":\"" + accountId + "\",\"amountFen\":" + bad
                    + ",\"currency\":\"CNY\",\"reason\":\"strict hold test\",\"approvalRef\":\"APR-" + uid() + "\"}";
            ResponseEntity<JsonNode> response = postRaw("/v1/holds", raw, "trace-" + uid());
            assertThat(response.getStatusCode().value()).as("amountFen=%s must be rejected", bad).isEqualTo(400);
            assertThat(response.getBody().get("code").asText()).isIn("INVALID_REQUEST", "AMOUNT_OUT_OF_RANGE");
            assertHoldNoSideEffects(holdNo, accountId);
        }
        String duplicate = "{\"holdNo\":\"" + holdNo + "\",\"accountId\":\"" + accountId
                + "\",\"amountFen\":20,\"amountFen\":21,\"currency\":\"CNY\",\"reason\":\"strict hold test\",\"approvalRef\":\"APR-"
                + uid() + "\"}";
        ResponseEntity<JsonNode> duplicateResp = postRaw("/v1/holds", duplicate, "trace-" + uid());
        assertThat(duplicateResp.getStatusCode().value()).isEqualTo(400);
        assertThat(duplicateResp.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");
        assertHoldNoSideEffects(holdNo, accountId);

        String corrected = "{\"holdNo\":\"" + holdNo + "\",\"accountId\":\"" + accountId
                + "\",\"amountFen\":200,\"currency\":\"CNY\",\"reason\":\"strict hold test\",\"approvalRef\":\"APR-"
                + uid() + "\"}";
        ResponseEntity<JsonNode> ok = postRaw("/v1/holds", corrected, "trace-" + uid());
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertThat(ok.getBody().get("amountFen").asLong()).isEqualTo(200L);
        assertThat(ok.getBody().get("state").asText()).isEqualTo("ACTIVE");
        JsonNode balance = get("/v1/accounts/" + accountId + "/balance").getBody();
        assertThat(balance.get("bookFen").asLong()).isEqualTo(10000L);
        assertThat(balance.get("frozenFen").asLong()).isEqualTo(200L);
        assertThat(balance.get("availableFen").asLong()).isEqualTo(9800L);
    }

    @Test
    void closeSessionRejectsFractionalCountedFenAndKeepsSessionOpen() {
        JsonNode till = newTill();
        String tillId = till.get("tillId").asText();
        String sessionId = newSession(tillId).get("sessionId").asText();
        String accountId = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-FUND-" + uid(), accountId, 10000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        String requestNo = "REQ-STRICT-CLOSE-" + uid();

        for (String bad : List.of("100.9", "100.0", "1e2", "\"100\"", "true", "null", "[100]",
                "9223372036854775808", "1000000000000000001", "-1")) {
            String raw = "{\"sessionId\":\"" + sessionId + "\",\"countedFen\":" + bad + ",\"requestNo\":\"" + requestNo + "\"}";
            ResponseEntity<JsonNode> response = postRaw("/v1/tills/" + tillId + "/closures", raw, "trace-" + uid());
            assertThat(response.getStatusCode().value()).as("countedFen=%s must be rejected", bad).isEqualTo(400);
            assertThat(response.getBody().get("code").asText()).isIn("INVALID_REQUEST", "AMOUNT_OUT_OF_RANGE");
            assertCloseNoSideEffects(tillId, sessionId, requestNo);
        }
        String duplicate = "{\"sessionId\":\"" + sessionId + "\",\"countedFen\":100,\"countedFen\":101,\"requestNo\":\"" + requestNo + "\"}";
        ResponseEntity<JsonNode> duplicateResp = postRaw("/v1/tills/" + tillId + "/closures", duplicate, "trace-" + uid());
        assertThat(duplicateResp.getStatusCode().value()).isEqualTo(400);
        assertThat(duplicateResp.getBody().get("code").asText()).isEqualTo("INVALID_REQUEST");
        assertCloseNoSideEffects(tillId, sessionId, requestNo);

        String corrected = "{\"sessionId\":\"" + sessionId + "\",\"countedFen\":10000,\"requestNo\":\"" + requestNo + "\"}";
        ResponseEntity<JsonNode> ok = postRaw("/v1/tills/" + tillId + "/closures", corrected, "trace-" + uid());
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertThat(ok.getBody().get("status").asText()).isEqualTo("CLOSED");
        assertThat(ok.getBody().get("countedFen").asLong()).isEqualTo(10000L);
        assertThat(ok.getBody().get("bookFen").asLong()).isEqualTo(10000L);
        assertThat(ok.getBody().get("differenceFen").asLong()).isZero();
        assertThat(ok.getBody().get("discrepancyId").isNull()).isTrue();
    }

    private String cashJson(String slipNo, String accountId, String sessionId, String amountExpr) {
        return "{\"slipNo\":\"" + slipNo + "\",\"accountId\":\"" + accountId + "\",\"amountFen\":" + amountExpr
                + ",\"sessionId\":\"" + sessionId + "\",\"authorizationRef\":\"AUTH-REF-" + slipNo + "\"}";
    }

    private void assertDepositNoSideEffects(String slipNo, String accountId, String cashAccountId) {
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'CASH_DEPOSIT' AND biz_no = ?", slipNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM cash_slip WHERE slip_no = ?", slipNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", slipNo)).isZero();
        assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("bookFen").asLong()).isZero();
        assertThat(get("/v1/accounts/" + cashAccountId + "/balance").getBody().get("bookFen").asLong()).isZero();
    }

    private void assertWithdrawNoSideEffects(String slipNo, String accountId, String cashAccountId) {
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'CASH_WITHDRAWAL' AND biz_no = ?", slipNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM cash_slip WHERE slip_no = ?", slipNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM journal WHERE biz_no = ?", slipNo)).isZero();
        assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(100000L);
        assertThat(get("/v1/accounts/" + cashAccountId + "/balance").getBody().get("bookFen").asLong()).isEqualTo(100000L);
    }

    private void assertHoldNoSideEffects(String holdNo, String accountId) {
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'HOLD_CREATE' AND biz_no = ?", holdNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM fund_hold WHERE hold_no = ?", holdNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM hold_event WHERE hold_no = ?", holdNo)).isZero();
        JsonNode balance = get("/v1/accounts/" + accountId + "/balance").getBody();
        assertThat(balance.get("frozenFen").asLong()).isZero();
        assertThat(balance.get("bookFen").asLong()).isEqualTo(10000L);
    }

    private void assertCloseNoSideEffects(String tillId, String sessionId, String requestNo) {
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TILL_CLOSE' AND biz_no = ?", requestNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM till_count WHERE session_id = ?", sessionId)).isZero();
        assertThat(count("SELECT COUNT(*) FROM till_discrepancy WHERE session_id = ?", sessionId)).isZero();
        assertThat(count("SELECT COUNT(*) FROM till_session WHERE session_id = ? AND status = 'OPEN'", sessionId)).isEqualTo(1);
        assertThat(get("/v1/tills/" + tillId).getBody().get("activeSessionId").asText()).isEqualTo(sessionId);
    }
}
