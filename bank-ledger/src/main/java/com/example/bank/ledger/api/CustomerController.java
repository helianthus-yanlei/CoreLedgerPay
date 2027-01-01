package com.example.bank.ledger.api;

import com.example.bank.ledger.api.dto.CustomerResponse;
import com.example.bank.ledger.api.dto.OpenCustomerRequest;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.service.CustomerService;
import com.example.bank.ledger.service.command.OpenCustomerCommand;
import com.example.bank.ledger.support.RequestIds;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 客户建档与查询（A01 只提供开户与查户）。 */
@RestController
@RequestMapping("/v1/customers")
public class CustomerController {

    private final CustomerService customerService;

    public CustomerController(CustomerService customerService) {
        this.customerService = customerService;
    }

    @PostMapping
    public CustomerResponse openCustomer(
            @RequestHeader(value = "X-Client-Id", required = false) String clientIdHeader,
            @RequestHeader(value = "X-Trace-Id", required = false) String traceIdHeader,
            @RequestBody(required = false) OpenCustomerRequest request) {
        if (request == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String traceId = RequestIds.resolveTraceId(traceIdHeader);
        String clientId = RequestIds.resolveClientId(clientIdHeader, request.requestNo());
        return customerService.openCustomer(new OpenCustomerCommand(
                clientId, request.customerType(), request.credentialRef(), request.requestNo(), traceId));
    }

    @GetMapping("/{customerId}")
    public CustomerResponse getCustomer(@PathVariable("customerId") String customerId) {
        return customerService.getCustomer(customerId);
    }
}
