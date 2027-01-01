package com.example.bank.payment;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/** Enabled only by explicit configuration; disabled defaults keep standalone A05 fixtures broker-free. */
@Component
@ConditionalOnProperty(prefix = "bank.payroll.recovery", name = "enabled", havingValue = "true")
public class PayrollRecoveryScheduler {
    private static final Logger log = LoggerFactory.getLogger(PayrollRecoveryScheduler.class);
    private final PayrollRecoveryService recovery;

    public PayrollRecoveryScheduler(PayrollRecoveryService recovery) {
        this.recovery = recovery;
    }

    @Scheduled(fixedDelayString = "${bank.payroll.recovery.scan-interval-ms:5000}",
            initialDelayString = "${bank.payroll.recovery.scan-interval-ms:5000}")
    public void scan() {
        try {
            int n = recovery.recoverStaleOnce(Instant.now());
            if (n > 0) log.info("PAYROLL_RECOVERY_SCAN redelivered={}", n);
        } catch (RuntimeException e) {
            log.warn("PAYROLL_RECOVERY_SCAN_FAILED cause={}", e.getClass().getSimpleName());
        }
    }

    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(prefix = "bank.payroll.recovery", name = "enabled", havingValue = "true")
    static class SchedulingConfiguration {
    }
}
