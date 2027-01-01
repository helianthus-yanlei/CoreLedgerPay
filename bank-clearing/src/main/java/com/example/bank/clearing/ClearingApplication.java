package com.example.bank.clearing;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * bank-clearing 独立启动入口（A00 工程骨架，仅含健康检查）。
 */
@SpringBootApplication
public class ClearingApplication {

    public static void main(String[] args) {
        SpringApplication.run(ClearingApplication.class, args);
    }
}
