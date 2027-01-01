package com.example.bank.gateway;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 路由：登录/管理 → IAM；A06 代发 → payment；其余 /v1/** → ledger。所有请求都经过 GatewaySecurityFilter。 */
@Configuration
@EnableConfigurationProperties({GatewayProperties.class, GatewayAuthProperties.class})
public class GatewayRoutesConfig {

    @Bean
    public RouteLocator bankRoutes(RouteLocatorBuilder builder, GatewayProperties props) {
        return builder.routes()
                .route("iam", r -> r.path("/v1/auth/**", "/v1/admin/**").uri(props.getIamUri()))
                .route("payment", r -> r.path("/v1/payroll-batches", "/v1/payroll-batches/**")
                        .uri(props.getPaymentUri()))
                .route("ledger", r -> r.path("/v1/**").uri(props.getLedgerUri()))
                .build();
    }
}
