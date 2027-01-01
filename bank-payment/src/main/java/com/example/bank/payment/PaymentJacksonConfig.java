package com.example.bank.payment;

import com.fasterxml.jackson.core.JsonParser;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** A05-R3 P0：请求体严格 JSON —— 同一对象重复字段直接解析失败（400 INVALID_REQUEST），不采用后者覆盖前者。 */
@Configuration
public class PaymentJacksonConfig {

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer paymentStrictJson() {
        return builder -> builder.featuresToEnable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }
}
