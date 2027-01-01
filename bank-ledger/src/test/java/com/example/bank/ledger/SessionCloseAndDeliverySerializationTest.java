package com.example.bank.ledger;

import com.example.bank.ledger.support.ApiTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A02-R1 P1-03 回归：交付确认与钱箱关班按统一锁序（till → session → slip）串行。
 * 未完成交付（PENDING）必须阻断关班；UNKNOWN 已转人工并保留追溯，可关班；已关班后不得首次确认交付，
 * 但已完成交付确认的原请求号幂等重放仍必须返回原结果。
 */
class SessionCloseAndDeliverySerializationTest extends ApiTestBase {

    @Test
    void closeSessionIsBlockedByPendingDeliveryAndReplaySurvivesClose() {
        JsonNode till = newTill();
        String tillId = till.get("tillId").asText();
        String sessionId = newSession(tillId).get("sessionId").asText();
        String accountId = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-D-" + uid(), accountId, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        String slipNo = "SLIP-W-" + uid();
        assertThat(withdraw(slipNo, accountId, 40000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        // 钱箱现金 = 100000 - 40000 = 60000
        String blockedReq = "REQ-CLOSE-PENDING-" + uid();
        Map<String, Object> blockedBody = body("sessionId", sessionId, "countedFen", 60000L, "requestNo", blockedReq);
        ResponseEntity<JsonNode> blocked = post("/v1/tills/" + tillId + "/closures", blockedBody, "trace-" + uid());
        assertThat(blocked.getStatusCode().value()).isEqualTo(422);
        assertThat(blocked.getBody().get("code").asText()).isEqualTo("SESSION_HAS_PENDING_DELIVERY");
        // 无副作用：班次仍 OPEN、无盘点/差错/幂等指令
        assertThat(count("SELECT COUNT(*) FROM till_count WHERE session_id = ?", sessionId)).isZero();
        assertThat(count("SELECT COUNT(*) FROM till_discrepancy WHERE session_id = ?", sessionId)).isZero();
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'TILL_CLOSE' AND biz_no = ?", blockedReq)).isZero();
        assertThat(count("SELECT COUNT(*) FROM till_session WHERE session_id = ? AND status = 'OPEN'", sessionId)).isEqualTo(1);
        assertThat(get("/v1/tills/" + tillId).getBody().get("activeSessionId").asText()).isEqualTo(sessionId);
        assertThat(get("/v1/cash-withdrawals/" + slipNo).getBody().get("deliveryState").asText()).isEqualTo("PENDING");

        // 交付确认后可关班
        String deliveryReq = "REQ-DLV-" + uid();
        String confirmRef = "CONF-" + uid();
        Map<String, Object> deliveryBody = body("requestNo", deliveryReq, "outcome", "DELIVERED", "confirmationRef", confirmRef);
        ResponseEntity<JsonNode> delivered = post("/v1/cash-withdrawals/" + slipNo + "/delivery", deliveryBody, "trace-" + uid());
        assertThat(delivered.getStatusCode().value()).isEqualTo(200);
        assertThat(delivered.getBody().get("deliveryState").asText()).isEqualTo("DELIVERED");
        ResponseEntity<JsonNode> replayWhileOpen = post("/v1/cash-withdrawals/" + slipNo + "/delivery", deliveryBody, "trace-" + uid());
        assertThat(replayWhileOpen.getStatusCode().value()).isEqualTo(200);
        assertThat(replayWhileOpen.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(replayWhileOpen.getBody().get("deliveryState").asText()).isEqualTo("DELIVERED");

        String closeReq = "REQ-CLOSE-OK-" + uid();
        Map<String, Object> closeBody = body("sessionId", sessionId, "countedFen", 60000L, "requestNo", closeReq);
        ResponseEntity<JsonNode> closed = post("/v1/tills/" + tillId + "/closures", closeBody, "trace-" + uid());
        assertThat(closed.getStatusCode().value()).isEqualTo(200);
        assertThat(closed.getBody().get("status").asText()).isEqualTo("CLOSED");
        assertThat(closed.getBody().get("countedFen").asLong()).isEqualTo(60000L);
        assertThat(closed.getBody().get("bookFen").asLong()).isEqualTo(60000L);
        assertThat(closed.getBody().get("differenceFen").asLong()).isZero();
        assertThat(get("/v1/tills/" + tillId).getBody().get("activeSessionId").isNull()).isTrue();

        // 已关班后：原交付确认请求号幂等重放仍返回原结果（replayed=true, DELIVERED），不新增交付事件
        ResponseEntity<JsonNode> replayAfterClose = post("/v1/cash-withdrawals/" + slipNo + "/delivery", deliveryBody, "trace-" + uid());
        assertThat(replayAfterClose.getStatusCode().value()).isEqualTo(200);
        assertThat(replayAfterClose.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(replayAfterClose.getBody().get("deliveryState").asText()).isEqualTo("DELIVERED");
        assertThat(replayAfterClose.getBody().get("deliveryConfirmedRef").asText()).isEqualTo(confirmRef);
        assertThat(count("SELECT COUNT(*) FROM cash_delivery_event WHERE slip_no = ?", slipNo)).isEqualTo(1);

        // 已关班后：新的交付确认请求号被拒绝（不得再次交付），状态与事件不变
        ResponseEntity<JsonNode> newConfirm = post("/v1/cash-withdrawals/" + slipNo + "/delivery",
                body("requestNo", "REQ-DLV-NEW-" + uid(), "outcome", "DELIVERED", "confirmationRef", "CONF-" + uid()), "trace-" + uid());
        assertThat(newConfirm.getStatusCode().value()).isEqualTo(409);
        assertThat(newConfirm.getBody().get("code").asText()).isEqualTo("DELIVERY_ALREADY_CONFIRMED");
        assertThat(get("/v1/cash-withdrawals/" + slipNo).getBody().get("deliveryState").asText()).isEqualTo("DELIVERED");
        assertThat(count("SELECT COUNT(*) FROM cash_delivery_event WHERE slip_no = ?", slipNo)).isEqualTo(1);

        // 已关班后：同一班次不得再办理现金业务（回归）
        ResponseEntity<JsonNode> depositAfterClose = deposit("SLIP-AFTER-CLOSE-" + uid(), accountId, 100L, sessionId, "trace-" + uid());
        assertThat(depositAfterClose.getStatusCode().value()).isEqualTo(422);
        assertThat(depositAfterClose.getBody().get("code").asText()).isEqualTo("SESSION_CLOSED");
    }

    @Test
    void unknownDeliveryAllowsCloseWithManualQueueRetainedAndReplayStillSupported() {
        JsonNode till = newTill();
        String tillId = till.get("tillId").asText();
        String sessionId = newSession(tillId).get("sessionId").asText();
        String accountId = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-D-" + uid(), accountId, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        String slipNo = "SLIP-WU-" + uid();
        assertThat(withdraw(slipNo, accountId, 40000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        String unknownReq = "REQ-DLV-UNKNOWN-" + uid();
        Map<String, Object> unknownBody = body("requestNo", unknownReq, "outcome", "UNKNOWN", "confirmationRef", "CONF-" + uid());
        ResponseEntity<JsonNode> unknown = post("/v1/cash-withdrawals/" + slipNo + "/delivery", unknownBody, "trace-" + uid());
        assertThat(unknown.getStatusCode().value()).isEqualTo(200);
        assertThat(unknown.getBody().get("deliveryState").asText()).isEqualTo("UNKNOWN");
        String discrepancyId = unknown.getBody().get("discrepancyId").asText();

        // UNKNOWN 已移交人工并保留待处理差错：允许关班，且差错/交付事件/单据关联原样保留
        ResponseEntity<JsonNode> closed = post("/v1/tills/" + tillId + "/closures",
                body("sessionId", sessionId, "countedFen", 60000L, "requestNo", "REQ-CLOSE-UNKNOWN-" + uid()), "trace-" + uid());
        assertThat(closed.getStatusCode().value()).isEqualTo(200);
        assertThat(closed.getBody().get("status").asText()).isEqualTo("CLOSED");
        assertThat(closed.getBody().get("differenceFen").asLong()).isZero();
        assertThat(count("SELECT COUNT(*) FROM till_count WHERE session_id = ?", sessionId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM till_discrepancy WHERE discrepancy_id = ? AND kind = 'DELIVERY_UNKNOWN' AND status = 'PENDING' AND slip_no = ? AND session_id = ?", discrepancyId, slipNo, sessionId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM cash_slip WHERE slip_no = ? AND delivery_state = 'UNKNOWN' AND discrepancy_id = ?", slipNo, discrepancyId)).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM cash_delivery_event WHERE slip_no = ? AND outcome = 'UNKNOWN'", slipNo)).isEqualTo(1);

        // 已关班后：原 UNKNOWN 确认请求号幂等重放仍返回 UNKNOWN（不新增事件）
        ResponseEntity<JsonNode> replay = post("/v1/cash-withdrawals/" + slipNo + "/delivery", unknownBody, "trace-" + uid());
        assertThat(replay.getStatusCode().value()).isEqualTo(200);
        assertThat(replay.getBody().get("replayed").asBoolean()).isTrue();
        assertThat(replay.getBody().get("deliveryState").asText()).isEqualTo("UNKNOWN");
        assertThat(replay.getBody().get("discrepancyId").asText()).isEqualTo(discrepancyId);
        assertThat(count("SELECT COUNT(*) FROM cash_delivery_event WHERE slip_no = ?", slipNo)).isEqualTo(1);

        // 已关班后：新请求号尝试 DELIVERED 仍被拒（交付不明只能人工处理），事件/状态不变
        ResponseEntity<JsonNode> newDelivered = post("/v1/cash-withdrawals/" + slipNo + "/delivery",
                body("requestNo", "REQ-DLV-AFTER-CLOSE-" + uid(), "outcome", "DELIVERED", "confirmationRef", "CONF-" + uid()), "trace-" + uid());
        assertThat(newDelivered.getStatusCode().value()).isEqualTo(422);
        assertThat(newDelivered.getBody().get("code").asText()).isEqualTo("DELIVERY_UNKNOWN_MANUAL_REVIEW");
        assertThat(get("/v1/cash-withdrawals/" + slipNo).getBody().get("deliveryState").asText()).isEqualTo("UNKNOWN");
        assertThat(count("SELECT COUNT(*) FROM cash_delivery_event WHERE slip_no = ?", slipNo)).isEqualTo(1);
    }

    @Test
    void firstTimeConfirmationAfterClosedSessionIsRejectedWithoutSideEffects() {
        JsonNode till = newTill();
        String tillId = till.get("tillId").asText();
        String sessionId = newSession(tillId).get("sessionId").asText();
        String accountId = newCustomerAccount("PERSONAL");
        assertThat(deposit("SLIP-D-" + uid(), accountId, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
        String slipNo = "SLIP-W-LEGACY-" + uid();
        assertThat(withdraw(slipNo, accountId, 40000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

        // 构造异常遗留状态（等价于旧版本在 PENDING 时已错误关班）：直接用 SQL 把班次置为 CLOSED，支取仍 PENDING
        int updated = jdbcTemplate.update("UPDATE till_session SET status = 'CLOSED', closed_at = UTC_TIMESTAMP(3), "
                + "counted_fen = 60000, book_fen_at_close = 60000, difference_fen = 0 WHERE session_id = ? AND status = 'OPEN'", sessionId);
        assertThat(updated).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM till_session WHERE session_id = ? AND status = 'CLOSED'", sessionId)).isEqualTo(1);
        assertThat(get("/v1/cash-withdrawals/" + slipNo).getBody().get("deliveryState").asText()).isEqualTo("PENDING");

        // 已关班后不允许首次确认交付，且零副作用
        String newReq = "REQ-DLV-FIRST-AFTER-CLOSE-" + uid();
        ResponseEntity<JsonNode> rejected = post("/v1/cash-withdrawals/" + slipNo + "/delivery",
                body("requestNo", newReq, "outcome", "DELIVERED", "confirmationRef", "CONF-" + uid()), "trace-" + uid());
        assertThat(rejected.getStatusCode().value()).isEqualTo(422);
        assertThat(rejected.getBody().get("code").asText()).isEqualTo("SESSION_CLOSED");
        ResponseEntity<JsonNode> slipAfter = get("/v1/cash-withdrawals/" + slipNo);
        assertThat(slipAfter.getBody().get("deliveryState").asText()).isEqualTo("PENDING");
        assertThat(slipAfter.getBody().get("deliveryConfirmedRef").isNull()).isTrue();
        assertThat(count("SELECT COUNT(*) FROM cash_delivery_event WHERE slip_no = ?", slipNo)).isZero();
        assertThat(count("SELECT COUNT(*) FROM ledger_command WHERE action = 'CASH_DELIVERY_CONFIRM' AND biz_no = ?", newReq)).isZero();
        assertThat(count("SELECT COUNT(*) FROM cash_slip WHERE slip_no = ? AND delivery_state = 'PENDING' AND delivery_confirmed_ref IS NULL AND version = 0", slipNo)).isEqualTo(1);

        // 还原测试夹具（异常遗留状态仅用于验证防御性拒绝）：班次恢复为 OPEN，避免污染全库不变量检查
        int restored = jdbcTemplate.update("UPDATE till_session SET status = 'OPEN', closed_at = NULL, counted_fen = NULL, "
                + "book_fen_at_close = NULL, difference_fen = NULL WHERE session_id = ? AND status = 'CLOSED'", sessionId);
        assertThat(restored).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM till_session WHERE session_id = ? AND status = 'OPEN'", sessionId)).isEqualTo(1);
    }

    @Test
    void concurrentConfirmAndCloseSessionSerializeWithoutConfirmingAfterClose() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 4; i++) {
                JsonNode till = newTill();
                String tillId = till.get("tillId").asText();
                String sessionId = newSession(tillId).get("sessionId").asText();
                String accountId = newCustomerAccount("PERSONAL");
                assertThat(deposit("SLIP-D-" + uid(), accountId, 100000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);
                String slipNo = "SLIP-W-" + uid();
                assertThat(withdraw(slipNo, accountId, 40000L, sessionId, "trace-" + uid()).getStatusCode().value()).isEqualTo(200);

                Map<String, Object> deliveryBody = body("requestNo", "REQ-CONC-DLV-" + uid(), "outcome", "DELIVERED",
                        "confirmationRef", "CONF-" + uid());
                Map<String, Object> closeBody = body("sessionId", sessionId, "countedFen", 60000L,
                        "requestNo", "REQ-CONC-CLOSE-" + uid());
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch go = new CountDownLatch(1);
                Future<ResponseEntity<JsonNode>> confirmFuture = pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    return post("/v1/cash-withdrawals/" + slipNo + "/delivery", new HashMap<>(deliveryBody), "trace-" + uid());
                });
                Future<ResponseEntity<JsonNode>> closeFuture = pool.submit(() -> {
                    ready.countDown();
                    go.await(10, TimeUnit.SECONDS);
                    return post("/v1/tills/" + tillId + "/closures", new HashMap<>(closeBody), "trace-" + uid());
                });
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                go.countDown();
                ResponseEntity<JsonNode> confirmResp = confirmFuture.get(30, TimeUnit.SECONDS);
                ResponseEntity<JsonNode> closeResp = closeFuture.get(30, TimeUnit.SECONDS);

                // 交付确认必须成功（关班若先到会因 PENDING 被拒，不会关班后再让确认成功）
                assertThat(confirmResp.getStatusCode().value()).isEqualTo(200);
                assertThat(confirmResp.getBody().get("deliveryState").asText()).isEqualTo("DELIVERED");
                int closeStatus = closeResp.getStatusCode().value();
                assertThat(closeStatus).isIn(200, 422);
                if (closeStatus == 422) {
                    assertThat(closeResp.getBody().get("code").asText()).isEqualTo("SESSION_HAS_PENDING_DELIVERY");
                    // 关班被拒后班次仍 OPEN，可重试成功
                    assertThat(count("SELECT COUNT(*) FROM till_session WHERE session_id = ? AND status = 'OPEN'", sessionId)).isEqualTo(1);
                    assertThat(count("SELECT COUNT(*) FROM till_count WHERE session_id = ?", sessionId)).isZero();
                    ResponseEntity<JsonNode> retry = post("/v1/tills/" + tillId + "/closures",
                            body("sessionId", sessionId, "countedFen", 60000L, "requestNo", "REQ-RETRY-CLOSE-" + uid()), "trace-" + uid());
                    assertThat(retry.getStatusCode().value()).isEqualTo(200);
                    assertThat(retry.getBody().get("status").asText()).isEqualTo("CLOSED");
                } else {
                    assertThat(closeResp.getBody().get("status").asText()).isEqualTo("CLOSED");
                    assertThat(closeResp.getBody().get("differenceFen").asLong()).isZero();
                }
                // 最终不变量：班次已关闭且支取已 DELIVERED；交付事件恰好 1 条；不存在“已关班但仍 PENDING”的单据
                assertThat(count("SELECT COUNT(*) FROM till_session WHERE session_id = ? AND status = 'CLOSED'", sessionId)).isEqualTo(1);
                assertThat(get("/v1/cash-withdrawals/" + slipNo).getBody().get("deliveryState").asText()).isEqualTo("DELIVERED");
                assertThat(count("SELECT COUNT(*) FROM cash_delivery_event WHERE slip_no = ?", slipNo)).isEqualTo(1);
                assertThat(count("SELECT COUNT(*) FROM cash_slip s JOIN till_session ts ON ts.session_id = s.session_id "
                        + "WHERE s.slip_no = ? AND ts.status = 'CLOSED' AND s.delivery_state = 'PENDING'", slipNo)).isZero();
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
