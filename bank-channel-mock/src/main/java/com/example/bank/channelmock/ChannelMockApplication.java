package com.example.bank.channelmock;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * bank-channel-mock 独立启动入口（A00 工程骨架，仅含健康检查）。
 */
@SpringBootApplication
public class ChannelMockApplication {

    public static void main(String[] args) {
        SpringApplication.run(ChannelMockApplication.class, args);
    }
}
