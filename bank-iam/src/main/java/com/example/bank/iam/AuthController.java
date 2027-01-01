package com.example.bank.iam;

import com.example.bank.contracts.AuthHeaders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 登录入口（经网关 /v1/auth/login 暴露，无令牌即可访问；失败记录脱敏审计）。 */
@RestController
public class AuthController {

    private final IamService service;

    public AuthController(IamService service) {
        this.service = service;
    }

    @PostMapping("/v1/auth/login")
    public Map<String, Object> login(@RequestHeader(value = AuthHeaders.TRACE_ID, required = false) String traceHeader,
                                     @RequestBody(required = false) IamDtos.LoginRequest req) {
        return service.login(req, IamService.resolveTrace(traceHeader));
    }
}
