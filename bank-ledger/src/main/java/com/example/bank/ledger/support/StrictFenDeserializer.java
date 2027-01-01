package com.example.bank.ledger.support;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonMappingException;

import java.io.IOException;
import java.math.BigInteger;

/**
 * A02-R1：JSON 分金额的严格反序列化。只接受 JSON 整数字面量（VALUE_NUMBER_INT，且数值类型为 INT/LONG/BIG_INTEGER），
 * 并在写入任何业务状态之前校验 Long 范围。小数（10.9、10.0、1e2）、字符串（"10"）、布尔、null、数组、对象
 * 以及超出 long 的大整数一律拒绝（映射为 400 INVALID_REQUEST），绝不做截断或类型强转。
 * 业务范围（>0 且 <= AmountLimits.MAX_AMOUNT_FEN）由服务入口继续校验。
 */
public class StrictFenDeserializer extends JsonDeserializer<Long> {

    private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);
    private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);

    @Override
    public Long deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        JsonToken token = parser.currentToken();
        if (token != JsonToken.VALUE_NUMBER_INT) {
            throw JsonMappingException.from(parser,
                    "金额字段必须为严格整数（单位：分），拒绝小数、字符串、布尔、空值或其他类型");
        }
        JsonParser.NumberType numberType = parser.getNumberType();
        if (numberType != JsonParser.NumberType.INT && numberType != JsonParser.NumberType.LONG
                && numberType != JsonParser.NumberType.BIG_INTEGER) {
            throw JsonMappingException.from(parser, "金额字段必须为严格整数（单位：分）");
        }
        BigInteger value = parser.getBigIntegerValue();
        if (value.compareTo(LONG_MAX) > 0 || value.compareTo(LONG_MIN) < 0) {
            throw JsonMappingException.from(parser, "金额超出长整型（分）可表示范围");
        }
        return value.longValue();
    }
}
