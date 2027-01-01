package com.example.bank.payment;

import com.example.bank.contracts.PayrollBatchEvent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** Fail-closed placeholder when A06 MQ startup is not explicitly enabled. */
@Component
@ConditionalOnProperty(prefix = "bank.payroll.mq", name = "enabled", havingValue = "false", matchIfMissing = true)
public class UnavailablePayrollTransport implements PayrollTransport {
    @Override
    public PayrollTxOutcome sendInTransaction(PayrollAcceptanceContext context) {
        throw new PaymentException(503, "PAYROLL_MQ_DISABLED",
                "代发消息通道未启用（需 BANK_PAYROLL_MQ_ENABLED=true 与可用 RocketMQ Broker）", true);
    }

    @Override
    public void sendRedelivery(PayrollBatchEvent event) {
        throw new PaymentException(503, "PAYROLL_MQ_DISABLED", "代发消息通道未启用", true);
    }
}
