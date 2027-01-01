package com.example.bank.iam;

import com.example.bank.contracts.AuthHeaders;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 系统管理员维护身份、租户、角色与授权（仅 ADMIN 角色；管理员无 ledger 资金操作权）。 */
@RestController
@RequestMapping("/v1/admin")
public class AdminController {

    private final IamService service;

    public AdminController(IamService service) {
        this.service = service;
    }

    @PostMapping("/tenants")
    public Map<String, Object> createTenant(@RequestHeader(value = AuthHeaders.AUTHORIZATION, required = false) String authorization,
                                            @RequestHeader(value = AuthHeaders.TRACE_ID, required = false) String traceHeader,
                                            @RequestBody(required = false) IamDtos.CreateTenantRequest req) {
        return service.adminCreateTenant(authorization, req, IamService.resolveTrace(traceHeader));
    }

    @PostMapping("/principals")
    public Map<String, Object> createPrincipal(@RequestHeader(value = AuthHeaders.AUTHORIZATION, required = false) String authorization,
                                               @RequestHeader(value = AuthHeaders.TRACE_ID, required = false) String traceHeader,
                                               @RequestBody(required = false) IamDtos.CreatePrincipalRequest req) {
        return service.adminCreatePrincipal(authorization, req, IamService.resolveTrace(traceHeader));
    }

    @PostMapping("/principals/{principalId}/grants")
    public Map<String, Object> addGrant(@RequestHeader(value = AuthHeaders.AUTHORIZATION, required = false) String authorization,
                                        @RequestHeader(value = AuthHeaders.TRACE_ID, required = false) String traceHeader,
                                        @PathVariable("principalId") String principalId,
                                        @RequestBody(required = false) IamDtos.GrantRequest req) {
        return service.adminAddGrant(authorization, principalId, req, IamService.resolveTrace(traceHeader));
    }

    @PostMapping("/principals/{principalId}/grants/revoke")
    public Map<String, Object> revokeGrant(@RequestHeader(value = AuthHeaders.AUTHORIZATION, required = false) String authorization,
                                           @RequestHeader(value = AuthHeaders.TRACE_ID, required = false) String traceHeader,
                                           @PathVariable("principalId") String principalId,
                                           @RequestBody(required = false) IamDtos.GrantRequest req) {
        return service.adminRevokeGrant(authorization, principalId, req, IamService.resolveTrace(traceHeader));
    }

    @PostMapping("/principals/{principalId}/revoke")
    public Map<String, Object> revokePrincipal(@RequestHeader(value = AuthHeaders.AUTHORIZATION, required = false) String authorization,
                                               @RequestHeader(value = AuthHeaders.TRACE_ID, required = false) String traceHeader,
                                               @PathVariable("principalId") String principalId) {
        return service.adminRevokePrincipal(authorization, principalId, IamService.resolveTrace(traceHeader));
    }
}
