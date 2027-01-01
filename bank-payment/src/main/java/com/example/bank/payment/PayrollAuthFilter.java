package com.example.bank.payment;

import com.example.bank.contracts.AuthHeaders;
import com.example.bank.contracts.PrincipalClaims;
import com.example.bank.contracts.TokenCodec;
import com.example.bank.contracts.TokenException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A06 payment auth boundary for /v1/payroll-batches only (legacy A05 standalone /v1/payments stays outside
 * this card). Validates the token locally and against live IAM; derives tenant/grants only from that result.
 */
public class PayrollAuthFilter extends OncePerRequestFilter {
    public static final String IDENTITY_ATTR = "bank.payroll.identity";
    public static final String TOKEN_ATTR = "bank.payroll.authorization";
    public static final String TRACE_ATTR = "bank.payroll.traceId";
    private static final Logger log = LoggerFactory.getLogger(PayrollAuthFilter.class);
    private static final Pattern TRACE = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern BATCH = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern GET_BATCH = Pattern.compile("^/v1/payroll-batches/([^/]+)$");
    private static final Pattern GET_ITEMS = Pattern.compile("^/v1/payroll-batches/([^/]+)/items$");
    private final PayrollAuthProperties props;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(1000)).build();

    public PayrollAuthFilter(PayrollAuthProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        if (!path.equals("/v1/payroll-batches") && !path.startsWith("/v1/payroll-batches/")) {
            chain.doFilter(request, response);
            return;
        }
        String traceId = trace(request.getHeader(AuthHeaders.TRACE_ID));
        if (props.getJwtSecret() == null || props.getJwtSecret().length() < 16
                || props.getInternalSecret() == null || props.getInternalSecret().length() < 16) {
            reject(response, 503, "AUTH_NOT_CONFIGURED", "代发服务鉴权密钥未配置", traceId, false);
            return;
        }
        String authorization = request.getHeader(AuthHeaders.AUTHORIZATION);
        String token = authorization != null && authorization.startsWith("Bearer ")
                ? authorization.substring(7).trim() : null;
        if (token == null || token.isEmpty()) {
            reject(response, 401, "UNAUTHENTICATED", "缺少 Bearer 令牌（不信任自报身份头）", traceId, false);
            return;
        }
        PrincipalClaims claims;
        try {
            claims = TokenCodec.verify(token, props.getJwtSecret(), props.getIssuer(), props.getAudience(),
                    Instant.now().getEpochSecond());
        } catch (TokenException e) {
            String code = switch (e.getCode()) {
                case "TOKEN_EXPIRED" -> "TOKEN_EXPIRED";
                case "BAD_AUDIENCE" -> "INVALID_AUDIENCE";
                case "BAD_ISSUER" -> "INVALID_ISSUER";
                case "SERVER_CONFIG" -> "AUTH_NOT_CONFIGURED";
                default -> "INVALID_TOKEN";
            };
            reject(response, "AUTH_NOT_CONFIGURED".equals(code) ? 503 : 401, code,
                    "令牌校验失败: " + e.getCode(), traceId, false);
            return;
        }
        PayrollIdentity identity;
        try {
            identity = introspect(token, traceId);
        } catch (TokenRejected e) {
            reject(response, 401, e.code, e.getMessage(), traceId, false);
            return;
        } catch (Unavailable e) {
            reject(response, 503, "AUTH_UNAVAILABLE", "身份授权服务暂不可用，操作已拒绝（fail-closed）", traceId, true);
            return;
        }
        if (!identity.tenantId().equals(claims.tenantId())) {
            reject(response, 401, "TOKEN_REJECTED", "令牌租户与当前授权信息不一致", traceId, false);
            return;
        }
        if (!identity.hasRole("ENTERPRISE_OPERATOR")) {
            reject(response, 403, "ACCESS_DENIED", "仅企业操作员可提交或查询代发批次", traceId, false);
            return;
        }
        String method = request.getMethod();
        boolean allowed = ("POST".equals(method) && path.equals("/v1/payroll-batches"))
                || ("GET".equals(method) && GET_BATCH.matcher(path).matches())
                || ("GET".equals(method) && GET_ITEMS.matcher(path).matches());
        if (!allowed) {
            reject(response, 403, "ACCESS_DENIED", "未映射的代发入口或方法，默认拒绝", traceId, false);
            return;
        }
        var m = GET_BATCH.matcher(path);
        if (m.matches() && !BATCH.matcher(decodePath(m.group(1))).matches()) {
            reject(response, 400, "INVALID_REQUEST", "batchNo 非法", traceId, false);
            return;
        }
        request.setAttribute(IDENTITY_ATTR, identity);
        request.setAttribute(TOKEN_ATTR, "Bearer " + token);
        request.setAttribute(TRACE_ATTR, traceId);
        chain.doFilter(request, response);
    }

    private PayrollIdentity introspect(String token, String traceId) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(props.getIntrospectUrl()))
                    .timeout(Duration.ofSeconds(2))
                    .header("Content-Type", "application/json")
                    .header(AuthHeaders.INTERNAL_TOKEN, props.getInternalSecret())
                    .header(AuthHeaders.TRACE_ID, traceId)
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(Map.of("token", token)),
                            StandardCharsets.UTF_8)).build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 401 || resp.statusCode() == 403) {
                throw new TokenRejected("TOKEN_REJECTED", "令牌未通过身份授权服务校验");
            }
            if (resp.statusCode() != 200) throw new Unavailable();
            JsonNode body = mapper.readTree(resp.body());
            if (!body.path("active").asBoolean(false)) {
                throw new TokenRejected("TOKEN_REVOKED", "令牌已撤销或授权版本已变化，请重新登录");
            }
            String principalId = body.path("principalId").asText("");
            String tenantId = body.path("tenantId").asText("");
            if (principalId.isEmpty() || tenantId.isEmpty()) {
                throw new TokenRejected("TOKEN_REJECTED", "身份服务返回的授权信息不完整");
            }
            return new PayrollIdentity(principalId, tenantId, readSet(body.path("roles")),
                    readSet(body.path("accountIds")));
        } catch (TokenRejected | Unavailable e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Unavailable();
        } catch (Exception e) {
            log.warn("payroll auth introspection failed traceId={} cause={}", traceId, e.getClass().getSimpleName());
            throw new Unavailable();
        }
    }

    private static Set<String> readSet(JsonNode array) {
        Set<String> out = new LinkedHashSet<>();
        if (array != null && array.isArray()) array.forEach(n -> out.add(n.asText()));
        return out;
    }

    private void reject(HttpServletResponse response, int status, String code, String message, String traceId,
                        boolean retryable) throws IOException {
        if (response.isCommitted()) return;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("traceId", traceId);
        body.put("bizNo", null);
        body.put("retryable", retryable);
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getOutputStream().write(mapper.writeValueAsBytes(body));
    }

    private static String trace(String h) {
        return h != null && TRACE.matcher(h).matches() ? h : UUID.randomUUID().toString();
    }

    private static String decodePath(String value) {
        try {
            return java.net.URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static final class TokenRejected extends RuntimeException {
        final String code;
        TokenRejected(String code, String message) { super(message); this.code = code; }
    }

    private static final class Unavailable extends RuntimeException {
    }
}
