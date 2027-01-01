package com.example.bank.iam;

import com.example.bank.contracts.AuthHeaders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 内部授权 introspection（仅回环内部调用，需要服务间内部密钥）。gateway 与 ledger 每次请求用它确认令牌未撤销、
 * 授权版本一致并取得当前角色/客户/账户授权。
 */
@RestController
public class InternalAuthController {

    private final IamService service;

    public InternalAuthController(IamService service) {
        this.service = service;
    }

    @PostMapping("/internal/v1/authz/introspect")
    public Map<String, Object> introspect(@RequestHeader(value = AuthHeaders.INTERNAL_TOKEN, required = false) String internalToken,
                                          @RequestHeader(value = AuthHeaders.TRACE_ID, required = false) String traceHeader,
                                          @RequestBody(required = false) IamDtos.IntrospectRequest req) {
        String trace = IamService.resolveTrace(traceHeader);
        service.requireInternalSecret(internalToken, trace);
        if (req == null || req.token() == null || req.token().isBlank()) {
            throw new IamException(400, "INVALID_REQUEST", "token 不能为空", trace, false);
        }
        return service.introspect(req.token(), trace);
    }
}
