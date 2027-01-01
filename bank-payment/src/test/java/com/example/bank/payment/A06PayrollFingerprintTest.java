package com.example.bank.payment;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** A06 业务指纹：稳定、顺序无关，且每个经济字段变化都会改变指纹。 */
class A06PayrollFingerprintTest {

    private static UpstreamPayrollAdapter.UpstreamBatch batch(String batchNo, String payer, String currency,
                                                               int count, long total, List<UpstreamPayrollAdapter.Item> items) {
        return new UpstreamPayrollAdapter.UpstreamBatch(batchNo, payer, currency, count, total, items,
                "APPROVED", "UNPAID", UpstreamPayrollAdapter.Classification.PAYABLE);
    }

    private static UpstreamPayrollAdapter.Item item(String no, String ref, long amount) {
        return new UpstreamPayrollAdapter.Item(no, ref, amount, "mask");
    }

    @Test
    void sameEconomicsInDifferentItemOrderHaveSameFingerprint() {
        var a = batch("B1", "ACC-1", "CNY", 2, 300,
                List.of(item("I1", "BEN-001", 100), item("I2", "BEN-002", 200)));
        var b = batch("B1", "ACC-1", "CNY", 2, 300,
                List.of(item("I2", "BEN-002", 200), item("I1", "BEN-001", 100)));
        assertEquals(PayrollFingerprint.of(a), PayrollFingerprint.of(b));
    }

    @Test
    void everyEconomicFieldParticipatesInFingerprint() {
        var base = batch("B1", "ACC-1", "CNY", 1, 100, List.of(item("I1", "BEN-001", 100)));
        String fp = PayrollFingerprint.of(base);
        assertNotEquals(fp, PayrollFingerprint.of(batch("B2", "ACC-1", "CNY", 1, 100, base.items())));
        assertNotEquals(fp, PayrollFingerprint.of(batch("B1", "ACC-2", "CNY", 1, 100, base.items())));
        assertNotEquals(fp, PayrollFingerprint.of(batch("B1", "ACC-1", "USD", 1, 100, base.items())));
        assertNotEquals(fp, PayrollFingerprint.of(batch("B1", "ACC-1", "CNY", 2, 100, base.items())));
        assertNotEquals(fp, PayrollFingerprint.of(batch("B1", "ACC-1", "CNY", 1, 101, base.items())));
        assertNotEquals(fp, PayrollFingerprint.of(batch("B1", "ACC-1", "CNY", 1, 100,
                List.of(item("I2", "BEN-001", 100)))));
        assertNotEquals(fp, PayrollFingerprint.of(batch("B1", "ACC-1", "CNY", 1, 100,
                List.of(item("I1", "BEN-002", 100)))));
        assertNotEquals(fp, PayrollFingerprint.of(batch("B1", "ACC-1", "CNY", 1, 100,
                List.of(item("I1", "BEN-001", 101)))));
    }

    @Test
    void taskNumberIsStableAndDistinctPerBatchAndItem() {
        String a = PayrollFingerprint.taskNo("PB-0123456789ABCDEF01234567", "WAGE-001");
        assertEquals(a, PayrollFingerprint.taskNo("PB-0123456789ABCDEF01234567", "WAGE-001"));
        assertNotEquals(a, PayrollFingerprint.taskNo("PB-0123456789ABCDEF01234567", "WAGE-002"));
        assertNotEquals(a, PayrollFingerprint.taskNo("PB-FEDCBA9876543210FEDCBA98", "WAGE-001"));
    }
}
