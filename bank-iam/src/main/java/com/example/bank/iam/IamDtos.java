package com.example.bank.iam;

import java.util.List;

/** IAM HTTP 请求体（合成数据；口令只在登录/管理员创建请求中出现，绝不写入审计或日志）。 */
public final class IamDtos {

    private IamDtos() {
    }

    public record LoginRequest(String username, String password) {
    }

    public record IntrospectRequest(String token) {
    }

    public record CreateTenantRequest(String tenantId, String tenantType, String displayName) {
    }

    public record CreatePrincipalRequest(String principalId, String loginName, String password, String tenantId, List<String> roles) {
    }

    public record GrantRequest(String resourceType, String resourceId) {
    }
}
