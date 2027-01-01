package com.example.bank.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;

/** A06 gateway contract: payroll routes must leave the A04 ledger fallback and share a payment-only route key. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "bank.gateway.ledger-uri=http://127.0.0.1:19991",
        "bank.gateway.payment-uri=http://127.0.0.1:19992",
        "bank.gateway.iam-uri=http://127.0.0.1:19993"
})
class A06GatewayPayrollRouteTest {
    @Autowired
    RouteLocator routes;

    private Route match(String method, String path) {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(org.springframework.http.HttpMethod.valueOf(method), path).build());
        return routes.getRoutes()
                .concatMap(r -> Mono.from(r.getPredicate().apply(exchange))
                        .filter(Boolean::booleanValue).map(ok -> r))
                .next().block();
    }

    @Test
    void collectionAndQueriesResolveToPaymentNotLedger() {
        Route post = match("POST", "/v1/payroll-batches");
        assertThat(post).isNotNull();
        assertThat(post.getUri()).isEqualTo(URI.create("http://127.0.0.1:19992"));
        Route get = match("GET", "/v1/payroll-batches/PB-0123456789ABCDEF01234567/items");
        assertThat(get).isNotNull();
        assertThat(get.getUri()).isEqualTo(URI.create("http://127.0.0.1:19992"));
        Route ledger = match("GET", "/v1/accounts/ACC-1/balance");
        assertThat(ledger).isNotNull();
        assertThat(ledger.getUri()).isEqualTo(URI.create("http://127.0.0.1:19991"));
    }
}
