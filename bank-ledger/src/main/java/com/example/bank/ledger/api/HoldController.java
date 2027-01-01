package com.example.bank.ledger.api;

import com.example.bank.ledger.api.dto.HoldDtos.CreateHoldRequest;
import com.example.bank.ledger.api.dto.HoldDtos.HoldResponse;
import com.example.bank.ledger.api.dto.HoldDtos.ReleaseHoldRequest;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.service.HoldService;
import com.example.bank.ledger.support.RequestIds;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** A02 人工冻结与解冻（/v1/holds）。 */
@RestController
@RequestMapping("/v1/holds")
public class HoldController {

    private final HoldService holdService;

    public HoldController(HoldService holdService) {
        this.holdService = holdService;
    }

    @PostMapping
    public HoldResponse createHold(
            @RequestHeader(value = "X-Client-Id", required = false) String clientIdHeader,
            @RequestHeader(value = "X-Trace-Id", required = false) String traceIdHeader,
            @RequestBody(required = false) CreateHoldRequest request) {
        if (request == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String traceId = RequestIds.resolveTraceId(traceIdHeader);
        String clientId = RequestIds.resolveClientId(clientIdHeader, request.holdNo());
        return holdService.createHold(request, clientId, traceId);
    }

    @PostMapping("/{holdNo}/releases")
    public HoldResponse releaseHold(@PathVariable("holdNo") String holdNo,
                                    @RequestHeader(value = "X-Client-Id", required = false) String clientIdHeader,
                                    @RequestHeader(value = "X-Trace-Id", required = false) String traceIdHeader,
                                    @RequestBody(required = false) ReleaseHoldRequest request) {
        if (request == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String traceId = RequestIds.resolveTraceId(traceIdHeader);
        String clientId = RequestIds.resolveClientId(clientIdHeader, request.requestNo());
        return holdService.releaseHold(holdNo, request, clientId, traceId);
    }

    @GetMapping("/{holdNo}")
    public HoldResponse getHold(@PathVariable("holdNo") String holdNo) {
        return holdService.getHold(holdNo);
    }
}
