package com.example.bank.ledger.auth;

import com.example.bank.ledger.repository.AccountMapper;
import com.example.bank.ledger.repository.CashSlipMapper;
import com.example.bank.ledger.repository.FundHoldMapper;
import com.example.bank.ledger.repository.TellerTillMapper;
import com.example.bank.ledger.repository.TillSessionMapper;
import com.example.bank.ledger.service.AuditService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * 仅在 bank.auth.enforce=true（默认）时注册鉴权适配过滤器；test profile 显式 enforce=false 时保留历史账务回归。
 * 启用时所有 /v1/** 请求必须携带有效令牌并通过 IAM introspection 与本地资源授权，无法直连绕过。
 */
@Configuration
@EnableConfigurationProperties(LedgerAuthProperties.class)
public class LedgerAuthConfiguration {

    @Bean
    public FilterRegistrationBean<LedgerAuthFilter> ledgerAuthFilterRegistration(
            LedgerAuthProperties props, ObjectMapper mapper, AccountMapper accountMapper, TellerTillMapper tillMapper,
            TillSessionMapper sessionMapper, CashSlipMapper slipMapper, FundHoldMapper holdMapper, AuditService auditService) {
        LedgerAuthFilter filter = new LedgerAuthFilter(props, mapper, accountMapper, tillMapper, sessionMapper,
                slipMapper, holdMapper, auditService);
        FilterRegistrationBean<LedgerAuthFilter> registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns("/*");
        registration.setName("ledgerAuthFilter");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        registration.setEnabled(props.isEnforce());
        return registration;
    }
}
