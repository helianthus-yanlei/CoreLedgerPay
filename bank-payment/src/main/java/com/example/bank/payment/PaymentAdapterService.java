package com.example.bank.payment;

import com.example.bank.crypto.CryptoException;
import com.example.bank.crypto.KeyRingFiles;
import com.example.bank.crypto.ProtocolKeyRing;
import com.example.bank.crypto.SecureEnvelopeCodec;
import com.example.bank.crypto.Sm3;
import com.example.bank.crypto.SensitiveFieldCodec;
import com.example.bank.payment.PaymentDtos.PaymentRequest;
import com.example.bank.payment.PaymentDtos.PaymentResult;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A05 payment 报文适配：本地模拟支付发起/按原号查单。请求与应答均为 A05-ENV-1 双向签封（SM3withSM2 签名、独立 SM2 封装
 * SM4 会话密钥、SM4-GCM 加密），HTTPS 使用受信任渠道证书（BANK_CHANNEL_CA_FILE）校验服务端身份；严格校验回执绑定
 * （发送方、收件人、信封 requestNo、载荷 channelRequestNo、金额一分不差、币种、收款掩码派生值），不匹配一律拒绝；
 * 超时/IO 错误返回 503 CHANNEL_UNAVAILABLE（结果未知，提示按原 channelRequestNo 查单，不换号）。
 * 响应只返回掩码，不返回明文 payeeRef/明文载荷/密文/密钥；日志只记录 channelRequestNo 与结果状态。
 */
@Service
public class PaymentAdapterService {

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern PAYEE = Pattern.compile("[A-Za-z0-9-]{8,64}");
    private static final long MAX_AMOUNT = 1_000_000_000_000_000_000L;
    private static final ObjectMapper STRICT = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final ObjectMapper PLAIN = new ObjectMapper();
    private static final Set<String> PAY_RESULT_KEYS = Set.of("payloadVersion", "messageType", "channelId", "businessOwner",
            "channelRequestNo", "status", "channelResultNo", "amountFen", "currency", "payeeRefMask");

    private final String keyDir;
    private final String owner;
    private final String channelOwner;
    private final String channelId;
    private final String channelBaseUrl;
    private final HttpClient http;
    private final SecureEnvelopeCodec.InMemoryNonceStore responseNonces = new SecureEnvelopeCodec.InMemoryNonceStore();
    private volatile ProtocolKeyRing ring;

