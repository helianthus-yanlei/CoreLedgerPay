package com.example.bank.channelmock;

import com.example.bank.channelmock.ChannelDtos.Stored;
import com.example.bank.crypto.CryptoException;
import com.example.bank.crypto.KeyRingFiles;
import com.example.bank.crypto.ProtocolKeyRing;
import com.example.bank.crypto.SecureEnvelopeCodec;
import com.example.bank.crypto.SensitiveFieldCodec;
import com.example.bank.crypto.Sm3;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A05 模拟渠道报文适配：A05-ENV-1 双向签封验签/解密；校验发送方/收件人/时间窗/原子 nonce（同封包并发只受理一次）、
 * 严格载荷字段与类型（重复/未知/缺失/非整数金额拒绝）、业务归属（channelId、businessOwner 必须为 bank-payment）与
 * 单号绑定（信封 requestNo == 载荷 channelRequestNo == 查询路径）。业务幂等与请求防重放分离；签封回执与查单均带掩码，
 * 不记录/不返回明文收款引用、载荷、密文或密钥。
 */
@Service
public class ChannelAdapterService {

    private static final Logger log = LoggerFactory.getLogger(ChannelAdapterService.class);
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern PAYEE = Pattern.compile("[A-Za-z0-9-]{8,64}");
    private static final long MAX_AMOUNT = 1_000_000_000_000_000_000L;
    private static final ObjectMapper STRICT = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final ObjectMapper PLAIN = new ObjectMapper();
    private static final Set<String> PAY_KEYS = Set.of("payloadVersion", "messageType", "channelId", "businessOwner",
            "channelRequestNo", "payeeRef", "amountFen", "currency");
    private static final Set<String> QUERY_KEYS = Set.of("payloadVersion", "messageType", "channelId", "businessOwner", "channelRequestNo");

    private final String keyDir;
    private final String owner;
    private final String channelId;
    private final String allowedSender;
    private final String allowedBusiness;
    private final ChannelStateStore store;
    private final boolean replayProtectionEnabled;
    private final SecureEnvelopeCodec.InMemoryNonceStore nonces = new SecureEnvelopeCodec.InMemoryNonceStore();
    private volatile ProtocolKeyRing ring;

    public ChannelAdapterService(@Value("${bank.crypto.key-dir:}") String keyDir,
                                 @Value("${bank.crypto.owner:bank-channel-mock}") String owner,
                                 @Value("${bank.channel.channel-id:bank-channel-mock}") String channelId,
                                 @Value("${bank.channel.allowed-sender:bank-payment}") String allowedSender,
                                 @Value("${bank.channel.allowed-business:bank-payment}") String allowedBusiness,
                                 @Value("${bank.channel.replay-protection-enabled:true}") boolean replayProtectionEnabled,
                                 ChannelStateStore store) {
        this.keyDir = keyDir == null ? "" : keyDir.trim();
        this.owner = owner;
        this.channelId = channelId;
        this.allowedSender = allowedSender;
        this.allowedBusiness = allowedBusiness;
        this.replayProtectionEnabled = replayProtectionEnabled;
        this.store = store;
    }

    private ProtocolKeyRing ring() {
        ProtocolKeyRing r = ring;
        if (r == null) {
            if (keyDir.isEmpty()) {
                throw new ChannelException(503, "CRYPTO_NOT_CONFIGURED", "渠道报文密钥目录未配置", false);
            }
            try {
                r = KeyRingFiles.loadProtocol(Path.of(keyDir), owner);
            } catch (CryptoException e) {
                throw new ChannelException(503, "CRYPTO_CONFIG_ERROR", "渠道报文密钥装载失败", false);
            }
            ring = r;
        }
        return r;
    }

    private SecureEnvelopeCodec.Opened open(String envelopeJson, boolean requireNonceProtection) {
        try {
            return SecureEnvelopeCodec.open(ring(), envelopeJson, Instant.now().getEpochSecond(),
                    SecureEnvelopeCodec.MAX_SKEW_SECONDS, nonces, requireNonceProtection);
        } catch (CryptoException e) {
            int status = switch (e.getCode()) {
                case "UNKNOWN_SIGNER", "BAD_SIGNATURE", "BAD_RECEIVER" -> 401;
                case "NONCE_REPLAY" -> 409;
                default -> 400;
            };
            throw new ChannelException(status, e.getCode(), "签封校验失败: " + e.getCode(), false);
        }
    }

