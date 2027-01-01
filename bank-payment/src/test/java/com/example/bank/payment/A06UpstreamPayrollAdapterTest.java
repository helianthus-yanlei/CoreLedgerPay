package com.example.bank.payment;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A06 先写的红灯回归：模拟上游 JSON 严格解析、审批/付款状态分类与金额边界。 */
class A06UpstreamPayrollAdapterTest {

    private final UpstreamPayrollAdapter adapter = new UpstreamPayrollAdapter();

    private static byte[] body(String amountFen, String totalFen, String extra) {
        return ("{\"clientBatchNo\":\"PAYROLL-202612-01\",\"payerAccountId\":\"ACC-CORP-A\",\"currency\":\"CNY\"," +
                "\"totalCount\":1,\"totalFen\":" + totalFen + ",\"approvalStatus\":\"APPROVED\"," +
                "\"items\":[{\"clientItemNo\":\"WAGE-001\",\"payeeRef\":\"BEN-001\",\"amountFen\":" + amountFen +
                ",\"paymentStatus\":\"UNPAID\"}]" + extra + "}").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] statusDocument(String topStatus, String itemStatus) {
        String top = topStatus == null ? "" : ",\"paymentStatus\":\"" + topStatus + "\"";
        String item = itemStatus == null ? "" : ",\"paymentStatus\":\"" + itemStatus + "\"";
        return ("{\"clientBatchNo\":\"STATUS-MATRIX\",\"payerAccountId\":\"ACC-CORP-A\",\"currency\":\"CNY\"," +
                "\"totalCount\":1,\"totalFen\":133,\"approvalStatus\":\"APPROVED\"" + top +
                ",\"items\":[{\"clientItemNo\":\"ROW-1\",\"payeeRef\":\"BEN-100\",\"amountFen\":133" + item + "}]}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] multiItemDocument(String topStatus, String... itemStatuses) {
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < itemStatuses.length; i++) {
            if (i > 0) items.append(',');
            items.append("{\"clientItemNo\":\"ROW-").append(i + 1).append("\",\"payeeRef\":\"BEN-").append(100 + i)
                    .append("\",\"amountFen\":133");
            if (itemStatuses[i] != null) items.append(",\"paymentStatus\":\"").append(itemStatuses[i]).append('"');
            items.append('}');
        }
        String top = topStatus == null ? "" : ",\"paymentStatus\":\"" + topStatus + "\"";
        return ("{\"clientBatchNo\":\"STATUS-MIXED\",\"payerAccountId\":\"ACC-CORP-A\",\"currency\":\"CNY\"," +
                "\"totalCount\":" + itemStatuses.length + ",\"totalFen\":" + (133 * itemStatuses.length) +
                ",\"approvalStatus\":\"APPROVED\"" + top + ",\"items\":[" + items + "]}").getBytes(StandardCharsets.UTF_8);
    }

    static Stream<Arguments> singleItemPaymentStatusMatrix() {
        String[] states = {null, "PAID", "UNKNOWN", "UNPAID"};
        return Stream.of(states).flatMap(top -> Stream.of(states).map(item -> {
            String effectiveTop = top == null ? "UNPAID" : top;
            String effectiveItem = item == null ? effectiveTop : item;
            boolean paid = "PAID".equals(effectiveTop) || "PAID".equals(effectiveItem);
            boolean unknown = "UNKNOWN".equals(effectiveTop) || "UNKNOWN".equals(effectiveItem);
            UpstreamPayrollAdapter.Classification classification = paid
                    ? UpstreamPayrollAdapter.Classification.ALREADY_PAID
                    : unknown ? UpstreamPayrollAdapter.Classification.PAYMENT_STATUS_UNCONFIRMED
                    : UpstreamPayrollAdapter.Classification.PAYABLE;
            String aggregate = paid ? "PAID" : unknown ? "UNKNOWN" : "UNPAID";
            return Arguments.of("top=" + top + ",item=" + item, top, item, classification, aggregate);
        }));
    }

