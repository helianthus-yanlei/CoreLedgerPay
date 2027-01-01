package com.example.bank.contracts;

import java.util.Set;

/**
 * A04 短期访问令牌载荷（HS256 紧凑令牌）。aud 为允许使用该令牌的服务受众集合；
 * roles/customerIds/accountIds/authzVersion 仅作为签发时快照，服务端每次请求仍通过 IAM introspection 获取当前授权状态。
 */
public record PrincipalClaims(String sub, String tenantId, String principalType, Set<String> roles,
                              Set<String> customerIds, Set<String> accountIds, String jti, long authzVersion,
                              long iat, long exp, String iss, Set<String> aud) {
}
