package com.example.bank.payment;

import com.example.bank.crypto.SensitiveFieldCodec;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A06 模拟上游 JSON 适配器。只把“已审批且逐笔尚未付款”的文档归类为 PAYABLE；
 * 已付款、未审批或付款状态不明的记录只用于上游核对/拒绝，不进入代发受理。
 * 解析在产生任何数据库或消息副作用前完成：拒绝重复字段、小数、字符串、布尔、越界和累加溢出。
 */
public final class UpstreamPayrollAdapter {

    public static final int MAX_ITEMS = 500;
    public static final long MAX_AMOUNT_FEN = 1_000_000_000_000_000_000L;
    private static final Pattern BIZ_NO = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern PAYEE_REF = Pattern.compile("[A-Za-z0-9._-]{3,64}");
    private static final Set<String> ROOT_FIELDS = Set.of("clientBatchNo", "payerAccountId", "currency", "totalCount",
            "totalFen", "items", "approvalStatus", "paymentStatus", "nonce", "timestamp", "traceId");
    private static final Set<String> ITEM_FIELDS = Set.of("clientItemNo", "payeeRef", "amountFen", "paymentStatus");
    private static final Set<String> APPROVAL_STATES = Set.of("APPROVED", "PENDING", "REJECTED");
    private static final Set<String> PAYMENT_STATES = Set.of("UNPAID", "PAID", "UNKNOWN");
    private static final ObjectMapper STRICT = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public enum Classification {
        PAYABLE, NOT_APPROVED, ALREADY_PAID, PAYMENT_STATUS_UNCONFIRMED
    }

    public record Item(String clientItemNo, String payeeRef, long amountFen, String payeeRefMask) {
    }

    public record UpstreamBatch(String clientBatchNo, String payerAccountId, String currency, int totalCount,
                                long totalFen, List<Item> items, String approvalStatus, String paymentStatus,
                                Classification classification) {
    }

    public UpstreamBatch parse(byte[] body) {
        if (body == null || body.length == 0 || body.length > 1_000_000) {
            throw invalid("请求体为空或超过大小限制");
        }
        final JsonNode root;
        try {
            root = STRICT.readTree(body);
        } catch (Exception e) {
            throw invalid("请求体不是合法 JSON、存在重复字段或尾随内容");
        }
        if (root == null || !root.isObject()) {
            throw invalid("请求体必须是 JSON 对象");
        }
        rejectUnknown(root, ROOT_FIELDS);
        String clientBatchNo = text(root, "clientBatchNo", BIZ_NO, "clientBatchNo");
        String payerAccountId = text(root, "payerAccountId", BIZ_NO, "payerAccountId");
        String currency = text(root, "currency", Pattern.compile("[A-Z]{3}"), "currency");
        if (!"CNY".equals(currency)) {
            throw new PaymentException(400, "INVALID_CURRENCY", "currency 仅支持 CNY", false);
        }
        String approval = optionalText(root, "approvalStatus", "APPROVED");
        if (!APPROVAL_STATES.contains(approval)) {
            throw invalid("approvalStatus 非法");
        }
        String topPayment = optionalText(root, "paymentStatus", "UNPAID");
        if (!PAYMENT_STATES.contains(topPayment)) {
            throw invalid("paymentStatus 非法");
        }
        int totalCount = integer(root.get("totalCount"), "totalCount", "TOTAL_COUNT_MISMATCH");
        if (totalCount < 1) {
            throw invalid("totalCount 必须大于 0");
        }
        if (totalCount > MAX_ITEMS) {
            throw new PaymentException(400, "BATCH_LIMIT_EXCEEDED",
                    "单批最多 " + MAX_ITEMS + " 笔，请拆分为多个批次", false);
        }
        long declaredTotal = integerLong(root.get("totalFen"), "totalFen");
        if (declaredTotal <= 0 || declaredTotal > MAX_AMOUNT_FEN) {
            throw new PaymentException(400, "AMOUNT_OUT_OF_RANGE", "totalFen 超出业务范围", false);
        }
        JsonNode nodes = root.get("items");
        if (nodes == null || !nodes.isArray()) {
            throw invalid("items 必须为数组");
        }
        if (nodes.size() != totalCount) {
            throw new PaymentException(400, "TOTAL_COUNT_MISMATCH", "totalCount 与明细笔数不一致", false);
        }
        List<Item> items = new ArrayList<>(nodes.size());
        Set<String> seenItems = new HashSet<>();
        long sum = 0L;
        // Top-level status is an instruction-level fact, not merely a default for missing item fields.
        // Any explicit non-UNPAID status at either level rejects the whole batch; PAID has priority over UNKNOWN.
        boolean anyPaid = "PAID".equals(topPayment);
        boolean anyUnknown = "UNKNOWN".equals(topPayment);
        for (JsonNode n : nodes) {
            if (n == null || !n.isObject()) {
                throw invalid("items 的元素必须为 JSON 对象");
            }
            rejectUnknown(n, ITEM_FIELDS);
            String itemNo = text(n, "clientItemNo", BIZ_NO, "clientItemNo");
            String payeeRef = text(n, "payeeRef", PAYEE_REF, "payeeRef");
            String state = optionalText(n, "paymentStatus", topPayment);
            if (!PAYMENT_STATES.contains(state)) {
                throw invalid("明细 paymentStatus 非法");
            }
            long amount = integerLong(n.get("amountFen"), "amountFen");
            if (amount <= 0 || amount > MAX_AMOUNT_FEN) {
                throw new PaymentException(400, "AMOUNT_OUT_OF_RANGE", "amountFen 必须大于 0 且不超过业务上限", false);
            }
            try {
                sum = Math.addExact(sum, amount);
            } catch (ArithmeticException e) {
                throw new PaymentException(400, "AMOUNT_OUT_OF_RANGE", "明细金额累加溢出", false);
            }
            if (sum > MAX_AMOUNT_FEN) {
                throw new PaymentException(400, "AMOUNT_OUT_OF_RANGE", "明细金额合计超出业务上限", false);
            }
            if (!seenItems.add(itemNo)) {
                throw new PaymentException(400, "DUPLICATE_ITEM_IN_BATCH", "同一批次明细号重复", false);
            }
            anyPaid |= "PAID".equals(state);
            anyUnknown |= "UNKNOWN".equals(state);
            items.add(new Item(itemNo, payeeRef, amount, SensitiveFieldCodec.Masking.mask("pan", payeeRef)));
        }
        if (sum != declaredTotal) {
            throw new PaymentException(400, "TOTAL_AMOUNT_MISMATCH", "totalFen 与明细金额合计不一致", false);
        }
        String aggregateState = anyPaid ? "PAID" : anyUnknown ? "UNKNOWN" : "UNPAID";
        Classification classification = !"APPROVED".equals(approval)
                ? Classification.NOT_APPROVED
                : switch (aggregateState) {
                    case "PAID" -> Classification.ALREADY_PAID;
                    case "UNKNOWN" -> Classification.PAYMENT_STATUS_UNCONFIRMED;
                    default -> Classification.PAYABLE;
                };
        return new UpstreamBatch(clientBatchNo, payerAccountId, currency, totalCount, sum,
                List.copyOf(items), approval, aggregateState, classification);
    }

