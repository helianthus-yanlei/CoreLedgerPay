package com.example.bank.gateway;

import com.example.bank.contracts.AuthHeaders;
import com.example.bank.contracts.PrincipalClaims;
import com.example.bank.contracts.TokenCodec;
import com.example.bank.contracts.TokenException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * A04 网关信任边界：
 * 1) 清除外部伪造的内部身份头（X-Auth-*、X-Client-Id、X-Tenant-Id、X-Internal-Token 等）；
 * 2) /v1/auth/login 以外全部 /v1/** 必须携带有效短期令牌：本地校验签名/签发者/受众/有效期，再调用 IAM introspection
 *    确认未撤销、授权版本一致并取得当前角色/客户/账户授权；
 * 3) 仅由可信令牌推导调用方/租户并写入下游头（X-Client-Id = 认证租户；X-Auth-* 为推导值，下游也会自行重算）；
 * 4) Redis 按租户+路由限流（超限 429 RATE_LIMITED）；写命令要求 Idempotency-Key 并在 Redis 做短期请求防重放
 *    （重复键 409 REQUEST_REPLAYED）。Redis 故障：写命令 fail-closed（503 REPLAY_GUARD_UNAVAILABLE / RATE_LIMIT_UNAVAILABLE），
 *    已授权 GET 查询继续放行（不绕过任何写命令防重放；业务幂等仍由 ledger 数据库保证）。
 * 错误统一 {code,message,traceId,bizNo,retryable}，不记录令牌/口令。
 */
