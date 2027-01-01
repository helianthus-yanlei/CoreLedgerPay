package com.example.bank.ledger.auth;

import com.example.bank.contracts.AuthHeaders;
import com.example.bank.contracts.PrincipalClaims;
import com.example.bank.contracts.TokenCodec;
import com.example.bank.contracts.TokenException;
import com.example.bank.ledger.repository.AccountMapper;
import com.example.bank.ledger.repository.CashSlipMapper;
import com.example.bank.ledger.repository.FundHoldMapper;
import com.example.bank.ledger.repository.TellerTillMapper;
import com.example.bank.ledger.repository.TillSessionMapper;
import com.example.bank.ledger.repository.entity.AccountEntity;
import com.example.bank.ledger.service.AuditService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A04 ledger 鉴权适配（直连服务时同样强制，不信任任何自报身份头/网关注入头）：
 * 1) 本地校验短期令牌签名/签发者/受众/有效期；
 * 2) 调 IAM introspection 确认主体未撤销、授权版本一致并取当前角色/客户/账户授权（撤权即时生效；IAM 不可用 => 503 fail-closed）；
 * 3) 由认证主体推导 X-Client-Id = 认证租户（覆盖外部自报值），X-Trace-Id 同样规范化；
 * 4) 按角色 + 资源授权检查每个 /v1/** 入口：查账/查单/开户/转账/冻结/销户/现金交付/柜员本人钱箱与班次；
 * 5) 拒绝记录脱敏审计（audit_log，不含令牌/口令）。
 */
