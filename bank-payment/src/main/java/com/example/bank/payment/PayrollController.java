package com.example.bank.payment;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

/** A06 API: 202 means accepted; it never means paid. */
@RestController
@RequestMapping("/v1/payroll-batches")
public class PayrollController {
    private final PayrollService service;

    public PayrollController(PayrollService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<PayrollDtos.PayrollBatchResponse> accept(HttpServletRequest request) {
        PayrollIdentity identity = identity(request);
        byte[] body;
        try {
            body = request.getInputStream().readAllBytes();
        } catch (IOException e) {
            throw new PaymentException(400, "INVALID_REQUEST", "请求体读取失败", false);
        }
        PayrollDtos.PayrollBatchResponse result = service.accept(body, identity,
                stringAttribute(request, PayrollAuthFilter.TOKEN_ATTR),
                stringAttribute(request, PayrollAuthFilter.TRACE_ATTR));
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(result);
    }

    @GetMapping("/{batchNo}")
    public PayrollDtos.PayrollBatchResponse getBatch(@PathVariable("batchNo") String batchNo,
                                                     HttpServletRequest request) {
        return service.getBatch(identity(request).tenantId(), batchNo);
    }

    @GetMapping("/{batchNo}/items")
    public PayrollDtos.PayrollItemsResponse getItems(@PathVariable("batchNo") String batchNo,
                                                     @RequestParam(value = "cursor", required = false) String cursor,
                                                     @RequestParam(value = "limit", required = false) Integer limit,
                                                     @RequestParam(value = "status", required = false) String status,
                                                     HttpServletRequest request) {
        return service.getItems(identity(request).tenantId(), batchNo, cursor, limit, status);
    }

    private static PayrollIdentity identity(HttpServletRequest request) {
        Object value = request.getAttribute(PayrollAuthFilter.IDENTITY_ATTR);
        if (value instanceof PayrollIdentity identity) return identity;
        throw new PaymentException(401, "UNAUTHENTICATED", "缺少经校验的可信身份", false);
    }

    private static String stringAttribute(HttpServletRequest request, String name) {
        Object value = request.getAttribute(name);
        return value == null ? null : value.toString();
    }
}
