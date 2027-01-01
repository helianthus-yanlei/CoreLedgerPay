package com.example.bank.iam;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;

/** IAM 配置。密钥只来自环境变量，默认空值 => 接口 fail-closed（503 AUTH_NOT_CONFIGURED）。 */
@ConfigurationProperties(prefix = "bank.iam")
public class IamProperties {

    private String issuer = "bank-iam";
    private String jwtSecret = "";
    private String internalSecret = "";
    private String audience = "bank-gateway,bank-ledger,bank-iam";
    private long tokenTtlSeconds = 300;

    public Set<String> audiences() {
        return Arrays.stream(audience.split(",")).map(String::trim).filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    public String getIssuer() { return issuer; }
    public void setIssuer(String issuer) { this.issuer = issuer; }
    public String getJwtSecret() { return jwtSecret; }
    public void setJwtSecret(String jwtSecret) { this.jwtSecret = jwtSecret; }
    public String getInternalSecret() { return internalSecret; }
    public void setInternalSecret(String internalSecret) { this.internalSecret = internalSecret; }
    public String getAudience() { return audience; }
    public void setAudience(String audience) { this.audience = audience; }
    public long getTokenTtlSeconds() { return tokenTtlSeconds; }
    public void setTokenTtlSeconds(long tokenTtlSeconds) { this.tokenTtlSeconds = tokenTtlSeconds; }
}
