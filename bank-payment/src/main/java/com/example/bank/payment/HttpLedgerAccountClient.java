package com.example.bank.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/** Read-only ledger currency/ownership check using the caller's token; never reads ledger tables directly. */
@Component
public class HttpLedgerAccountClient implements LedgerAccountClient {
    private final PayrollProperties props;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();

    public HttpLedgerAccountClient(PayrollProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    @Override
    public AccountSnapshot getAccount(String bearerToken, String accountId) {
        if (bearerToken == null || bearerToken.isBlank()) {
            throw new PaymentException(401, "UNAUTHENTICATED", "缺少用于付款账户核对的 Bearer 令牌", false);
        }
        try {
            String base = props.getLedgerBaseUrl();
            if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/v1/accounts/" + accountId + "/balance"))
                    .timeout(Duration.ofSeconds(3))
                    .header("Authorization", bearerToken)
                    .header("Accept", "application/json")
                    .GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 403) {
                throw new PaymentException(403, "PAYER_ACCOUNT_NOT_AUTHORIZED", "付款账户不在当前主体授权范围", false);
            }
            if (resp.statusCode() == 404) {
                throw new PaymentException(404, "PAYER_ACCOUNT_NOT_FOUND", "付款账户不存在", false);
            }
            if (resp.statusCode() == 401) {
                throw new PaymentException(401, "PAYER_ACCOUNT_TOKEN_REJECTED", "账务服务拒绝账户核对令牌", false);
            }
            if (resp.statusCode() != 200) {
                throw new PaymentException(503, "LEDGER_UNAVAILABLE", "账务服务暂不可用，未受理批次", true);
            }
            JsonNode json = mapper.readTree(resp.body());
            if (json == null || !json.isObject()) {
                throw new PaymentException(502, "LEDGER_RESPONSE_INVALID", "账务账户响应非法", false);
            }
            String returnedId = json.path("accountId").asText("");
            String currency = json.path("currency").asText("");
            if (!accountId.equals(returnedId) || !currency.matches("[A-Z]{3}")) {
                throw new PaymentException(502, "LEDGER_RESPONSE_INVALID", "账务账户响应与请求绑定不符", false);
            }
            return new AccountSnapshot(returnedId, currency, null);
        } catch (PaymentException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PaymentException(503, "LEDGER_UNAVAILABLE", "账务账户核对被中断，未受理批次", true);
        } catch (Exception e) {
            throw new PaymentException(503, "LEDGER_UNAVAILABLE", "账务账户核对暂不可用，未受理批次", true);
        }
    }
}
