package com.example.bank.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** A06 payment payroll beans. The upstream JSON adapter has no hidden state and is safe to share. */
@Configuration
@EnableConfigurationProperties(PayrollProperties.class)
public class PayrollConfiguration {
    @Bean
    public UpstreamPayrollAdapter upstreamPayrollAdapter() {
        return new UpstreamPayrollAdapter();
    }
}
