package com.example.bank.contracts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A04 身份协议：HS256 短期访问令牌（JWT 紧凑格式）。签发与校验都校验密钥强度；校验签名、算法、签发者、
 * 受众与有效期（含签发时间不得远在未来）。HMAC 密钥只从部署环境/测试环境变量提供，不进入仓库默认配置。
 */
public final class TokenCodec {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final int MIN_SECRET_LENGTH = 16;

    private TokenCodec() {
    }

    public static String sign(PrincipalClaims claims, String secret) {
        requireSecret(secret);
        try {
            String header = ENCODER.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("iss", claims.iss());
            payload.put("aud", new ArrayList<>(claims.aud()));
            payload.put("sub", claims.sub());
            payload.put("tenant", claims.tenantId());
            payload.put("ptype", claims.principalType());
            payload.put("roles", new ArrayList<>(claims.roles()));
            payload.put("customers", new ArrayList<>(claims.customerIds()));
            payload.put("accounts", new ArrayList<>(claims.accountIds()));
            payload.put("jti", claims.jti());
            payload.put("ver", claims.authzVersion());
            payload.put("iat", claims.iat());
            payload.put("exp", claims.exp());
            String payloadPart = ENCODER.encodeToString(MAPPER.writeValueAsBytes(payload));
            String signingInput = header + "." + payloadPart;
            return signingInput + "." + signPart(signingInput, secret);
        } catch (Exception e) {
            throw new IllegalStateException("token signing failed", e);
        }
    }

    public static PrincipalClaims verify(String token, String secret, String expectedIssuer, String requiredAudience, long nowEpochSeconds) {
        requireSecret(secret);
        if (token == null || token.isBlank()) {
            throw new TokenException("MALFORMED", "令牌缺失");
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            throw new TokenException("MALFORMED", "令牌格式非法");
        }
        try {
            String expectedSig = signPart(parts[0] + "." + parts[1], secret);
            if (!MessageDigest.isEqual(expectedSig.getBytes(StandardCharsets.UTF_8), parts[2].getBytes(StandardCharsets.UTF_8))) {
                throw new TokenException("BAD_SIGNATURE", "令牌签名无效");
            }
            JsonNode header = MAPPER.readTree(DECODER.decode(parts[0]));
            if (!"HS256".equals(header.path("alg").asText())) {
                throw new TokenException("MALFORMED", "不支持的令牌算法");
            }
            JsonNode p = MAPPER.readTree(DECODER.decode(parts[1]));
            if (!expectedIssuer.equals(p.path("iss").asText())) {
                throw new TokenException("BAD_ISSUER", "令牌签发者不匹配");
            }
            boolean audienceOk = false;
            for (JsonNode a : p.path("aud")) {
                if (requiredAudience.equals(a.asText())) {
                    audienceOk = true;
                    break;
                }
            }
            if (!audienceOk) {
                throw new TokenException("BAD_AUDIENCE", "令牌受众不匹配");
            }
            long exp = p.path("exp").asLong(0L);
            if (nowEpochSeconds >= exp) {
                throw new TokenException("TOKEN_EXPIRED", "令牌已过期");
            }
            long iat = p.path("iat").asLong(0L);
            if (iat > nowEpochSeconds + 300L) {
                throw new TokenException("MALFORMED", "令牌签发时间异常");
            }
            return new PrincipalClaims(
                    p.path("sub").asText(),
                    p.path("tenant").asText(),
                    p.path("ptype").asText(),
                    readSet(p.path("roles")),
                    readSet(p.path("customers")),
                    readSet(p.path("accounts")),
                    p.path("jti").asText(),
                    p.path("ver").asLong(0L),
                    iat, exp,
                    p.path("iss").asText(),
                    readSet(p.path("aud")));
        } catch (TokenException e) {
            throw e;
        } catch (Exception e) {
            throw new TokenException("MALFORMED", "令牌解析失败");
        }
    }

    private static Set<String> readSet(JsonNode array) {
        Set<String> out = new LinkedHashSet<>();
        if (array != null && array.isArray()) {
            Iterator<JsonNode> it = array.elements();
            while (it.hasNext()) {
                out.add(it.next().asText());
            }
        }
        return out;
    }

    private static void requireSecret(String secret) {
        if (secret == null || secret.length() < MIN_SECRET_LENGTH) {
            throw new TokenException("SERVER_CONFIG", "令牌密钥未配置或长度不足");
        }
    }

    private static String signPart(String input, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return ENCODER.encodeToString(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
    }
}
