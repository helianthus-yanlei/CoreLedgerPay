package com.example.bank.ledger;

import com.example.bank.ledger.support.ApiTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** A02 并发解冻：同一冻结号两个不同申请号同时解冻，只能成功一次。 */
class HoldConcurrencyTest extends ApiTestBase {

    @Test
    void concurrentReleasesOfSameHoldAllowExactlyOneSuccess() throws Exception {
        JsonNode till = newTill();
        String sessionId = newSession(till.get("tillId").asText()).get("sessionId").asText();
        String accountId = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-FUND-" + uid(), accountId, 50000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        String holdNo = "HLD-CONC-REL-" + uid();
        assertThat(hold(holdNo, accountId, 30000L, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        assertThat(get("/v1/accounts/" + accountId + "/balance").getBody().get("frozenFen").asLong()).isEqualTo(30000L);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    return post("/v1/holds/" + holdNo + "/releases",
                            body("requestNo", "REQ-REL-CONC-" + uid(), "reason", "concurrent release", "approvalRef", "APR-" + uid()),
                            "trace-" + uid());
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            int ok = 0;
            int conflict = 0;
            for (Future<ResponseEntity<JsonNode>> future : futures) {
                ResponseEntity<JsonNode> response = future.get(30, TimeUnit.SECONDS);
                if (response.getStatusCode().value() == 200) {
                    assertThat(response.getBody().get("state").asText()).isEqualTo("RELEASED");
                    ok++;
                } else {
                    assertThat(response.getStatusCode().value()).isEqualTo(409);
                    assertThat(response.getBody().get("code").asText()).isEqualTo("HOLD_ALREADY_RELEASED");
                    conflict++;
                }
            }
            assertThat(ok).isEqualTo(1);
            assertThat(conflict).isEqualTo(1);
            ResponseEntity<JsonNode> balance = get("/v1/accounts/" + accountId + "/balance");
            assertThat(balance.getBody().get("bookFen").asLong()).isEqualTo(50000L);
            assertThat(balance.getBody().get("frozenFen").asLong()).isZero();
            assertThat(balance.getBody().get("availableFen").asLong()).isEqualTo(50000L);
            assertThat(count("SELECT COUNT(*) FROM hold_event WHERE hold_no = ?", holdNo)).isEqualTo(2);
            assertThat(count("SELECT COUNT(*) FROM hold_event WHERE hold_no = ? AND event_type = 'RELEASED'", holdNo)).isEqualTo(1);
            assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'HOLD_RELEASE' AND result_ref = ?", holdNo)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }
}
