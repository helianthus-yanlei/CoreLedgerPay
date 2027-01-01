package com.example.bank.payment;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/** A06 业务指纹：覆盖全部经济字段，按明细号规范排序；时间戳、nonce、traceId 不参与。 */
public final class PayrollFingerprint {

    private PayrollFingerprint() {
    }

    public static String of(UpstreamPayrollAdapter.UpstreamBatch batch) {
        StringBuilder canonical = new StringBuilder();
        field(canonical, "clientBatchNo", batch.clientBatchNo());
        field(canonical, "payerAccountId", batch.payerAccountId());
        field(canonical, "currency", batch.currency());
        field(canonical, "totalCount", Integer.toString(batch.totalCount()));
        field(canonical, "totalFen", Long.toString(batch.totalFen()));
        List<UpstreamPayrollAdapter.Item> sorted = new ArrayList<>(batch.items());
        sorted.sort(Comparator.comparing(UpstreamPayrollAdapter.Item::clientItemNo));
        for (UpstreamPayrollAdapter.Item item : sorted) {
            field(canonical, "clientItemNo", item.clientItemNo());
            field(canonical, "payeeRef", item.payeeRef());
            field(canonical, "amountFen", Long.toString(item.amountFen()));
        }
        return sha256(canonical.toString());
    }

    public static String taskNo(String batchNo, String clientItemNo) {
        return "PT-" + sha256("payroll-task\n" + batchNo + "\n" + clientItemNo)
                .substring(0, 24).toUpperCase();
    }

    private static void field(StringBuilder out, String name, String value) {
        out.append(name).append('=').append(value.length()).append(':').append(value).append('\n');
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
