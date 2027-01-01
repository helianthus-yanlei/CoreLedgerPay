package com.example.bank.payment;

import java.util.Set;

/** Identity derived only from verified token + live IAM introspection; never from X-Auth-* headers. */
public record PayrollIdentity(String principalId, String tenantId, Set<String> roles, Set<String> accountIds) {
    public boolean hasRole(String role) {
        return roles != null && roles.contains(role);
    }

    public boolean hasAccount(String accountId) {
        if (accountId == null || accountIds == null) return false;
        for (String value : accountIds) {
            if (value.equalsIgnoreCase(accountId)) return true;
        }
        return false;
    }
}