@Component
public class GatewaySecurityFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(GatewaySecurityFilter.class);
    private static final Pattern TRACE = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._-]{8,64}");

    private final ReactiveStringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final GatewayAuthProperties auth;
    private final GatewayProperties props;
    private final WebClient iamClient;

    public GatewaySecurityFilter(ReactiveStringRedisTemplate redis, ObjectMapper mapper,
                                 GatewayAuthProperties auth, GatewayProperties props) {
        this.redis = redis;
        this.mapper = mapper;
        this.auth = auth;
        this.props = props;
        this.iamClient = WebClient.builder().baseUrl(props.getIamUri()).build();
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        String path = request.getPath().pathWithinApplication().value();
        String traceId = trace(request.getHeaders().getFirst(AuthHeaders.TRACE_ID));
        // 1) 无条件清除外部不可信身份头，设置本次 traceId
        List<String> untrusted = request.getHeaders().keySet().stream()
                .filter(AuthHeaders::isUntrustedIdentityHeader).collect(Collectors.toList());
        ServerHttpRequest cleaned = request.mutate().headers(h -> {
            untrusted.forEach(h::remove);
            h.set(AuthHeaders.TRACE_ID, traceId);
        }).build();
        ServerWebExchange ex = exchange.mutate().request(cleaned).build();

        if ("/v1/auth/login".equals(path)) {
            return chain.filter(ex);
        }
        if (!path.startsWith("/v1/")) {
            return chain.filter(ex);
        }
        // 2) 本地验签 + 声明校验
        String secret = auth.getJwtSecret();
        if (secret == null || secret.length() < 16 || auth.getInternalSecret() == null || auth.getInternalSecret().length() < 16) {
            return reject(ex, 503, "AUTH_NOT_CONFIGURED", "网关身份校验密钥未配置", traceId, false);
        }
        String authorization = request.getHeaders().getFirst(AuthHeaders.AUTHORIZATION);
        String token = authorization != null && authorization.startsWith("Bearer ") ? authorization.substring(7).trim() : null;
        if (token == null || token.isEmpty()) {
            return reject(ex, 401, "UNAUTHENTICATED", "缺少 Bearer 令牌", traceId, false);
        }
        PrincipalClaims claims;
        try {
            claims = TokenCodec.verify(token, secret, auth.getIssuer(), auth.getAudience(), Instant.now().getEpochSecond());
        } catch (TokenException e) {
            String code = switch (e.getCode()) {
                case "TOKEN_EXPIRED" -> "TOKEN_EXPIRED";
                case "BAD_AUDIENCE" -> "INVALID_AUDIENCE";
                case "BAD_ISSUER" -> "INVALID_ISSUER";
                case "SERVER_CONFIG" -> "AUTH_NOT_CONFIGURED";
                default -> "INVALID_TOKEN";
            };
            int status = "AUTH_NOT_CONFIGURED".equals(code) ? 503 : 401;
            return reject(ex, status, code, "令牌校验失败: " + e.getCode(), traceId, false);
        }
        boolean iamRoute = path.startsWith("/v1/admin/") || path.startsWith("/v1/auth/");
        boolean paymentRoute = path.equals("/v1/payroll-batches") || path.startsWith("/v1/payroll-batches/");
        String routeId = iamRoute ? "iam" : paymentRoute ? "payment" : "ledger";
        boolean mutating = !HttpMethod.GET.equals(request.getMethod()) && !HttpMethod.OPTIONS.equals(request.getMethod());
        final String finalTrace = traceId;
        final String finalToken = token;

        // 3) IAM introspection（撤销/授权版本/当前角色与授权）——仅包裹 introspection 自身，不吞下游错误
        return iamClient.post().uri(auth.getIntrospectPath())
                .header(AuthHeaders.INTERNAL_TOKEN, auth.getInternalSecret())
                .header(AuthHeaders.TRACE_ID, traceId)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("token", token))
                .exchangeToMono(resp -> resp.bodyToMono(JsonNode.class).defaultIfEmpty(mapper.createObjectNode())
                        .map(body -> new IntroResult(resp.statusCode().value(), body)))
                .timeout(Duration.ofSeconds(2))
                .onErrorResume(e -> Mono.just(new IntroResult(0, null)))
                .flatMap(result -> {
                    if (result.status() == 0 || result.status() >= 500) {
                        log.warn("auth introspection unavailable traceId={}", finalTrace);
                        return reject(ex, 503, "AUTH_UNAVAILABLE", "身份授权服务暂不可用，请稍后重试", finalTrace, true);
                    }
                    if (result.status() == 401 || result.status() == 403) {
                        return reject(ex, 401, "TOKEN_REJECTED", "令牌未通过身份服务校验", finalTrace, false);
                    }
                    if (result.status() != 200 || result.body() == null) {
                        return reject(ex, 503, "AUTH_UNAVAILABLE", "身份授权服务响应异常", finalTrace, true);
                    }
                    JsonNode body = result.body();
                    if (!body.path("active").asBoolean(false)) {
                        return reject(ex, 401, "TOKEN_REVOKED", "令牌已撤销或授权版本已变化，请重新登录", finalTrace, false);
                    }
                    String principalId = body.path("principalId").asText("");
                    String tenantId = body.path("tenantId").asText("");
                    if (principalId.isEmpty() || tenantId.isEmpty()) {
                        return reject(ex, 401, "TOKEN_REJECTED", "身份服务返回的授权信息不完整", finalTrace, false);
                    }
                    String roles = join(body.path("roles"));
                    String customers = join(body.path("customerIds"));
                    String accounts = join(body.path("accountIds"));
                    String authzVersion = body.path("authzVersion").asText("0");
                    ServerHttpRequest authed = ex.getRequest().mutate().headers(h -> {
                        h.set(AuthHeaders.AUTHORIZATION, "Bearer " + finalToken);
                        h.set(AuthHeaders.AUTH_SUBJECT, principalId);
                        h.set(AuthHeaders.AUTH_TENANT, tenantId);
                        h.set(AuthHeaders.AUTH_ROLES, roles);
                        h.set(AuthHeaders.AUTH_CUSTOMER_IDS, customers);
                        h.set(AuthHeaders.AUTH_ACCOUNT_IDS, accounts);
                        h.set(AuthHeaders.AUTH_JTI, claims.jti());
                        h.set(AuthHeaders.AUTH_AUTHZ_VERSION, authzVersion);
                        h.set(AuthHeaders.CLIENT_ID, tenantId);
                        h.set(AuthHeaders.TRACE_ID, finalTrace);
                    }).build();
                    ServerWebExchange authedEx = ex.mutate().request(authed).build();
                    // 4) 写命令：请求防重放 → 限流 → 转发；Redis 故障写命令 fail-closed
                    return guard(authedEx, chain, mutating, iamRoute, tenantId, routeId, finalTrace);
                });
    }

    private Mono<Void> guard(ServerWebExchange ex, GatewayFilterChain chain, boolean mutating, boolean iamRoute,
                             String tenantId, String routeId, String traceId) {
        Mono<Guard> result;
        if (mutating && !iamRoute) {
            String key = ex.getRequest().getHeaders().getFirst(AuthHeaders.IDEMPOTENCY_KEY);
            if (key == null || !IDEMPOTENCY_KEY.matcher(key).matches()) {
                return reject(ex, 400, "IDEMPOTENCY_KEY_REQUIRED",
                        "写命令必须提供 8-64 位 Idempotency-Key（请求防重放键，区别于业务幂等号）", traceId, false);
            }
            String replayKey = "a04:replay:" + tenantId + ":" + routeId + ":" + key;
            result = redis.opsForValue().setIfAbsent(replayKey, "1", Duration.ofSeconds(Math.max(1, props.getReplayTtlSeconds())))
                    .map(ok -> Boolean.TRUE.equals(ok) ? Guard.PASS : new Guard(409, "REQUEST_REPLAYED",
                            "短窗口内已受理过相同请求防重放键；业务重试请更换 Idempotency-Key 并保留原业务号", false))
                    .onErrorResume(e -> {
                        log.warn("replay guard unavailable; write denied traceId={} cause={}", traceId, e.getClass().getSimpleName());
                        return Mono.just(new Guard(503, "REPLAY_GUARD_UNAVAILABLE",
                                "请求防重放存储不可用，写命令已拒绝（fail-closed）；授权查询仍可用，恢复后请以原 Idempotency-Key 与原业务号安全重试", true));
                    })
                    .flatMap(g -> g.ok() ? rateLimitGuard(tenantId, routeId, true) : Mono.just(g));
        } else {
            result = rateLimitGuard(tenantId, routeId, mutating);
        }
        return result.flatMap(g -> g.ok() ? chain.filter(ex) : reject(ex, g.status(), g.code(), g.message(), traceId, g.retryable()));
    }

    /** 按租户 + 路由固定窗口计数。GET 查询在 Redis 故障时 fail-open（不绕过写命令防重放）；写命令 fail-closed。 */
    private Mono<Guard> rateLimitGuard(String tenantId, String routeId, boolean failClosed) {
        long window = Math.max(1, props.getWindowSeconds());
        long bucket = Instant.now().getEpochSecond() / window;
        String key = "a04:rate:" + tenantId + ":" + routeId + ":" + bucket;
        Mono<Long> count = redis.opsForValue().increment(key)
                .flatMap(c -> c == 1L ? redis.expire(key, Duration.ofSeconds(window + 1)).thenReturn(c) : Mono.just(c));
        return count.map(c -> c > props.getRateLimit()
                        ? new Guard(429, "RATE_LIMITED", "超过该租户在此路由的请求速率限制，请稍后重试（业务幂等不受影响）", true)
                        : Guard.PASS)
                .onErrorResume(e -> {
                    if (!failClosed) {
                        log.warn("rate limiter unavailable; authorized read allowed route={}", routeId);
                        return Mono.just(Guard.PASS);
                    }
                    log.warn("rate limiter unavailable; mutation denied route={} cause={}", routeId, e.getClass().getSimpleName());
                    return Mono.just(new Guard(503, "RATE_LIMIT_UNAVAILABLE", "请求限流存储不可用，写命令已拒绝（fail-closed）；请恢复后以原业务号安全重试", true));
                });
    }

    private Mono<Void> reject(ServerWebExchange ex, int status, String code, String message, String traceId, boolean retryable) {
        if (ex.getResponse().isCommitted()) {
            return Mono.empty();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("traceId", traceId);
        body.put("bizNo", null);
        body.put("retryable", retryable);
        byte[] bytes;
        try {
            bytes = mapper.writeValueAsBytes(body);
        } catch (Exception e) {
            bytes = ("{\"code\":\"" + code + "\",\"traceId\":\"" + traceId + "\"}").getBytes(StandardCharsets.UTF_8);
        }
        ex.getResponse().setStatusCode(HttpStatus.valueOf(status));
        ex.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        DataBuffer buffer = ex.getResponse().bufferFactory().wrap(bytes);
        return ex.getResponse().writeWith(Mono.just(buffer));
    }

    private static String trace(String header) {
        return header != null && TRACE.matcher(header).matches() ? header : UUID.randomUUID().toString();
    }

    private static String join(JsonNode array) {
        List<String> values = new ArrayList<>();
        if (array != null && array.isArray()) {
            array.forEach(n -> values.add(n.asText()));
        }
        return String.join(",", values);
    }

    @Override
    public int getOrder() {
        return -100;
    }

    private record IntroResult(int status, JsonNode body) {
    }

    private record Guard(int status, String code, String message, boolean retryable) {
        static final Guard PASS = new Guard(0, null, null, false);
        boolean ok() {
            return status == 0;
        }
    }
}