    public PaymentAdapterService(@Value("${bank.crypto.key-dir:}") String keyDir,
                                 @Value("${bank.crypto.owner:bank-payment}") String owner,
                                 @Value("${bank.payment.channel-owner:bank-channel-mock}") String channelOwner,
                                 @Value("${bank.payment.channel-id:bank-channel-mock}") String channelId,
                                 @Value("${bank.payment.channel-base-url:https://127.0.0.1:18084}") String channelBaseUrl,
                                 @Value("${bank.payment.channel-ca-file:}") String caFile) {
        this.keyDir = keyDir == null ? "" : keyDir.trim();
        this.owner = owner;
        this.channelOwner = channelOwner;
        this.channelId = channelId;
        this.channelBaseUrl = channelBaseUrl;
        HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2));
        try {
            if (caFile != null && !caFile.isBlank()) {
                CertificateFactory cf = CertificateFactory.getInstance("X.509");
                Certificate cert;
                try (InputStream in = Files.newInputStream(Path.of(caFile.trim()))) {
                    cert = cf.generateCertificate(in);
                }
                KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
                ks.load(null, null);
                ks.setCertificateEntry("channel", cert);
                TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                tmf.init(ks);
                SSLContext ssl = SSLContext.getInstance("TLS");
                ssl.init(null, tmf.getTrustManagers(), new SecureRandom());
                builder.sslContext(ssl);
            }
        } catch (Exception e) {
            throw new PaymentException(503, "CHANNEL_TLS_CONFIG_ERROR", "渠道证书信任配置非法", false);
        }
        this.http = builder.build();
    }

    private ProtocolKeyRing ring() {
        ProtocolKeyRing r = ring;
        if (r == null) {
            if (keyDir.isEmpty()) {
                throw new PaymentException(503, "CRYPTO_NOT_CONFIGURED", "支付报文密钥目录未配置", false);
            }
            try {
                r = KeyRingFiles.loadProtocol(Path.of(keyDir), owner);
            } catch (CryptoException e) {
                throw new PaymentException(503, "CRYPTO_CONFIG_ERROR", "支付报文密钥装载失败", false);
            }
            ring = r;
        }
        return r;
    }

    public PaymentResult pay(PaymentRequest req) {
        validate(req);
        long amountFen = req.amountFen().longValue();
        long now = Instant.now().getEpochSecond();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("payloadVersion", "A05-PAY-1");
        payload.put("messageType", "PAYMENT");
        payload.put("channelId", channelId);
        payload.put("businessOwner", owner);
        payload.put("channelRequestNo", req.channelRequestNo());
        payload.put("payeeRef", req.payeeRef());
        payload.put("amountFen", amountFen);
        payload.put("currency", req.currency());
        String envelope = seal(payload, req.channelRequestNo(), now);
        HttpResponse<String> resp = send("/internal/v1/channel/payments", envelope);
        return parseResult(resp, req.channelRequestNo(), req.payeeRef(), amountFen, req.currency(), false);
    }

    public PaymentResult query(String channelRequestNo) {
        if (channelRequestNo == null || !ID.matcher(channelRequestNo).matches()) {
            throw new PaymentException(400, "INVALID_REQUEST", "channelRequestNo 非法", false);
        }
        long now = Instant.now().getEpochSecond();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("payloadVersion", "A05-PAY-1");
        payload.put("messageType", "PAYMENT_QUERY");
        payload.put("channelId", channelId);
        payload.put("businessOwner", owner);
        payload.put("channelRequestNo", channelRequestNo);
        String envelope = seal(payload, channelRequestNo, now);
        HttpResponse<String> resp = send("/internal/v1/channel/payments/" + channelRequestNo + "/query", envelope);
        return parseResult(resp, channelRequestNo, null, null, null, true);
    }

    private void validate(PaymentRequest req) {
        if (req == null || req.channelRequestNo() == null || !ID.matcher(req.channelRequestNo()).matches()) {
            throw new PaymentException(400, "INVALID_REQUEST", "channelRequestNo 非法", false);
        }
        if (req.payeeRef() == null || !PAYEE.matcher(req.payeeRef()).matches()) {
            throw new PaymentException(400, "INVALID_REQUEST", "payeeRef 非法（仅接受合成引用）", false);
        }
        // P0：分金额只接受 JSON 整数字面量；拒绝 10.9/10.0 等小数、字符串/布尔/null/对象/数组、重复字段（由 Jackson 严格解析拒绝）、
        // 超出 long 或业务范围。禁止先截断/强转再校验，全部在产生任何渠道报文与状态之前拒绝。
        JsonNode amount = req.amountFen();
        if (amount == null || !amount.isIntegralNumber()) {
            throw new PaymentException(400, "INVALID_REQUEST", "amountFen 必须为 JSON 整数（单位分），拒绝小数、字符串或其他类型", false);
        }
        if (!amount.canConvertToLong()) {
            throw new PaymentException(400, "AMOUNT_OUT_OF_RANGE", "amountFen 超出可表示范围", false);
        }
        long v = amount.longValue();
        if (v <= 0 || v > MAX_AMOUNT) {
            throw new PaymentException(400, "AMOUNT_OUT_OF_RANGE", "amountFen 必须大于 0 且不超过业务上限", false);
        }
        if (!"CNY".equals(req.currency())) {
            throw new PaymentException(400, "INVALID_REQUEST", "currency 仅支持 CNY", false);
        }
    }

    private String seal(Map<String, Object> payload, String requestNo, long now) {
        ProtocolKeyRing r = ring();
        Object[] enc = r.latestTrustedEncryption(channelOwner);
        if (enc == null) {
            throw new PaymentException(503, "CHANNEL_KEY_NOT_CONFIGURED", "渠道可信加密公钥未配置", false);
        }
        try {
            byte[] plain = PLAIN.writeValueAsBytes(payload);
            return SecureEnvelopeCodec.seal(r, channelOwner, (String) enc[0], (byte[]) enc[1], requestNo, plain, now);
        } catch (CryptoException e) {
            throw new PaymentException(503, "SEAL_FAILED", "签封失败", false);
        } catch (Exception e) {
            throw new PaymentException(500, "PAYLOAD_ENCODE_FAILED", "报文编码失败", false);
        }
    }

    private HttpResponse<String> send(String path, String envelope) {
        try {
            String body = PLAIN.writeValueAsString(Map.of("envelope", envelope));
            HttpRequest req = HttpRequest.newBuilder(URI.create(channelBaseUrl + path)).timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
            return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (Exception e) {
            // 网络异常/超时：结果未知，不换号；按原 channelRequestNo 查单
            throw new PaymentException(503, "CHANNEL_UNAVAILABLE", "渠道暂不可用或结果未知；请使用原 channelRequestNo 查单，切勿换号重发", true);
        }
    }

    private PaymentResult parseResult(HttpResponse<String> resp, String expectedNo, String expectedPayeeRef,
                                      Long expectedAmount, String expectedCurrency, boolean query) {
        if (resp.statusCode() != 200) {
            throw new PaymentException(502, "CHANNEL_REJECTED", "渠道拒绝了请求（HTTP " + resp.statusCode() + "）", false);
        }
        try {
            JsonNode wire = STRICT.readTree(resp.body());
            if (wire == null || !wire.isObject() || wire.size() != 1 || !wire.has("envelope") || !wire.get("envelope").isTextual()) {
                throw new PaymentException(502, "CHANNEL_RECEIPT_INVALID", "渠道回执外层格式非法", false);
            }
            SecureEnvelopeCodec.Opened opened;
            try {
                opened = SecureEnvelopeCodec.open(ring(), wire.get("envelope").asText(), Instant.now().getEpochSecond(),
                        SecureEnvelopeCodec.MAX_SKEW_SECONDS, responseNonces);
            } catch (CryptoException e) {
                throw new PaymentException(502, "CHANNEL_RECEIPT_INVALID", "渠道回执验签或解密失败: " + e.getCode(), false);
            }
            if (!channelOwner.equals(opened.sender()) || !owner.equals(opened.receiver()) || !expectedNo.equals(opened.requestNo())) {
                throw new PaymentException(502, "RECEIPT_BINDING_MISMATCH", "渠道回执发送方/收件人/请求号绑定不符", false);
            }
            Object parsed = STRICT.readValue(opened.plaintext(), Object.class);
            if (!(parsed instanceof Map<?, ?> m) || m.size() != PAY_RESULT_KEYS.size() || !m.keySet().containsAll(PAY_RESULT_KEYS)) {
                throw new PaymentException(502, "RECEIPT_BINDING_MISMATCH", "渠道回执载荷字段集合非法", false);
            }
            if (!"A05-PAY-1".equals(text(m, "payloadVersion")) || !"PAYMENT_RESULT".equals(text(m, "messageType"))
                    || !channelId.equals(text(m, "channelId")) || !channelOwner.equals(text(m, "businessOwner"))
                    || !expectedNo.equals(text(m, "channelRequestNo"))) {
                throw new PaymentException(502, "RECEIPT_BINDING_MISMATCH", "渠道回执业务归属或单号绑定不符", false);
            }
            String status = text(m, "status");
            if ("NOT_FOUND".equals(status)) {
                if (!query || m.get("channelResultNo") != null || m.get("amountFen") != null || m.get("currency") != null
                        || m.get("payeeRefMask") != null) {
                    throw new PaymentException(502, "RECEIPT_BINDING_MISMATCH", "未找到回执字段非法", false);
                }
                return new PaymentResult(expectedNo, "NOT_FOUND", null, null, null, null);
            }
            if (!"ACCEPTED".equals(status)) {
                throw new PaymentException(502, "RECEIPT_BINDING_MISMATCH", "渠道回执状态非法", false);
            }
            String resultNo = text(m, "channelResultNo");
            if (!resultNo.startsWith("CHR-") || resultNo.length() > 48) {
                throw new PaymentException(502, "RECEIPT_BINDING_MISMATCH", "渠道结果号非法", false);
            }
            Object amountObj = m.get("amountFen");
            if (!(amountObj instanceof Integer || amountObj instanceof Long)) {
                throw new PaymentException(502, "RECEIPT_BINDING_MISMATCH", "渠道回执金额类型非法", false);
            }
            long amount = ((Number) amountObj).longValue();
            if (amount <= 0 || amount > MAX_AMOUNT) {
                throw new PaymentException(502, "RECEIPT_BINDING_MISMATCH", "渠道回执金额非法", false);
            }
            String currency = text(m, "currency");
            String mask = text(m, "payeeRefMask");
            if (!"CNY".equals(currency) || mask == null || !mask.contains("*") || mask.length() > 96) {
                throw new PaymentException(502, "RECEIPT_BINDING_MISMATCH", "渠道回执币种或掩码非法", false);
            }
            if (!query) {
                // 严格回执绑定：金额一分不差、币种一致、掩码必须等于由原收款引用派生的掩码（防错单/改金额）
                String expectedMask = SensitiveFieldCodec.Masking.mask("pan", expectedPayeeRef);
                if (amount != expectedAmount || !currency.equals(expectedCurrency) || !mask.equals(expectedMask)) {
                    throw new PaymentException(502, "RECEIPT_BINDING_MISMATCH", "渠道回执金额/币种/掩码与支付请求不匹配", false);
                }
            }
            return new PaymentResult(expectedNo, "ACCEPTED", resultNo, mask, amount, currency);
        } catch (PaymentException e) {
            throw e;
        } catch (Exception e) {
            throw new PaymentException(502, "CHANNEL_RECEIPT_INVALID", "渠道回执非法", false);
        }
    }

    private static String text(Map<?, ?> m, String key) {
        Object v = m.get(key);
        if (!(v instanceof String s)) {
            throw new PaymentException(502, "RECEIPT_BINDING_MISMATCH", "渠道回执字段类型非法", false);
        }
        return s;
    }
}
