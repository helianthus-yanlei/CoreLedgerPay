package com.example.bank.channelmock;

import com.example.bank.crypto.KeyRingFiles;
import com.example.bank.crypto.ProtocolKeyRing;
import com.example.bank.crypto.SecureEnvelopeCodec;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A05-R3：防重放存储不可用时写命令拒发（fail-closed），已签名只读查单仍可用（不产生状态）。 */
class ChannelReplayGuardTest {

    private static final ObjectMapper M = new ObjectMapper();

    @Test
    void unavailableReplayStoreRejectsNewPaymentButSignedQueryStillWorks(@TempDir Path dir) throws Exception {
        KeyRingFiles.init(dir);
        ProtocolKeyRing pay = KeyRingFiles.loadProtocol(dir, "bank-payment");
        ProtocolKeyRing chan = KeyRingFiles.loadProtocol(dir, "bank-channel-mock");
        long now = java.time.Instant.now().getEpochSecond();
        Map<String, Object> payPayload = Map.of("payloadVersion", "A05-PAY-1", "messageType", "PAYMENT",
                "channelId", "bank-channel-mock", "businessOwner", "bank-payment", "channelRequestNo", "CH-GUARD-001",
                "payeeRef", "6222021234567890123", "amountFen", 1000L, "currency", "CNY");
        String payEnv = SecureEnvelopeCodec.seal(pay, "bank-channel-mock", chan.currentEncKeyId(),
                chan.encryptionPublic(chan.currentEncKeyId()), "CH-GUARD-001", M.writeValueAsBytes(payPayload), now);
        Map<String, Object> queryPayload = Map.of("payloadVersion", "A05-PAY-1", "messageType", "PAYMENT_QUERY",
                "channelId", "bank-channel-mock", "businessOwner", "bank-payment", "channelRequestNo", "CH-GUARD-001");
        String queryEnv = SecureEnvelopeCodec.seal(pay, "bank-channel-mock", chan.currentEncKeyId(),
                chan.encryptionPublic(chan.currentEncKeyId()), "CH-GUARD-001", M.writeValueAsBytes(queryPayload), now);
        ChannelStateStore store = new ChannelStateStore("");
        ChannelAdapterService service = new ChannelAdapterService(dir.toString(), "bank-channel-mock", "bank-channel-mock",
                "bank-payment", "bank-payment", false, store);
        ChannelException ex = assertThrows(ChannelException.class, () -> service.processPayment(payEnv, "trace-1"));
        assertEquals(503, ex.getStatus());
        assertEquals("REPLAY_GUARD_UNAVAILABLE", ex.getCode());
        assertEquals(0, store.size());
        String respEnv = service.query("CH-GUARD-001", queryEnv, "trace-2");
        SecureEnvelopeCodec.Opened opened = SecureEnvelopeCodec.open(pay, respEnv, java.time.Instant.now().getEpochSecond(), 120,
                new SecureEnvelopeCodec.InMemoryNonceStore());
        Map<?, ?> result = M.readValue(opened.plaintext(), Map.class);
        assertEquals("NOT_FOUND", result.get("status"));
        assertEquals(0, store.size());
    }
}
