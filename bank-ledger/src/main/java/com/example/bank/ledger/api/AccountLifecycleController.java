package com.example.bank.ledger.api;

import com.example.bank.ledger.api.dto.LifecycleDtos.ClosureRequest;
import com.example.bank.ledger.api.dto.LifecycleDtos.ClosureResponse;
import com.example.bank.ledger.api.dto.LifecycleDtos.RestrictionRequest;
import com.example.bank.ledger.api.dto.LifecycleDtos.RestrictionResponse;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.service.AccountLifecycleService;
import com.example.bank.ledger.support.RequestIds;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * A02 账户限制与销户。销户未完成（CLOSING：依赖未决或不可查）返回 202 Accepted，
 * 已完成（CLOSED）返回 200。
 */
@RestController
@RequestMapping("/v1/accounts")
public class AccountLifecycleController {

    private final AccountLifecycleService lifecycleService;

    public AccountLifecycleController(AccountLifecycleService lifecycleService) {
        this.lifecycleService = lifecycleService;
    }

    @PostMapping("/{accountId}/restrictions")
    public RestrictionResponse restrict(@PathVariable("accountId") String accountId,
                                        @RequestHeader(value = "X-Client-Id", required = false) String clientIdHeader,
                                        @RequestHeader(value = "X-Trace-Id", required = false) String traceIdHeader,
                                        @RequestBody(required = false) RestrictionRequest request) {
        if (request == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String traceId = RequestIds.resolveTraceId(traceIdHeader);
        String clientId = RequestIds.resolveClientId(clientIdHeader, request.requestNo());
        return lifecycleService.applyRestriction(accountId, request, clientId, traceId);
    }

    @PostMapping("/{accountId}/closures")
    public ResponseEntity<ClosureResponse> close(@PathVariable("accountId") String accountId,
                                                 @RequestHeader(value = "X-Client-Id", required = false) String clientIdHeader,
                                                 @RequestHeader(value = "X-Trace-Id", required = false) String traceIdHeader,
                                                 @RequestBody(required = false) ClosureRequest request) {
        if (request == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String traceId = RequestIds.resolveTraceId(traceIdHeader);
        String clientId = RequestIds.resolveClientId(clientIdHeader, request.requestNo());
        ClosureResponse response = lifecycleService.requestClosure(accountId, request, clientId, traceId);
        return ResponseEntity.status("CLOSED".equals(response.status()) ? 200 : 202).body(response);
    }
}
