package com.example.bank.channelmock;

import com.example.bank.channelmock.ChannelDtos.EnvelopeWire;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** A05 模拟渠道内部报文接口（仅本机 HTTPS；独立运行，gateway/IAM 路由不在本轮接入）。 */
@RestController
public class ChannelController {

    private static final Pattern TRACE = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private final ChannelAdapterService service;

    public ChannelController(ChannelAdapterService service) {
        this.service = service;
    }

    @PostMapping("/internal/v1/channel/payments")
    public Map<String, String> pay(@RequestBody(required = false) EnvelopeWire wire, HttpServletRequest request) {
        String envelope = requireEnvelope(wire);
        return Map.of("envelope", service.processPayment(envelope, trace(request)));
    }

    @PostMapping("/internal/v1/channel/payments/{channelRequestNo}/query")
    public Map<String, String> query(@PathVariable("channelRequestNo") String channelRequestNo,
                                     @RequestBody(required = false) EnvelopeWire wire, HttpServletRequest request) {
        String envelope = requireEnvelope(wire);
        return Map.of("envelope", service.query(channelRequestNo, envelope, trace(request)));
    }

    private String requireEnvelope(EnvelopeWire wire) {
        if (wire == null || wire.envelope() == null || wire.envelope().isBlank() || wire.envelope().length() > 2_000_000) {
            throw new ChannelException(400, "INVALID_REQUEST", "缺少签封报文", false);
        }
        return wire.envelope();
    }

    private String trace(HttpServletRequest request) {
        String h = request.getHeader("X-Trace-Id");
        return h != null && TRACE.matcher(h).matches() ? h : UUID.randomUUID().toString();
    }
}
