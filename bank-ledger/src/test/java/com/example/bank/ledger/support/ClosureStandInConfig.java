package com.example.bank.ledger.support;

import com.example.bank.ledger.closure.ClosureDependencyChecker;
import com.example.bank.ledger.closure.ClosureDependencyResult;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A02 测试专用：销户在途依赖的隔离替身（payment-in-flight / clearing-exceptions）。
 * 只在测试上下文注册；生产上下文没有这些 bean，依赖策略按 UNAVAILABLE 处理（fail closed）。
 */
@TestConfiguration
public class ClosureStandInConfig {

    public static final String PAYMENT = "payment-in-flight";
    public static final String CLEARING = "clearing-exceptions";

    private static final Map<String, ClosureDependencyResult> STATES = new ConcurrentHashMap<>();

    public static void set(String name, ClosureDependencyResult.State state, String detail) {
        STATES.put(name, new ClosureDependencyResult(name, state, detail));
    }

    public static void clear() {
        STATES.clear();
    }

    @Bean
    public ClosureDependencyChecker paymentInFlightStandIn() {
        return new StubChecker(PAYMENT);
    }

    @Bean
    public ClosureDependencyChecker clearingExceptionsStandIn() {
        return new StubChecker(CLEARING);
    }

    private static final class StubChecker implements ClosureDependencyChecker {

        private final String name;

        private StubChecker(String name) {
            this.name = name;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public ClosureDependencyResult check(String accountId) {
            ClosureDependencyResult configured = STATES.get(name);
            return configured != null ? configured
                    : ClosureDependencyResult.unavailable(name, "stand-in dependency state was not configured");
        }
    }
}
