package com.example.bank.payment;

import com.example.bank.crypto.KeyRingFiles;
import com.example.bank.crypto.ProtocolKeyRing;
import com.example.bank.crypto.SecureEnvelopeCodec;
import com.example.bank.payment.PaymentDtos.PaymentRequest;
import com.example.bank.payment.PaymentDtos.PaymentResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A05-R3：错误回执（金额 +1 分 / 错单号）由受信任渠道密钥签发仍被 payment 严格绑定拒绝；正确回执接受。 */
class PaymentAdapterTest {

    private static final ObjectMapper M = new ObjectMapper();

    @Test
    void trustedChannelReceiptWithWrongAmountOrWrongOrderIsRejected(@TempDir Path dir) throws Exception {
        HttpServer server = null;
        try {
            KeyRingFiles.init(dir);
            AtomicLong wrongAmount = new AtomicLong(-1);
            AtomicLong wrongOrder = new AtomicLong(-1);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/internal/v1/channel/payments", exchange -> {
                byte[] reqBody = exchange.getRequestBody().readAllBytes();
                JsonNode wire = M.readTree(reqBody);
                ProtocolKeyRing pRing = KeyRingFiles.loadProtocol(dir, "bank-payment");
                ProtocolKeyRing cRing = KeyRingFiles.loadProtocol(dir, "bank-channel-mock");
                SecureEnvelopeCodec.Opened in = SecureEnvelopeCodec.open(cRing, wire.get("envelope").asText(),
                        java.time.Instant.now().getEpochSecond(), 120, new SecureEnvelopeCodec.InMemoryNonceStore());
                Map<?, ?> inPayload = M.readValue(in.plaintext(), Map.class);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("payloadVersion", "A05-PAY-1");
                out.put("messageType", "PAYMENT_RESULT");
                out.put("channelId", "bank-channel-mock");
                out.put("businessOwner", "bank-channel-mock");
                String reqNo = String.valueOf(inPayload.get("channelRequestNo"));
                out.put("channelRequestNo", wrongOrder.get() > 0 ? "WRONG-ORDER" : reqNo);
                out.put("status", "ACCEPTED");
                out.put("channelResultNo", "CHR-TEST-0001");
                long amt = ((Number) inPayload.get("amountFen")).longValue();
                out.put("amountFen", amt + (wrongAmount.get() > 0 ? 1 : 0));
                out.put("currency", "CNY");
                out.put("payeeRefMask", com.example.bank.crypto.SensitiveFieldCodec.Masking.mask("pan", String.valueOf(inPayload.get("payeeRef"))));
                Object[] enc = cRing.latestTrustedEncryption("bank-payment");
                String respEnv = SecureEnvelopeCodec.seal(cRing, "bank-payment", (String) enc[0], (byte[]) enc[1], in.requestNo(),
                        M.writeValueAsBytes(out), java.time.Instant.now().getEpochSecond());
                byte[] resp = M.writeValueAsBytes(Map.of("envelope", respEnv));
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.start();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            PaymentAdapterService service = new PaymentAdapterService(dir.toString(), "bank-payment", "bank-channel-mock",
                    "bank-channel-mock", base, "");
            PaymentRequest req = new PaymentRequest("PAY-TEST-001", "6222021234567890123", M.readTree("12345"), "CNY");
            // 可信渠道签发但金额 +1 分：必须拒绝 RECEIPT_BINDING_MISMATCH
            wrongAmount.set(1);
            PaymentException amountEx = assertThrows(PaymentException.class, () -> service.pay(req));
            assertEquals("RECEIPT_BINDING_MISMATCH", amountEx.getCode());
            assertEquals(502, amountEx.getStatus());
            wrongAmount.set(-1);
            // 可信渠道签发但错单号：必须拒绝
            wrongOrder.set(1);
            PaymentException orderEx = assertThrows(PaymentException.class, () -> service.pay(req));
            assertEquals("RECEIPT_BINDING_MISMATCH", orderEx.getCode());
            wrongOrder.set(-1);
            // 正确回执接受，响应仅掩码
            PaymentResult ok = service.pay(req);
            assertEquals("ACCEPTED", ok.status());
            assertEquals("622202*********0123", ok.payeeRefMask());
            assertEquals(12345L, ok.amountFen());
            assertTrue(ok.channelResultNo().startsWith("CHR-"));
        } finally {
            if (server != null) {
                server.stop(0);
            }
        }
    }
}