    private static void rejectUnknown(JsonNode object, Set<String> allowed) {
        Iterator<Map.Entry<String, JsonNode>> fields = object.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> e = fields.next();
            if (!allowed.contains(e.getKey())) {
                throw invalid("包含未定义字段: " + e.getKey());
            }
            if (e.getKey().equals("nonce") || e.getKey().equals("timestamp") || e.getKey().equals("traceId")) {
                if (!(e.getValue().isTextual() || e.getValue().isNumber() || e.getValue().isNull())) {
                    throw invalid("元数据字段类型非法: " + e.getKey());
                }
            }
        }
    }

    private static String text(JsonNode object, String field, Pattern pattern, String label) {
        JsonNode n = object.get(field);
        if (n == null || !n.isTextual() || !pattern.matcher(n.asText()).matches()) {
            throw invalid(label + " 缺失或格式非法");
        }
        return n.asText();
    }

    private static String optionalText(JsonNode object, String field, String defaultValue) {
        JsonNode n = object.get(field);
        if (n == null) {
            return defaultValue;
        }
        if (!n.isTextual()) {
            throw invalid(field + " 必须为字符串");
        }
        return n.asText();
    }

    private static int integer(JsonNode n, String field, String mismatchCode) {
        if (n == null || !n.isIntegralNumber()) {
            throw new PaymentException(400, mismatchCode, field + " 必须为 JSON 整数", false);
        }
        if (!n.canConvertToInt()) {
            throw new PaymentException(400, mismatchCode, field + " 超出可表示范围", false);
        }
        return n.intValue();
    }

    private static long integerLong(JsonNode n, String field) {
        if (n == null || !n.isIntegralNumber()) {
            throw new PaymentException(400, "INVALID_AMOUNT", field + " 必须为 JSON 整数字面量（单位分）", false);
        }
        if (!n.canConvertToLong()) {
            throw new PaymentException(400, "AMOUNT_OUT_OF_RANGE", field + " 超出 64 位整数范围", false);
        }
        return n.longValue();
    }

    private static PaymentException invalid(String message) {
        return new PaymentException(400, "INVALID_REQUEST", message, false);
    }
}
