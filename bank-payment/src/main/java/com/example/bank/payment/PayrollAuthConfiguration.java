package com.example.bank.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/** Registers payment's independent downstream auth when enforced (normal mode). */
@Configuration
@EnableConfigurationProperties(PayrollAuthProperties.class)
public class PayrollAuthConfiguration {
    @Bean
    public FilterRegistrationBean<PayrollAuthFilter> payrollAuthFilterRegistration(PayrollAuthProperties props,
                                                                                 ObjectMapper mapper) {
        FilterRegistrationBean<PayrollAuthFilter> registration = new FilterRegistrationBean<>(
                new PayrollAuthFilter(props, mapper));
        registration.addUrlPatterns("/*");
        registration.setName("payrollAuthFilter");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        registration.setEnabled(props.isEnforce());
        return registration;
    }
}