    private Map<?, ?> strictPayload(byte[] plaintext, Set<String> expectedKeys) {
        try {
            Object parsed = STRICT.readValue(plaintext, Object.class);
            if (!(parsed instanceof Map<?, ?> m) || m.size() != expectedKeys.size() || !m.keySet().containsAll(expectedKeys)) {
                throw new ChannelException(422, "PAYLOAD_INVALID", "报文字段集合不符合协议（缺失或未知字段）", false);
            }
            return m;
        } catch (ChannelException e) {
            throw e;
        } catch (Exception e) {
            throw new ChannelException(422, "PAYLOAD_INVALID", "报文不是合法 JSON（或含重复字段）", false);
        }
    }

    private String text(Map<?, ?> m, String key, int maxLen) {
        Object v = m.get(key);
        if (!(v instanceof String s) || s.isEmpty() || s.length() > maxLen) {
            throw new ChannelException(422, "PAYLOAD_INVALID", "报文字段类型或长度非法", false);
        }
        return s;
    }

    public String processPayment(String envelopeJson, String traceId) {
        if (!replayProtectionEnabled) {
            // 防重放存储不可用：写命令（新受理）fail-closed 拒绝；签名只读查单仍保留
            throw new ChannelException(503, "REPLAY_GUARD_UNAVAILABLE", "请求防重放存储不可用，写命令已拒绝；请恢复后使用原业务号安全重试，期间可使用签名查单", true);
        }
        SecureEnvelopeCodec.Opened opened = open(envelopeJson, true);
        if (!allowedSender.equals(opened.sender()) || !owner.equals(opened.receiver())) {
            throw new ChannelException(403, "SENDER_NOT_ALLOWED", "发送方或收件人不符合业务归属", false);
        }
        Map<?, ?> m = strictPayload(opened.plaintext(), PAY_KEYS);
        if (!"A05-PAY-1".equals(text(m, "payloadVersion", 16)) || !"PAYMENT".equals(text(m, "messageType", 16))) {
            throw new ChannelException(422, "PAYLOAD_INVALID", "报文版本或消息类型非法", false);
        }
        if (!channelId.equals(text(m, "channelId", 32)) || !allowedBusiness.equals(text(m, "businessOwner", 32))) {
            throw new ChannelException(422, "BUSINESS_OWNERSHIP_MISMATCH", "业务归属（channelId/businessOwner）不符", false);
        }
        String reqNo = text(m, "channelRequestNo", 64);
        if (!ID.matcher(reqNo).matches() || !opened.requestNo().equals(reqNo)) {
            throw new ChannelException(422, "PAYLOAD_INVALID", "载荷请求号与签封 requestNo 绑定不符", false);
        }
        String payeeRef = text(m, "payeeRef", 64);
        if (!PAYEE.matcher(payeeRef).matches()) {
            throw new ChannelException(422, "PAYLOAD_INVALID", "收款引用非法（仅接受合成引用）", false);
        }
        Object amountObj = m.get("amountFen");
        if (!(amountObj instanceof Integer || amountObj instanceof Long)) {
            throw new ChannelException(422, "PAYLOAD_INVALID", "金额必须为整数分（拒绝小数/字符串）", false);
        }
        long amountFen = ((Number) amountObj).longValue();
        if (amountFen <= 0 || amountFen > MAX_AMOUNT) {
            throw new ChannelException(422, "PAYLOAD_INVALID", "金额超出允许范围", false);
        }
        String currency = text(m, "currency", 3);
        if (!"CNY".equals(currency)) {
            throw new ChannelException(422, "PAYLOAD_INVALID", "币种不受支持", false);
        }
        String digest = Sm3.digestHex("PAY|" + reqNo + "|" + payeeRef + "|" + amountFen + "|" + currency);
        String mask = SensitiveFieldCodec.Masking.mask("pan", payeeRef);
        int before = store.size();
        Stored stored = store.process(reqNo, digest, () -> new Stored(reqNo, digest, "CHR-" + UUID.randomUUID().toString().substring(0, 16).toUpperCase(), "ACCEPTED", amountFen, currency, mask));
        boolean created = store.size() > before;
        log.info("channel payment processed traceId={} channelRequestNo={} created={} status={}", traceId, reqNo, created, stored.status());
        return sealResult(stored, opened.sender());
    }