    @ParameterizedTest(name = "{0} -> {3}/{4}")
    @MethodSource("singleItemPaymentStatusMatrix")
    void explicitTopAndItemStatusesCombineWithoutHidingNonUnpaidState(String name, String topStatus,
                                                                       String itemStatus,
                                                                       UpstreamPayrollAdapter.Classification expected,
                                                                       String expectedAggregate) {
        UpstreamPayrollAdapter.UpstreamBatch batch = adapter.parse(statusDocument(topStatus, itemStatus));
        assertEquals(expectedAggregate, batch.paymentStatus(), name + " aggregate state");
        assertEquals(expected, batch.classification(), name + " classification");
    }

    @Test
    void paidHasPriorityOverUnknownAndAnyMixedNonUnpaidItemRejectsWholeBatch() {
        UpstreamPayrollAdapter.UpstreamBatch topPaid = adapter.parse(multiItemDocument("PAID", "UNKNOWN", "UNPAID"));
        assertEquals("PAID", topPaid.paymentStatus());
        assertEquals(UpstreamPayrollAdapter.Classification.ALREADY_PAID, topPaid.classification());

        UpstreamPayrollAdapter.UpstreamBatch topUnknown = adapter.parse(multiItemDocument("UNKNOWN", "PAID", "UNPAID"));
        assertEquals("PAID", topUnknown.paymentStatus());
        assertEquals(UpstreamPayrollAdapter.Classification.ALREADY_PAID, topUnknown.classification());

        UpstreamPayrollAdapter.UpstreamBatch mixedPaid = adapter.parse(multiItemDocument("UNPAID", "UNKNOWN", "PAID"));
        assertEquals("PAID", mixedPaid.paymentStatus());
        assertEquals(UpstreamPayrollAdapter.Classification.ALREADY_PAID, mixedPaid.classification());

        UpstreamPayrollAdapter.UpstreamBatch mixedUnknown = adapter.parse(multiItemDocument("UNPAID", "UNKNOWN", "UNPAID"));
        assertEquals("UNKNOWN", mixedUnknown.paymentStatus());
        assertEquals(UpstreamPayrollAdapter.Classification.PAYMENT_STATUS_UNCONFIRMED, mixedUnknown.classification());

        UpstreamPayrollAdapter.UpstreamBatch allUnpaid = adapter.parse(multiItemDocument("UNPAID", "UNPAID", "UNPAID"));
        assertEquals("UNPAID", allUnpaid.paymentStatus());
        assertEquals(UpstreamPayrollAdapter.Classification.PAYABLE, allUnpaid.classification());
    }

    @Test
    void approvedUnpaidSyntheticDocumentIsPayable() {
        UpstreamPayrollAdapter.UpstreamBatch batch = adapter.parse(body("10000", "10000", ""));
        assertEquals(UpstreamPayrollAdapter.Classification.PAYABLE, batch.classification());
        assertEquals("PAYROLL-202612-01", batch.clientBatchNo());
        assertEquals("ACC-CORP-A", batch.payerAccountId());
        assertEquals(1, batch.items().size());
        assertEquals(10000L, batch.items().get(0).amountFen());
        assertTrue(batch.items().get(0).payeeRefMask().contains("*"));
    }

    @Test
    void defaultStatusesKeepDocumentedExampleCompatibleButStillRequireIntegerYuanFen() {
        byte[] documented = ("{\"clientBatchNo\":\"PAYROLL-202612-01\",\"payerAccountId\":\"CORP-01\",\"currency\":\"CNY\"," +
                "\"totalCount\":2,\"totalFen\":30000,\"items\":[" +
                "{\"clientItemNo\":\"WAGE-001\",\"payeeRef\":\"BEN-001\",\"amountFen\":10000}," +
                "{\"clientItemNo\":\"WAGE-002\",\"payeeRef\":\"BEN-002\",\"amountFen\":20000}]}").getBytes(StandardCharsets.UTF_8);
        UpstreamPayrollAdapter.UpstreamBatch batch = adapter.parse(documented);
        assertEquals(UpstreamPayrollAdapter.Classification.PAYABLE, batch.classification());
        assertEquals("UNPAID", batch.paymentStatus());
        assertEquals("APPROVED", batch.approvalStatus());
        assertEquals(2, batch.items().size());
    }

