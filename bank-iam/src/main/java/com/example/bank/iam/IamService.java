package com.example.bank.iam;

import com.example.bank.contracts.PrincipalClaims;
import com.example.bank.contracts.TokenCodec;
import com.example.bank.contracts.TokenException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A04 IAM：BCrypt 校验、短期令牌签发、当前授权 introspection、管理员维护与撤权、脱敏审计。
 * 所有受保护操作先校验签名/签发者/受众/有效期，再按数据库当前状态判断撤销与授权版本。
 */
@Service
public class IamService {

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern LOGIN = Pattern.compile("[A-Za-z0-9._-]{3,64}");
    private static final Set<String> ROLE_CODES = Set.of("ENTERPRISE_OPERATOR", "PERSONAL_CUSTOMER", "TELLER", "OPS_MAKER", "OPS_CHECKER", "AUDITOR", "ADMIN");
    private static final Set<String> TENANT_TYPES = Set.of("ENTERPRISE", "PERSONAL", "BANK_OPS");
    private static final Set<String> GRANT_TYPES = Set.of("CUSTOMER", "ACCOUNT");

    private final IamRepository repo;
    private final IamProperties props;
    private final PasswordEncoder encoder;
    private final String dummyHash;
    private final TransactionTemplate requiresNew;

    public IamService(IamRepository repo, IamProperties props, PasswordEncoder encoder, PlatformTransactionManager txManager) {
        this.repo = repo;
        this.props = props;
        this.encoder = encoder;
        this.dummyHash = encoder.encode("synthetic-dummy-password-for-timing-only");
        this.requiresNew = new TransactionTemplate(txManager);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public Map<String, Object> login(IamDtos.LoginRequest req, String traceId) {
        requireConfigured(traceId);
        String username = req == null || req.username() == null ? "" : req.username().trim();
        String password = req == null || req.password() == null ? "" : req.password();
        if (username.isEmpty() || password.isEmpty() || username.length() > 64 || password.length() > 128) {
            repo.audit(null, null, "LOGIN", "DENIED", traceId, "malformed credentials");
            throw new IamException(400, "INVALID_REQUEST", "用户名或口令格式非法", traceId, false);
        }
        Map<String, Object> p = repo.findPrincipalByLogin(username);
        boolean matches = encoder.matches(password, p == null ? dummyHash : (String) p.get("passwordHash"));
        if (p == null || !matches) {
            repo.audit(p == null ? null : (String) p.get("principalId"), p == null ? null : (String) p.get("tenantId"),
                    "LOGIN", "DENIED", traceId, "invalid credentials");
            throw new IamException(401, "INVALID_CREDENTIALS", "用户名或口令错误", traceId, false);
        }
        String principalId = (String) p.get("principalId");
        String tenantId = (String) p.get("tenantId");
        String status = (String) p.get("status");
        if (!"ACTIVE".equals(status)) {
            repo.audit(principalId, tenantId, "LOGIN", "DENIED", traceId, "principal status=" + status);
            throw new IamException(403, "PRINCIPAL_NOT_ACTIVE", "主体已撤销或停用", traceId, false);
        }
        Set<String> roles = new LinkedHashSet<>(repo.rolesOf(principalId));
        Set<String> customers = new LinkedHashSet<>();
        Set<String> accounts = new LinkedHashSet<>();
        for (Map<String, Object> g : repo.grantsOf(principalId)) {
            if ("CUSTOMER".equals(g.get("resourceType"))) {
                customers.add((String) g.get("resourceId"));
            } else {
                accounts.add((String) g.get("resourceId"));
            }
        }
        long version = ((Number) p.get("authzVersion")).longValue();
        long ttl = props.getTokenTtlSeconds();
        if (ttl < 1 || ttl > 3600) {
            ttl = 300;
        }
        long now = Instant.now().getEpochSecond();
        PrincipalClaims claims = new PrincipalClaims(principalId, tenantId, "USER", roles, customers, accounts,
                UUID.randomUUID().toString(), version, now, now + ttl, props.getIssuer(), props.audiences());
        String token = TokenCodec.sign(claims, props.getJwtSecret());
        repo.audit(principalId, tenantId, "LOGIN", "SUCCESS", traceId, "roles=" + String.join(",", roles));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("token", token);
        out.put("tokenType", "Bearer");
        out.put("expiresInSeconds", ttl);
        out.put("expiresAt", Instant.ofEpochSecond(now + ttl).toString());
        out.put("principalId", principalId);
        out.put("tenantId", tenantId);
        out.put("roles", new ArrayList<>(roles));
        out.put("traceId", traceId);
        return out;
    }

    /** 返回当前授权状态；令牌验签/受众/过期失败直接 401，主体撤销或授权版本过期返回 active=false。 */
    public Map<String, Object> introspect(String token, String traceId) {
        requireConfigured(traceId);
        PrincipalClaims claims;
        try {
            claims = TokenCodec.verify(token, props.getJwtSecret(), props.getIssuer(), "bank-iam", Instant.now().getEpochSecond());
        } catch (TokenException e) {
            throw new IamException(401, "INVALID_TOKEN", "令牌无效: " + e.getCode(), traceId, false);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> p = repo.findPrincipalById(claims.sub());
        if (p == null || !"ACTIVE".equals(p.get("status"))
                || ((Number) p.get("authzVersion")).longValue() != claims.authzVersion()) {
            out.put("active", false);
            out.put("reason", "REVOKED_OR_STALE");
            out.put("principalId", claims.sub());
            return out;
        }
        Set<String> customers = new LinkedHashSet<>();
        Set<String> accounts = new LinkedHashSet<>();
        for (Map<String, Object> g : repo.grantsOf(claims.sub())) {
            if ("CUSTOMER".equals(g.get("resourceType"))) {
                customers.add((String) g.get("resourceId"));
            } else {
                accounts.add((String) g.get("resourceId"));
            }
        }
        out.put("active", true);
        out.put("principalId", claims.sub());
        out.put("tenantId", p.get("tenantId"));
        out.put("roles", repo.rolesOf(claims.sub()));
        out.put("customerIds", new ArrayList<>(customers));
        out.put("accountIds", new ArrayList<>(accounts));
        out.put("authzVersion", ((Number) p.get("authzVersion")).longValue());
        return out;
    }

    /** 校验内部服务密钥（常量时间比较）；未配置或错误一律拒绝。 */
    public void requireInternalSecret(String presented, String traceId) {
        String expected = props.getInternalSecret();
        if (expected == null || expected.length() < 16 || presented == null
                || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), presented.getBytes(StandardCharsets.UTF_8))) {
            throw new IamException(401, "INTERNAL_AUTH_FAILED", "内部调用身份无效", traceId, false);
        }
    }

