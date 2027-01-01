package com.example.bank.ledger.api;

import com.example.bank.ledger.api.dto.CashDtos.CashSlipRequest;
import com.example.bank.ledger.api.dto.CashDtos.CashSlipResponse;
import com.example.bank.ledger.api.dto.CashDtos.DeliveryConfirmRequest;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.service.CashService;
import com.example.bank.ledger.support.RequestIds;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** A02 柜面现金存取、交付确认与单据查询。不提供任何通用记账/改余额接口。 */
@RestController
public class CashController {

    private final CashService cashService;

    public CashController(CashService cashService) {
        this.cashService = cashService;
    }

    @PostMapping("/v1/cash-deposits")
    public CashSlipResponse deposit(
            @RequestHeader(value = "X-Client-Id", required = false) String clientIdHeader,
            @RequestHeader(value = "X-Trace-Id", required = false) String traceIdHeader,
            @RequestBody(required = false) CashSlipRequest request) {
        if (request == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String traceId = RequestIds.resolveTraceId(traceIdHeader);
        String clientId = RequestIds.resolveClientId(clientIdHeader, request.slipNo());
        return cashService.deposit(request, clientId, traceId);
    }

    @PostMapping("/v1/cash-withdrawals")
    public CashSlipResponse withdraw(
            @RequestHeader(value = "X-Client-Id", required = false) String clientIdHeader,
            @RequestHeader(value = "X-Trace-Id", required = false) String traceIdHeader,
            @RequestBody(required = false) CashSlipRequest request) {
        if (request == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String traceId = RequestIds.resolveTraceId(traceIdHeader);
        String clientId = RequestIds.resolveClientId(clientIdHeader, request.slipNo());
        return cashService.withdraw(request, clientId, traceId);
    }

    @PostMapping("/v1/cash-withdrawals/{slipNo}/delivery")
    public CashSlipResponse confirmDelivery(@PathVariable("slipNo") String slipNo,
                                            @RequestHeader(value = "X-Client-Id", required = false) String clientIdHeader,
                                            @RequestHeader(value = "X-Trace-Id", required = false) String traceIdHeader,
                                            @RequestBody(required = false) DeliveryConfirmRequest request) {
        if (request == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String traceId = RequestIds.resolveTraceId(traceIdHeader);
        String clientId = RequestIds.resolveClientId(clientIdHeader, request.requestNo());
        return cashService.confirmDelivery(slipNo, request, clientId, traceId);
    }

    @GetMapping("/v1/cash-withdrawals/{slipNo}")
    public CashSlipResponse getWithdrawal(@PathVariable("slipNo") String slipNo,
                                          @RequestHeader(value = "X-Client-Id", required = false) String clientIdHeader) {
        String clientId = RequestIds.resolveClientId(clientIdHeader, null);
        return cashService.getWithdrawalSlip(slipNo, clientId);
    }
}
