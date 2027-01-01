package com.example.bank.iam;

import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/** IAM 自有 schema 的 JDBC 访问（不与 ledger 共表）。 */
@Repository
public class IamRepository {

    private final JdbcTemplate jdbc;

    public IamRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> findPrincipalByLogin(String loginName) {
        try {
            return jdbc.queryForMap("SELECT principal_id AS principalId, login_name AS loginName, password_hash AS passwordHash, "
                    + "tenant_id AS tenantId, status, authz_version AS authzVersion FROM iam_principal WHERE login_name = ?", loginName);
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }

    public Map<String, Object> findPrincipalById(String principalId) {
        try {
            return jdbc.queryForMap("SELECT principal_id AS principalId, login_name AS loginName, tenant_id AS tenantId, status, "
                    + "authz_version AS authzVersion FROM iam_principal WHERE principal_id = ?", principalId);
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }

    public List<String> rolesOf(String principalId) {
        return jdbc.queryForList("SELECT role_code FROM iam_role WHERE principal_id = ? ORDER BY role_code", String.class, principalId);
    }

    public List<Map<String, Object>> grantsOf(String principalId) {
        return jdbc.queryForList("SELECT resource_type AS resourceType, resource_id AS resourceId FROM iam_grant WHERE principal_id = ? ORDER BY resource_type, resource_id", principalId);
    }

    public boolean tenantExists(String tenantId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM iam_tenant WHERE tenant_id = ?", Integer.class, tenantId);
        return n != null && n > 0;
    }

    public void insertTenant(String tenantId, String tenantType, String displayName) {
        jdbc.update("INSERT INTO iam_tenant (tenant_id, tenant_type, display_name, status, created_at) VALUES (?, ?, ?, 'ACTIVE', UTC_TIMESTAMP(3))",
                tenantId, tenantType, displayName);
    }

    public void insertPrincipal(String principalId, String loginName, String passwordHash, String tenantId) {
        jdbc.update("INSERT INTO iam_principal (principal_id, login_name, password_hash, tenant_id, principal_type, status, authz_version, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, 'USER', 'ACTIVE', 0, UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))", principalId, loginName, passwordHash, tenantId);
    }

    public void insertRole(String principalId, String roleCode) {
        jdbc.update("INSERT INTO iam_role (principal_id, role_code) VALUES (?, ?)", principalId, roleCode);
    }

    public void insertGrant(String principalId, String resourceType, String resourceId) {
        jdbc.update("INSERT INTO iam_grant (principal_id, resource_type, resource_id, created_at) VALUES (?, ?, ?, UTC_TIMESTAMP(3))", principalId, resourceType, resourceId);
    }

    public int deleteGrant(String principalId, String resourceType, String resourceId) {
        return jdbc.update("DELETE FROM iam_grant WHERE principal_id = ? AND resource_type = ? AND resource_id = ?", principalId, resourceType, resourceId);
    }

    public int revokePrincipal(String principalId) {
        return jdbc.update("UPDATE iam_principal SET status = 'REVOKED', authz_version = authz_version + 1, updated_at = UTC_TIMESTAMP(3) WHERE principal_id = ?", principalId);
    }

    public int bumpAuthzVersion(String principalId) {
        return jdbc.update("UPDATE iam_principal SET authz_version = authz_version + 1, updated_at = UTC_TIMESTAMP(3) WHERE principal_id = ?", principalId);
    }

    public void audit(String principalId, String tenantId, String action, String outcome, String traceId, String detail) {
        String safe = detail == null ? null : (detail.length() > 250 ? detail.substring(0, 250) : detail);
        jdbc.update("INSERT INTO iam_auth_audit (principal_id, tenant_id, action, outcome, trace_id, detail, created_at) VALUES (?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(3))",
                principalId, tenantId, action, outcome, traceId, safe);
    }
}