    @Transactional
    public Map<String, Object> adminCreateTenant(String authorization, IamDtos.CreateTenantRequest req, String traceId) {
        Map<String, Object> admin = requireAdmin(authorization, traceId);
        if (req == null || req.tenantId() == null || !ID.matcher(req.tenantId()).matches() || !TENANT_TYPES.contains(req.tenantType())
                || req.displayName() == null || req.displayName().isBlank() || req.displayName().length() > 120) {
            throw new IamException(400, "INVALID_REQUEST", "租户参数非法", traceId, false);
        }
        try {
            repo.insertTenant(req.tenantId(), req.tenantType(), req.displayName().trim());
        } catch (DataIntegrityViolationException e) {
            throw new IamException(409, "ALREADY_EXISTS", "租户已存在", traceId, false);
        }
        repo.audit((String) admin.get("principalId"), (String) admin.get("tenantId"), "ADMIN_CREATE_TENANT", "SUCCESS", traceId, "tenant=" + req.tenantId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantId", req.tenantId());
        out.put("created", true);
        return out;
    }

    @Transactional
    public Map<String, Object> adminCreatePrincipal(String authorization, IamDtos.CreatePrincipalRequest req, String traceId) {
        Map<String, Object> admin = requireAdmin(authorization, traceId);
        if (req == null || req.principalId() == null || !ID.matcher(req.principalId()).matches() || req.loginName() == null
                || !LOGIN.matcher(req.loginName()).matches() || req.password() == null || req.password().length() < 10 || req.password().length() > 128
                || req.tenantId() == null || !repo.tenantExists(req.tenantId()) || req.roles() == null || req.roles().isEmpty()
                || !ROLE_CODES.containsAll(req.roles())) {
            throw new IamException(400, "INVALID_REQUEST", "主体参数非法（口令至少 10 位、角色/租户必须合法）", traceId, false);
        }
        String hash = encoder.encode(req.password());
        try {
            repo.insertPrincipal(req.principalId(), req.loginName(), hash, req.tenantId());
            for (String role : new LinkedHashSet<>(req.roles())) {
                repo.insertRole(req.principalId(), role);
            }
        } catch (DataIntegrityViolationException e) {
            throw new IamException(409, "ALREADY_EXISTS", "主体或角色已存在", traceId, false);
        }
        repo.audit((String) admin.get("principalId"), (String) admin.get("tenantId"), "ADMIN_CREATE_PRINCIPAL", "SUCCESS", traceId,
                "principal=" + req.principalId() + ";tenant=" + req.tenantId() + ";roles=" + String.join(",", req.roles()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("principalId", req.principalId());
        out.put("created", true);
        return out;
    }

    @Transactional
    public Map<String, Object> adminAddGrant(String authorization, String principalId, IamDtos.GrantRequest req, String traceId) {
        Map<String, Object> admin = requireAdmin(authorization, traceId);
        validateGrant(principalId, req, traceId);
        if (repo.findPrincipalById(principalId) == null) {
            throw new IamException(404, "PRINCIPAL_NOT_FOUND", "主体不存在", traceId, false);
        }
        try {
            repo.insertGrant(principalId, req.resourceType(), req.resourceId());
        } catch (DataIntegrityViolationException e) {
            throw new IamException(409, "ALREADY_EXISTS", "授权已存在", traceId, false);
        }
        repo.audit((String) admin.get("principalId"), (String) admin.get("tenantId"), "ADMIN_GRANT_ADDED", "SUCCESS", traceId,
                "principal=" + principalId + ";" + req.resourceType() + "=" + req.resourceId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("principalId", principalId);
        out.put("granted", true);
        return out;
    }

    @Transactional
    public Map<String, Object> adminRevokeGrant(String authorization, String principalId, IamDtos.GrantRequest req, String traceId) {
        Map<String, Object> admin = requireAdmin(authorization, traceId);
        validateGrant(principalId, req, traceId);
        int deleted = repo.deleteGrant(principalId, req.resourceType(), req.resourceId());
        if (deleted == 0) {
            throw new IamException(404, "GRANT_NOT_FOUND", "授权不存在", traceId, false);
        }
        repo.bumpAuthzVersion(principalId);
        repo.audit((String) admin.get("principalId"), (String) admin.get("tenantId"), "ADMIN_GRANT_REVOKED", "SUCCESS", traceId,
                "principal=" + principalId + ";" + req.resourceType() + "=" + req.resourceId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("principalId", principalId);
        out.put("revoked", true);
        return out;
    }

    @Transactional
    public Map<String, Object> adminRevokePrincipal(String authorization, String principalId, String traceId) {
        Map<String, Object> admin = requireAdmin(authorization, traceId);
        if (principalId == null || !ID.matcher(principalId).matches()) {
            throw new IamException(400, "INVALID_REQUEST", "主体标识非法", traceId, false);
        }
        int updated = repo.revokePrincipal(principalId);
        if (updated == 0) {
            throw new IamException(404, "PRINCIPAL_NOT_FOUND", "主体不存在", traceId, false);
        }
        repo.audit((String) admin.get("principalId"), (String) admin.get("tenantId"), "ADMIN_PRINCIPAL_REVOKED", "SUCCESS", traceId, "principal=" + principalId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("principalId", principalId);
        out.put("revoked", true);
        return out;
    }

    private void validateGrant(String principalId, IamDtos.GrantRequest req, String traceId) {
        if (principalId == null || !ID.matcher(principalId).matches() || req == null || req.resourceType() == null
                || !GRANT_TYPES.contains(req.resourceType()) || req.resourceId() == null || !ID.matcher(req.resourceId()).matches()) {
            throw new IamException(400, "INVALID_REQUEST", "授权参数非法", traceId, false);
        }
    }

    /** 管理员接口：令牌有效（签名/签发者/受众/有效期）且数据库当前状态为 ACTIVE、版本一致、角色包含 ADMIN。 */
    private Map<String, Object> requireAdmin(String authorization, String traceId) {
        requireConfigured(traceId);
        String token = bearer(authorization);
        if (token == null) {
            throw new IamException(401, "UNAUTHENTICATED", "缺少 Bearer 令牌", traceId, false);
        }
        PrincipalClaims claims;
        try {
            claims = TokenCodec.verify(token, props.getJwtSecret(), props.getIssuer(), "bank-iam", Instant.now().getEpochSecond());
        } catch (TokenException e) {
            throw new IamException(401, "UNAUTHENTICATED", "令牌无效: " + e.getCode(), traceId, false);
        }
        Map<String, Object> p = repo.findPrincipalById(claims.sub());
        if (p == null || !"ACTIVE".equals(p.get("status")) || ((Number) p.get("authzVersion")).longValue() != claims.authzVersion()) {
            throw new IamException(401, "TOKEN_REVOKED", "主体已撤销或授权版本已变化，请重新登录", traceId, false);
        }
        if (!repo.rolesOf(claims.sub()).contains("ADMIN")) {
            // 拒绝审计必须独立事务提交：管理接口方法带 @Transactional，随后的 403 异常会回滚主事务
            String deniedPrincipal = claims.sub();
            String deniedTenant = (String) p.get("tenantId");
            requiresNew.executeWithoutResult(status -> repo.audit(deniedPrincipal, deniedTenant, "ADMIN_ACCESS", "DENIED", traceId, "role missing ADMIN"));
            throw new IamException(403, "ACCESS_DENIED", "需要系统管理员角色", traceId, false);
        }
        return p;
    }

    private void requireConfigured(String traceId) {
        String secret = props.getJwtSecret();
        String internal = props.getInternalSecret();
        if (secret == null || secret.length() < 16 || internal == null || internal.length() < 16) {
            throw new IamException(503, "AUTH_NOT_CONFIGURED", "身份服务密钥未配置（需部署环境提供）", traceId, false);
        }
    }

    public static String bearer(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return null;
        }
        String token = authorization.substring(7).trim();
        return token.isEmpty() ? null : token;
    }

    public static String resolveTrace(String header) {
        return header != null && Pattern.matches("[A-Za-z0-9._-]{1,64}", header) ? header : UUID.randomUUID().toString();
    }
}
