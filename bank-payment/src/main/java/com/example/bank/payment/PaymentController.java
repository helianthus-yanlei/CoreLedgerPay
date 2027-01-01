package com.example.bank.payment;

import com.example.bank.payment.PaymentDtos.PaymentRequest;
import com.example.bank.payment.PaymentDtos.PaymentResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** A05 本地模拟支付接口（独立运行；gateway/IAM 路由与 A06 代发编排不在本轮接入）。只返回脱敏结果。 */
@RestController
@RequestMapping("/v1/payments")
public class PaymentController {

    private final PaymentAdapterService service;

    public PaymentController(PaymentAdapterService service) {
        this.service = service;
    }

    @PostMapping
    public PaymentResult pay(@RequestBody(required = false) PaymentRequest request) {
        return service.pay(request);
    }

    @GetMapping("/{channelRequestNo}")
    public PaymentResult query(@PathVariable("channelRequestNo") String channelRequestNo) {
        return service.query(channelRequestNo);
    }
}
