package com.example.bank.gateway;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 网关令牌校验配置（签名/签发者/受众校验；密钥只来自环境变量，空值 fail-closed）。 */
@ConfigurationProperties(prefix = "bank.auth")
public class GatewayAuthProperties {
    private String issuer = "bank-iam";
    private String audience = "bank-gateway";
    private String jwtSecret = "";
    private String internalSecret = "";
    private String introspectPath = "/internal/v1/authz/introspect";

    public String getIssuer() { return issuer; }
    public void setIssuer(String issuer) { this.issuer = issuer; }
    public String getAudience() { return audience; }
    public void setAudience(String audience) { this.audience = audience; }
    public String getJwtSecret() { return jwtSecret; }
    public void setJwtSecret(String jwtSecret) { this.jwtSecret = jwtSecret; }
    public String getInternalSecret() { return internalSecret; }
    public void setInternalSecret(String internalSecret) { this.internalSecret = internalSecret; }
    public String getIntrospectPath() { return introspectPath; }
    public void setIntrospectPath(String introspectPath) { this.introspectPath = introspectPath; }
}
