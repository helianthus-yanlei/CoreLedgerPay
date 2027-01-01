package com.example.bank.ledger.api;

import com.example.bank.ledger.api.dto.TellerDtos.CloseSessionRequest;
import com.example.bank.ledger.api.dto.TellerDtos.CloseSessionResponse;
import com.example.bank.ledger.api.dto.TellerDtos.CreateTillRequest;
import com.example.bank.ledger.api.dto.TellerDtos.OpenSessionRequest;
import com.example.bank.ledger.api.dto.TellerDtos.SessionResponse;
import com.example.bank.ledger.api.dto.TellerDtos.TillResponse;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.service.TellerService;
import com.example.bank.ledger.support.RequestIds;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** A02 柜员钱箱与班次接口（/v1/tills）。tellerId 为本地合成身份，尚无真实鉴权（A04 接入）。 */
@RestController
@RequestMapping("/v1/tills")
public class TellerController {

    private final TellerService tellerService;

    public TellerController(TellerService tellerService) {
        this.tellerService = tellerService;
    }

    @PostMapping
    public TillResponse createTill(
            @RequestHeader(value = "X-Client-Id", required = false) String clientIdHeader,
            @RequestHeader(value = "X-Trace-Id", required = false) String traceIdHeader,
            @RequestBody(required = false) CreateTillRequest request) {
        if (request == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String traceId = RequestIds.resolveTraceId(traceIdHeader);
        String clientId = RequestIds.resolveClientId(clientIdHeader, request.requestNo());
        return tellerService.createTill(request, clientId, traceId);
    }

    @GetMapping("/{tillId}")
    public TillResponse getTill(@PathVariable("tillId") String tillId) {
        return tellerService.getTill(tillId);
    }

    @PostMapping("/{tillId}/sessions")
    public SessionResponse openSession(@PathVariable("tillId") String tillId,
                                       @RequestHeader(value = "X-Client-Id", required = false) String clientIdHeader,
                                       @RequestHeader(value = "X-Trace-Id", required = false) String traceIdHeader,
                                       @RequestBody(required = false) OpenSessionRequest request) {
        if (request == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String traceId = RequestIds.resolveTraceId(traceIdHeader);
        String clientId = RequestIds.resolveClientId(clientIdHeader, request.requestNo());
        return tellerService.openSession(tillId, request, clientId, traceId);
    }

    @PostMapping("/{tillId}/closures")
    public CloseSessionResponse closeSession(@PathVariable("tillId") String tillId,
                                             @RequestHeader(value = "X-Client-Id", required = false) String clientIdHeader,
                                             @RequestHeader(value = "X-Trace-Id", required = false) String traceIdHeader,
                                             @RequestBody(required = false) CloseSessionRequest request) {
        if (request == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String traceId = RequestIds.resolveTraceId(traceIdHeader);
        String clientId = RequestIds.resolveClientId(clientIdHeader, request.requestNo());
        return tellerService.closeSession(tillId, request, clientId, traceId);
    }
}