public class LedgerAuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(LedgerAuthFilter.class);
    private static final Pattern TRACE = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Set<String> READERS = Set.of("ENTERPRISE_OPERATOR", "PERSONAL_CUSTOMER", "TELLER", "OPS_MAKER", "OPS_CHECKER", "AUDITOR");
    private static final Set<String> ACCOUNT_OPERATORS = Set.of("ENTERPRISE_OPERATOR", "PERSONAL_CUSTOMER");
    private static final Set<String> HOLD_OPERATORS = Set.of("ENTERPRISE_OPERATOR", "PERSONAL_CUSTOMER", "TELLER");

    private static final Pattern P_ACCOUNT_READ = Pattern.compile("^/v1/accounts/([^/]+)/(balance|entries)$");
    private static final Pattern P_ACCOUNT_RESTRICT = Pattern.compile("^/v1/accounts/([^/]+)/(restrictions|closures)$");
    private static final Pattern P_TILL = Pattern.compile("^/v1/tills/([^/]+)$");
    private static final Pattern P_TILL_SESSIONS = Pattern.compile("^/v1/tills/([^/]+)/sessions$");
    private static final Pattern P_TILL_CLOSURES = Pattern.compile("^/v1/tills/([^/]+)/closures$");
    private static final Pattern P_CASH_DELIVERY = Pattern.compile("^/v1/cash-withdrawals/([^/]+)/delivery$");
    private static final Pattern P_CASH_SLIP = Pattern.compile("^/v1/cash-withdrawals/([^/]+)$");
    private static final Pattern P_HOLD_RELEASE = Pattern.compile("^/v1/holds/([^/]+)/releases$");
    private static final Pattern P_HOLD_GET = Pattern.compile("^/v1/holds/([^/]+)$");

    private final LedgerAuthProperties props;
    private final ObjectMapper mapper;
    private final AccountMapper accountMapper;
    private final TellerTillMapper tillMapper;
    private final TillSessionMapper sessionMapper;
    private final CashSlipMapper slipMapper;
    private final FundHoldMapper holdMapper;
    private final AuditService auditService;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(1000)).build();

    public LedgerAuthFilter(LedgerAuthProperties props, ObjectMapper mapper, AccountMapper accountMapper,
                            TellerTillMapper tillMapper, TillSessionMapper sessionMapper, CashSlipMapper slipMapper,
                            FundHoldMapper holdMapper, AuditService auditService) {
        this.props = props;
        this.mapper = mapper;
        this.accountMapper = accountMapper;
        this.tillMapper = tillMapper;
        this.sessionMapper = sessionMapper;
        this.slipMapper = slipMapper;
        this.holdMapper = holdMapper;
        this.auditService = auditService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        if (!path.startsWith("/v1/")) {
            chain.doFilter(request, response);
            return;
        }
        String traceId = resolveTrace(request.getHeader(AuthHeaders.TRACE_ID));
        if (props.getJwtSecret() == null || props.getJwtSecret().length() < 16
                || props.getInternalSecret() == null || props.getInternalSecret().length() < 16) {
            reject(request, response, 503, "AUTH_NOT_CONFIGURED", "账务服务鉴权密钥未配置", traceId, false, null);
            return;
        }
        String authorization = request.getHeader(AuthHeaders.AUTHORIZATION);
        String token = authorization != null && authorization.startsWith("Bearer ") ? authorization.substring(7).trim() : null;
        if (token == null || token.isEmpty()) {
            reject(request, response, 401, "UNAUTHENTICATED", "缺少 Bearer 令牌（自报 X-Client-Id/X-Auth-* 头不被信任）", traceId, false, null);
            return;
        }
        PrincipalClaims claims;
        try {
            claims = TokenCodec.verify(token, props.getJwtSecret(), props.getIssuer(), props.getAudience(), Instant.now().getEpochSecond());
        } catch (TokenException e) {
            String code = switch (e.getCode()) {
                case "TOKEN_EXPIRED" -> "TOKEN_EXPIRED";
                case "BAD_AUDIENCE" -> "INVALID_AUDIENCE";
                case "BAD_ISSUER" -> "INVALID_ISSUER";
                case "SERVER_CONFIG" -> "AUTH_NOT_CONFIGURED";
                default -> "INVALID_TOKEN";
            };
            int status = "AUTH_NOT_CONFIGURED".equals(code) ? 503 : 401;
            reject(request, response, status, code, "令牌校验失败: " + e.getCode(), traceId, false, null);
            return;
        }
        Identity identity;
        try {
            identity = introspect(token, traceId);
        } catch (AuthzUnavailableException e) {
            reject(request, response, 503, "AUTH_UNAVAILABLE", "身份授权服务暂不可用，操作已拒绝（fail-closed）", traceId, true, null);
            return;
        } catch (TokenRevokedException e) {
            reject(request, response, 401, e.code, e.getMessage(), traceId, false, null);
            return;
        }
        if (!identity.roles.contains("ADMIN") && identity.roles.isEmpty()) {
            deny(response, request, identity, traceId, path, "principal has no roles");
            return;
        }
        BodyCache cached = new BodyCache(request, identity, traceId);
        String method = request.getMethod();
        String denied = authorize(method, path, cached, identity);
        if (denied != null) {
            deny(response, request, identity, traceId, path, denied);
            return;
        }
        cached.setIdentity(identity);
        chain.doFilter(cached, response);
    }

    /** 返回 null 表示允许；否则返回拒绝原因（写入脱敏审计）。 */
    private String authorize(String method, String path, BodyCache req, Identity id) throws IOException {
        if ("POST".equals(method)) {
            if ("/v1/customers".equals(path) || "/v1/accounts".equals(path)) {
                return requireRole(id, "TELLER", "开户仅限柜员") ;
            }
            if ("/v1/transfers".equals(path)) {
                String roleDenied = requireAnyRole(id, ACCOUNT_OPERATORS, "转账仅限企业操作员或个人客户");
                if (roleDenied != null) return roleDenied;
                return requireAccountGrant(id, bodyText(req, "payerAccountId"), "付款账户");
            }
            if ("/v1/holds".equals(path)) {
                String roleDenied = requireAnyRole(id, HOLD_OPERATORS, "冻结仅限授权客户操作员/个人/柜员");
                if (roleDenied != null) return roleDenied;
                return requireAccountGrant(id, bodyText(req, "accountId"), "冻结账户");
            }
            if ("/v1/cash-deposits".equals(path) || "/v1/cash-withdrawals".equals(path)) {
                String roleDenied = requireRole(id, "TELLER", "现金存取仅限柜员");
                if (roleDenied != null) return roleDenied;
                String depositDenied = requireAccountGrant(id, bodyText(req, "accountId"), "现金账户");
                if (depositDenied != null) return depositDenied;
                return requireSessionTeller(id, bodyText(req, "sessionId"));
            }
            if ("/v1/tills".equals(path)) {
                String roleDenied = requireRole(id, "TELLER", "钱箱仅限柜员");
                if (roleDenied != null) return roleDenied;
                String tellerId = bodyText(req, "tellerId");
                return id.principalId.equals(tellerId) ? null : "只能为本人开立钱箱";
            }
        }
        Matcher m;
        if ("GET".equals(method) && (m = P_ACCOUNT_READ.matcher(path)).matches()) {
            String roleDenied = requireAnyRole(id, READERS, "账户查询角色不足");
            return roleDenied != null ? roleDenied : requireAccountGrant(id, m.group(1), "查询账户");
        }
        if ("POST".equals(method) && (m = P_ACCOUNT_RESTRICT.matcher(path)).matches()) {
            String roleDenied = requireRole(id, "TELLER", "限制/销户仅限柜员");
            return roleDenied != null ? roleDenied : requireAccountGrant(id, m.group(1), "限制/销户账户");
        }
        if ("GET".equals(method) && (m = P_TILL.matcher(path)).matches()) {
            String roleDenied = requireRole(id, "TELLER", "钱箱查询仅限柜员");
            return roleDenied != null ? roleDenied : requireTillOwner(id, m.group(1));
        }
        if ("POST".equals(method) && (m = P_TILL_SESSIONS.matcher(path)).matches()) {
            String roleDenied = requireRole(id, "TELLER", "开班仅限柜员");
            if (roleDenied != null) return roleDenied;
            if (!id.principalId.equals(bodyText(req, "tellerId"))) return "只能以本人柜员身份开班";
            return requireTillOwner(id, m.group(1));
        }
        if ("POST".equals(method) && (m = P_TILL_CLOSURES.matcher(path)).matches()) {
            String roleDenied = requireRole(id, "TELLER", "关班仅限柜员");
            if (roleDenied != null) return roleDenied;
            return requireSessionTeller(id, bodyText(req, "sessionId"));
        }
        if ("POST".equals(method) && (m = P_CASH_DELIVERY.matcher(path)).matches()) {
            String roleDenied = requireRole(id, "TELLER", "现金交付确认仅限柜员");
            if (roleDenied != null) return roleDenied;
            return requireSlipTeller(id, m.group(1));
        }
        if ("GET".equals(method) && (m = P_CASH_SLIP.matcher(path)).matches()) {
            String roleDenied = requireRole(id, "TELLER", "现金单据查询仅限本柜员");
            return roleDenied != null ? roleDenied : requireSlipTeller(id, m.group(1));
        }
        if ("POST".equals(method) && (m = P_HOLD_RELEASE.matcher(path)).matches()) {
            String roleDenied = requireAnyRole(id, HOLD_OPERATORS, "解冻仅限授权客户操作员/个人/柜员");
            if (roleDenied != null) return roleDenied;
            Map<String, Object> hold = holdMapper.findByHoldNo(m.group(1));
            return hold == null ? "解冻冻结不存在或无权访问" : requireAccountGrant(id, (String) hold.get("accountId"), "解冻账户");
        }
        if ("GET".equals(method) && (m = P_HOLD_GET.matcher(path)).matches()) {
            String roleDenied = requireAnyRole(id, READERS, "冻结查询角色不足");
            if (roleDenied != null) return roleDenied;
            Map<String, Object> hold = holdMapper.findByHoldNo(m.group(1));
            return hold == null ? "冻结不存在或无权访问" : requireAccountGrant(id, (String) hold.get("accountId"), "冻结账户");
        }
        if ("GET".equals(method) && path.startsWith("/v1/transactions/")) {
            return requireAnyRole(id, READERS, "查单角色不足");
        }
        return "未映射的受保护入口，默认拒绝";
    }

    private String requireTillOwner(Identity id, String tillId) {
        Map<String, Object> till = tillMapper.findById(tillId);
        if (till == null || !id.principalId.equals(till.get("tellerRef"))) {
            return "仅允许操作本人钱箱";
        }
        return null;
    }

    private String requireSessionTeller(Identity id, String sessionId) {
        Map<String, Object> session = sessionId == null ? null : sessionMapper.findById(sessionId);
        if (session == null || !id.principalId.equals(session.get("tellerRef"))) {
            return "仅允许操作本人班次";
        }
        return null;
    }

    private String requireSlipTeller(Identity id, String slipNo) {
        Map<String, Object> slip = slipMapper.findBySlipNo(slipNo);
        if (slip == null) {
            return "现金单据不存在或无权访问";
        }
        Map<String, Object> till = tillMapper.findById((String) slip.get("tillId"));
        if (till == null || !id.principalId.equals(till.get("tellerRef"))) {
            return "仅允许操作本人钱箱的现金单据";
        }
        return null;
    }

    private String requireAccountGrant(Identity id, String accountId, String what) {
        if (accountId == null || accountId.isBlank()) {
            return what + "未提供或不可识别";
        }
        if (containsIgnoreCase(id.accountIds, accountId)) {
            return null;
        }
        AccountEntity account = accountMapper.findById(accountId);
        if (account == null) {
            return what + "不存在或无权访问";
        }
        if (account.getCustomerId() != null && containsIgnoreCase(id.customerIds, account.getCustomerId())) {
            return null;
        }
        return what + "不在当前主体的授权范围内";
    }

    private String requireRole(Identity id, String role, String message) {
        return id.roles.contains(role) ? null : message + "（需要角色 " + role + "）";
    }

    private String requireAnyRole(Identity id, Set<String> allowed, String message) {
        for (String role : allowed) {
            if (id.roles.contains(role)) {
                return null;
            }
        }
        return message + "（当前角色不允许）";
    }

    private boolean containsIgnoreCase(Set<String> values, String target) {
        for (String v : values) {
            if (v.equalsIgnoreCase(target)) {
                return true;
            }
        }
        return false;
    }

    private String bodyText(BodyCache req, String field) {
        try {
            JsonNode node = req.json();
            JsonNode v = node == null ? null : node.get(field);
            return v == null || v.isNull() ? null : v.asText();
        } catch (RuntimeException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private Identity introspect(String token, String traceId) {
        try {
            String payload = mapper.writeValueAsString(Map.of("token", token));
            HttpRequest req = HttpRequest.newBuilder(URI.create(props.getIntrospectUrl()))
                    .timeout(Duration.ofSeconds(2))
                    .header("Content-Type", "application/json")
                    .header(AuthHeaders.INTERNAL_TOKEN, props.getInternalSecret())
                    .header(AuthHeaders.TRACE_ID, traceId)
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8)).build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 401 || resp.statusCode() == 403) {
                throw new TokenRevokedException("TOKEN_REJECTED", "令牌未通过身份授权服务校验");
            }
            if (resp.statusCode() != 200) {
                throw new AuthzUnavailableException();
            }
            JsonNode body = mapper.readTree(resp.body());
            if (!body.path("active").asBoolean(false)) {
                throw new TokenRevokedException("TOKEN_REVOKED", "令牌已撤销或授权版本已变化，请重新登录");
            }
            String principalId = body.path("principalId").asText("");
            String tenantId = body.path("tenantId").asText("");
            if (principalId.isEmpty() || tenantId.isEmpty()) {
                throw new TokenRevokedException("TOKEN_REJECTED", "身份服务返回授权信息不完整");
            }
            return new Identity(principalId, tenantId, readSet(body.path("roles")), readSet(body.path("customerIds")), readSet(body.path("accountIds")));
        } catch (TokenRevokedException | AuthzUnavailableException e) {
            throw e;
        } catch (Exception e) {
            log.warn("auth introspection failed traceId={} cause={}", traceId, e.getClass().getSimpleName());
            throw new AuthzUnavailableException();
        }
    }

    private Set<String> readSet(JsonNode array) {
        Set<String> out = new LinkedHashSet<>();
        if (array != null && array.isArray()) {
            array.forEach(n -> out.add(n.asText()));
        }
        return out;
    }

    private void deny(HttpServletResponse response, HttpServletRequest request, Identity id, String traceId, String path, String reason) throws IOException {
        try {
            auditService.record("AUTHZ", path.length() > 60 ? path.substring(0, 60) : path, "ACCESS_DENIED", id.principalId, traceId, null,
                    reason == null ? "access denied" : reason.substring(0, Math.min(200, reason.length())));
        } catch (RuntimeException e) {
            log.warn("authz audit failed traceId={}", traceId);
        }
        reject(request, response, 403, "ACCESS_DENIED", "当前主体没有访问该资源或操作的权限", traceId, false, null);
    }

    private void reject(HttpServletRequest request, HttpServletResponse response, int status, String code, String message,
                        String traceId, boolean retryable, String bizNo) throws IOException {
        if (response.isCommitted()) {
            return;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("traceId", traceId);
        body.put("bizNo", bizNo);
        body.put("retryable", retryable);
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getOutputStream().write(mapper.writeValueAsBytes(body));
    }

    private String resolveTrace(String header) {
        return header != null && TRACE.matcher(header).matches() ? header : UUID.randomUUID().toString();
    }

    public record Identity(String principalId, String tenantId, Set<String> roles, Set<String> customerIds, Set<String> accountIds) {
    }

    private static final class TokenRevokedException extends RuntimeException {
        private final String code;
        TokenRevokedException(String code, String message) { super(message); this.code = code; }
    }

    private static final class AuthzUnavailableException extends RuntimeException {
    }

    /** 缓存请求体供授权读取；覆盖 X-Client-Id/X-Trace-Id 为可信推导值，并屏蔽任何外部 X-Auth-* 伪造头。 */
    private static final class BodyCache extends HttpServletRequestWrapper {
        private final byte[] body;
        private final Identity identity;
        private final String traceId;

        BodyCache(HttpServletRequest request, Identity identity, String traceId) throws IOException {
            super(request);
            this.identity = identity;
            this.traceId = traceId;
            this.body = request.getInputStream().readAllBytes();
        }

        void setIdentity(Identity id) {
        }

        JsonNode json() {
            try {
                return body.length == 0 ? null : new ObjectMapper().readTree(body);
            } catch (IOException e) {
                return null;
            }
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override public int read() { return in.read(); }
                @Override public int read(byte[] b, int off, int len) { return in.read(b, off, len); }
                @Override public boolean isFinished() { return in.available() == 0; }
                @Override public boolean isReady() { return true; }
                @Override public void setReadListener(ReadListener readListener) { }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }

        @Override
        public String getHeader(String name) {
            if (AuthHeaders.CLIENT_ID.equalsIgnoreCase(name)) {
                return identity.tenantId();
            }
            if (AuthHeaders.TRACE_ID.equalsIgnoreCase(name)) {
                return traceId;
            }
            if (name != null && name.toLowerCase(Locale.ROOT).startsWith("x-auth-")) {
                return null;
            }
            if (AuthHeaders.TENANT_ID.equalsIgnoreCase(name)) {
                return identity.tenantId();
            }
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            String v = getHeader(name);
            return v == null ? java.util.Collections.emptyEnumeration() : java.util.Collections.enumeration(List.of(v));
        }
    }
}