    @Test
    void unapprovedOrAlreadyPaidInstructionsAreNotPayable() {
        UpstreamPayrollAdapter.UpstreamBatch pending = adapter.parse(
                body("100", "100", "").clone());
        assertEquals(UpstreamPayrollAdapter.Classification.PAYABLE, pending.classification());
        String unapproved = new String(body("100", "100", ""), StandardCharsets.UTF_8)
                .replace("\"approvalStatus\":\"APPROVED\"", "\"approvalStatus\":\"PENDING\"");
        assertEquals(UpstreamPayrollAdapter.Classification.NOT_APPROVED,
                adapter.parse(unapproved.getBytes(StandardCharsets.UTF_8)).classification());
        String paid = new String(body("100", "100", ""), StandardCharsets.UTF_8)
                .replace("\"paymentStatus\":\"UNPAID\"", "\"paymentStatus\":\"PAID\"");
        assertEquals(UpstreamPayrollAdapter.Classification.ALREADY_PAID,
                adapter.parse(paid.getBytes(StandardCharsets.UTF_8)).classification());
        String unknown = new String(body("100", "100", ""), StandardCharsets.UTF_8)
                .replace("\"paymentStatus\":\"UNPAID\"", "\"paymentStatus\":\"UNKNOWN\"");
        assertEquals(UpstreamPayrollAdapter.Classification.PAYMENT_STATUS_UNCONFIRMED,
                adapter.parse(unknown.getBytes(StandardCharsets.UTF_8)).classification());
    }

    @ParameterizedTest
    @ValueSource(strings = {"10.9", "10.0", "1e2", "\"20\"", "true", "null", "-1", "0",
            "9223372036854775808", "[]", "{}"})
    void rejectsNonIntegerStringFractionalBooleanAndOutOfRangeAmounts(String amount) {
        PaymentException ex = assertThrows(PaymentException.class,
                () -> adapter.parse(body(amount, "100", "")));
        assertEquals(400, ex.getStatus());
        assertTrue(ex.getCode().equals("INVALID_AMOUNT") || ex.getCode().equals("AMOUNT_OUT_OF_RANGE"),
                ex.getCode());
    }

    @Test
    void rejectsDuplicateJsonFieldsAtEveryLevel() {
        PaymentException top = assertThrows(PaymentException.class, () -> adapter.parse(
                ("{\"clientBatchNo\":\"A\",\"clientBatchNo\":\"B\",\"payerAccountId\":\"ACC-CORP-A\",\"currency\":\"CNY\"," +
                        "\"totalCount\":1,\"totalFen\":100,\"items\":[{\"clientItemNo\":\"WAGE-001\",\"payeeRef\":\"BEN-001\",\"amountFen\":100}]}")
                        .getBytes(StandardCharsets.UTF_8)));
        assertEquals(400, top.getStatus());
        assertEquals("INVALID_REQUEST", top.getCode());
        PaymentException nested = assertThrows(PaymentException.class, () -> adapter.parse(
                ("{\"clientBatchNo\":\"A\",\"payerAccountId\":\"ACC-CORP-A\",\"currency\":\"CNY\"," +
                        "\"totalCount\":1,\"totalFen\":100,\"items\":[{\"clientItemNo\":\"WAGE-001\",\"payeeRef\":\"BEN-001\"," +
                        "\"amountFen\":50,\"amountFen\":100}]}").getBytes(StandardCharsets.UTF_8)));
        assertEquals(400, nested.getStatus());
        assertEquals("INVALID_REQUEST", nested.getCode());
    }