    public String query(String pathRequestNo, String envelopeJson, String traceId) {
        if (pathRequestNo == null || !ID.matcher(pathRequestNo).matches()) {
            throw new ChannelException(400, "INVALID_REQUEST", "channelRequestNo 非法", false);
        }
        SecureEnvelopeCodec.Opened opened = open(envelopeJson, false);
        if (!allowedSender.equals(opened.sender()) || !owner.equals(opened.receiver())) {
            throw new ChannelException(403, "SENDER_NOT_ALLOWED", "发送方或收件人不符合业务归属", false);
        }
        Map<?, ?> m = strictPayload(opened.plaintext(), QUERY_KEYS);
        if (!"A05-PAY-1".equals(text(m, "payloadVersion", 16)) || !"PAYMENT_QUERY".equals(text(m, "messageType", 16))) {
            throw new ChannelException(422, "PAYLOAD_INVALID", "报文版本或消息类型非法", false);
        }
        if (!channelId.equals(text(m, "channelId", 32)) || !allowedBusiness.equals(text(m, "businessOwner", 32))) {
            throw new ChannelException(422, "BUSINESS_OWNERSHIP_MISMATCH", "业务归属不符", false);
        }
        String reqNo = text(m, "channelRequestNo", 64);
        if (!reqNo.equals(pathRequestNo) || !opened.requestNo().equals(reqNo)) {
            throw new ChannelException(422, "PAYLOAD_INVALID", "查询请求号与路径/签封绑定不符", false);
        }
        Stored stored = store.find(reqNo);
        log.info("channel payment queried traceId={} channelRequestNo={} found={}", traceId, reqNo, stored != null);
        if (stored == null) {
            Map<String, Object> notFound = new LinkedHashMap<>();
            notFound.put("payloadVersion", "A05-PAY-1");
            notFound.put("messageType", "PAYMENT_RESULT");
            notFound.put("channelId", channelId);
            notFound.put("businessOwner", owner);
            notFound.put("channelRequestNo", reqNo);
            notFound.put("status", "NOT_FOUND");
            notFound.put("channelResultNo", null);
            notFound.put("amountFen", null);
            notFound.put("currency", null);
            notFound.put("payeeRefMask", null);
            return sealPayload(notFound, opened.sender(), reqNo);
        }
        return sealResult(stored, opened.sender());
    }

    private String sealResult(Stored s, String receiver) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("payloadVersion", "A05-PAY-1");
        payload.put("messageType", "PAYMENT_RESULT");
        payload.put("channelId", channelId);
        payload.put("businessOwner", owner);
        payload.put("channelRequestNo", s.channelRequestNo());
        payload.put("status", s.status());
        payload.put("channelResultNo", s.channelResultNo());
        payload.put("amountFen", s.amountFen());
        payload.put("currency", s.currency());
        payload.put("payeeRefMask", s.payeeRefMask());
        return sealPayload(payload, receiver, s.channelRequestNo());
    }

    private String sealPayload(Map<String, Object> payload, String receiver, String requestNo) {
        ProtocolKeyRing r = ring();
        Object[] enc = r.latestTrustedEncryption(receiver);
        if (enc == null) {
            throw new ChannelException(503, "PEER_KEY_NOT_CONFIGURED", "对端加密公钥未配置", false);
        }
        try {
            byte[] plain = PLAIN.writeValueAsBytes(payload);
            return SecureEnvelopeCodec.seal(r, receiver, (String) enc[0], (byte[]) enc[1], requestNo, plain, Instant.now().getEpochSecond());
        } catch (CryptoException e) {
            throw new ChannelException(503, "SEAL_FAILED", "渠道回执签封失败", false);
        } catch (Exception e) {
            throw new ChannelException(500, "ENCODE_FAILED", "渠道回执编码失败", false);
        }
    }
}
