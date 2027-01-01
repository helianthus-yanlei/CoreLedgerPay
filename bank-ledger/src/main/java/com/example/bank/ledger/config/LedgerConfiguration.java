package com.example.bank.ledger.config;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/** 账务服务配置：Mapper 扫描范围仅限本模块 repository 包，时钟用于可测试的时间来源。 */
@Configuration
@MapperScan("com.example.bank.ledger.repository")
public class LedgerConfiguration {

    @Bean
    public Clock ledgerClock() {
        return Clock.systemDefaultZone();
    }
}