    @Test
    void rejectsCountAndTotalMismatchAndNonCny() {
        PaymentException count = assertThrows(PaymentException.class, () -> adapter.parse(
                ("{\"clientBatchNo\":\"A\",\"payerAccountId\":\"ACC-CORP-A\",\"currency\":\"CNY\"," +
                        "\"totalCount\":2,\"totalFen\":100,\"items\":[{\"clientItemNo\":\"WAGE-001\",\"payeeRef\":\"BEN-001\",\"amountFen\":100}]}")
                        .getBytes(StandardCharsets.UTF_8)));
        assertEquals("TOTAL_COUNT_MISMATCH", count.getCode());
        PaymentException total = assertThrows(PaymentException.class, () -> adapter.parse(body("100", "101", "")));
        assertEquals("TOTAL_AMOUNT_MISMATCH", total.getCode());
        PaymentException currency = assertThrows(PaymentException.class, () -> adapter.parse(
                new String(body("100", "100", ""), StandardCharsets.UTF_8).replace("\"CNY\"", "\"USD\"")
                        .getBytes(StandardCharsets.UTF_8)));
        assertEquals("INVALID_CURRENCY", currency.getCode());
    }

    @Test
    void rejectsAccumulationOverflowAndSameBatchDuplicateItemNumbers() {
        String max = "1000000000000000000";
        StringBuilder overflowItems = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            if (i > 0) overflowItems.append(',');
            overflowItems.append("{\"clientItemNo\":\"W").append(i).append("\",\"payeeRef\":\"BEN-")
                    .append(100000 + i).append("\",\"amountFen\":").append(max).append('}');
        }
        String overflow = "{\"clientBatchNo\":\"OVERFLOW\",\"payerAccountId\":\"ACC-CORP-A\",\"currency\":\"CNY\"," +
                "\"totalCount\":10,\"totalFen\":100,\"items\":[" + overflowItems + "]}";
        PaymentException of = assertThrows(PaymentException.class,
                () -> adapter.parse(overflow.getBytes(StandardCharsets.UTF_8)));
        assertEquals("AMOUNT_OUT_OF_RANGE", of.getCode());
        PaymentException duplicate = assertThrows(PaymentException.class, () -> adapter.parse(
                ("{\"clientBatchNo\":\"A\",\"payerAccountId\":\"ACC-CORP-A\",\"currency\":\"CNY\",\"totalCount\":2,\"totalFen\":200," +
                        "\"items\":[{\"clientItemNo\":\"WAGE-001\",\"payeeRef\":\"BEN-001\",\"amountFen\":100}," +
                        "{\"clientItemNo\":\"WAGE-001\",\"payeeRef\":\"BEN-002\",\"amountFen\":100}]}")
                        .getBytes(StandardCharsets.UTF_8)));
        assertEquals("DUPLICATE_ITEM_IN_BATCH", duplicate.getCode());
    }

    @Test
    void rejectsTooManyItemsAndUnknownEconomicFields() {
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < 501; i++) {
            if (i > 0) items.append(',');
            items.append("{\"clientItemNo\":\"W").append(i).append("\",\"payeeRef\":\"BEN-").append(100000 + i)
                    .append("\",\"amountFen\":1}");
        }
        String tooMany = "{\"clientBatchNo\":\"BIG\",\"payerAccountId\":\"ACC-CORP-A\",\"currency\":\"CNY\"," +
                "\"totalCount\":501,\"totalFen\":501,\"items\":[" + items + "]}";
        assertEquals("BATCH_LIMIT_EXCEEDED", assertThrows(PaymentException.class,
                () -> adapter.parse(tooMany.getBytes(StandardCharsets.UTF_8))).getCode());
        PaymentException unknown = assertThrows(PaymentException.class, () -> adapter.parse(
                ("{\"clientBatchNo\":\"A\",\"payerAccountId\":\"ACC-CORP-A\",\"currency\":\"CNY\",\"totalCount\":1,\"totalFen\":100," +
                        "\"surprise\":1,\"items\":[{\"clientItemNo\":\"WAGE-001\",\"payeeRef\":\"BEN-001\",\"amountFen\":100}]}")
                        .getBytes(StandardCharsets.UTF_8)));
        assertEquals(400, unknown.getStatus());
        assertEquals("INVALID_REQUEST", unknown.getCode());
    }
}
