package com.example.bank.ledger.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** A04 ledger 鉴权配置。enforce 默认 true（正常运行必须鉴权）；密钥只来自环境变量，空值 fail-closed。 */
@ConfigurationProperties(prefix = "bank.auth")
public class LedgerAuthProperties {
    private boolean enforce = true;
    private String issuer = "bank-iam";
    private String audience = "bank-ledger";
    private String jwtSecret = "";
    private String internalSecret = "";
    private String introspectUrl = "http://127.0.0.1:18081/internal/v1/authz/introspect";

    public boolean isEnforce() { return enforce; }
    public void setEnforce(boolean enforce) { this.enforce = enforce; }
    public String getIssuer() { return issuer; }
    public void setIssuer(String issuer) { this.issuer = issuer; }
    public String getAudience() { return audience; }
    public void setAudience(String audience) { this.audience = audience; }
    public String getJwtSecret() { return jwtSecret; }
    public void setJwtSecret(String jwtSecret) { this.jwtSecret = jwtSecret; }
    public String getInternalSecret() { return internalSecret; }
    public void setInternalSecret(String internalSecret) { this.internalSecret = internalSecret; }
    public String getIntrospectUrl() { return introspectUrl; }
    public void setIntrospectUrl(String introspectUrl) { this.introspectUrl = introspectUrl; }
}
