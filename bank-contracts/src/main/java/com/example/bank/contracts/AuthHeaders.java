package com.example.bank.contracts;

/** A04 跨服务身份边界协议：HTTP 头名与可信身份头约定。 */
public final class AuthHeaders {

    private AuthHeaders() {
    }

    public static final String AUTHORIZATION = "Authorization";
    public static final String BEARER_PREFIX = "Bearer ";
    public static final String TRACE_ID = "X-Trace-Id";
    public static final String CLIENT_ID = "X-Client-Id";
    public static final String TENANT_ID = "X-Tenant-Id";
    public static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    public static final String INTERNAL_TOKEN = "X-Internal-Token";

    /** 网关/服务之间使用的内部身份头前缀：任何外部请求携带的该前缀头必须被网关清除，下游也必须忽略并自行从令牌推导。 */
    public static final String TRUSTED_PREFIX = "X-Auth-";
    public static final String AUTH_SUBJECT = TRUSTED_PREFIX + "Subject";
    public static final String AUTH_TENANT = TRUSTED_PREFIX + "Tenant";
    public static final String AUTH_ROLES = TRUSTED_PREFIX + "Roles";
    public static final String AUTH_CUSTOMER_IDS = TRUSTED_PREFIX + "Customer-Ids";
    public static final String AUTH_ACCOUNT_IDS = TRUSTED_PREFIX + "Account-Ids";
    public static final String AUTH_JTI = TRUSTED_PREFIX + "Jti";
    public static final String AUTH_AUTHZ_VERSION = TRUSTED_PREFIX + "Authz-Version";

    public static boolean isUntrustedIdentityHeader(String headerName) {
        String lower = headerName.toLowerCase();
        return lower.startsWith("x-auth-") || lower.equals("x-client-id") || lower.equals("x-tenant-id")
                || lower.equals("x-internal-token") || lower.startsWith("x-forwarded-");
    }
}
