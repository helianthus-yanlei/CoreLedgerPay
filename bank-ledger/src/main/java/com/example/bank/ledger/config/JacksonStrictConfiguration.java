package com.example.bank.ledger.config;

import com.fasterxml.jackson.core.JsonParser;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * A02-R1：JSON 请求体启用重复字段检测（同一对象内同名字段多次出现即解析失败 → 400），
 * 避免“后者覆盖前者”的歧义输入被静默接受。
 */
@Configuration
public class JacksonStrictConfiguration {

    @Bean
    public Jackson2ObjectMapperBuilderCustomizer strictDuplicateFieldDetection() {
        return builder -> builder.featuresToEnable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }
}
