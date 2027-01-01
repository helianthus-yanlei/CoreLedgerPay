package com.example.bank.gateway;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 网关路由/限流/防重放配置（环境变量覆盖；均为回环内部地址与合成参数）。 */
@ConfigurationProperties(prefix = "bank.gateway")
public class GatewayProperties {
    private String iamUri = "http://127.0.0.1:18081";
    private String ledgerUri = "http://127.0.0.1:18082";
    private String paymentUri = "http://127.0.0.1:18083";
    private long rateLimit = 60;
    private long windowSeconds = 10;
    private long replayTtlSeconds = 600;

    public String getIamUri() { return iamUri; }
    public void setIamUri(String iamUri) { this.iamUri = iamUri; }
    public String getLedgerUri() { return ledgerUri; }
    public void setLedgerUri(String ledgerUri) { this.ledgerUri = ledgerUri; }
    public String getPaymentUri() { return paymentUri; }
    public void setPaymentUri(String paymentUri) { this.paymentUri = paymentUri; }
    public long getRateLimit() { return rateLimit; }
    public void setRateLimit(long rateLimit) { this.rateLimit = rateLimit; }
    public long getWindowSeconds() { return windowSeconds; }
    public void setWindowSeconds(long windowSeconds) { this.windowSeconds = windowSeconds; }
    public long getReplayTtlSeconds() { return replayTtlSeconds; }
    public void setReplayTtlSeconds(long replayTtlSeconds) { this.replayTtlSeconds = replayTtlSeconds; }
}
