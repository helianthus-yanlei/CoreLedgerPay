package com.example.bank.contracts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A06 代发跨服务协议：确定性业务键/批次号与最小化、脱敏的事务消息载荷。 */
class PayrollProtocolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void batchNoAndBusinessKeyAreDeterministicAndTenantScoped() {
        String batchNo = PayrollProtocol.batchNo("T-ENT-A", "PAYROLL-202612-01");
        assertEquals(batchNo, PayrollProtocol.batchNo("T-ENT-A", "PAYROLL-202612-01"));
        assertTrue(batchNo.matches("PB-[A-F0-9]{24}"), batchNo);
        assertNotEquals(batchNo, PayrollProtocol.batchNo("T-ENT-B", "PAYROLL-202612-01"));
        assertNotEquals(batchNo, PayrollProtocol.batchNo("T-ENT-A", "PAYROLL-202612-02"));
        assertEquals("T-ENT-A#PAYROLL-202612-01", PayrollProtocol.businessKey("T-ENT-A", "PAYROLL-202612-01"));
    }

    @Test
    void transactionEventCarriesOnlyReferencesAndAggregateData() throws Exception {
        PayrollBatchEvent event = new PayrollBatchEvent(
                PayrollProtocol.SCHEMA_VERSION, PayrollProtocol.EVENT_ACCEPTED, "evt-1",
                "T-ENT-A", PayrollProtocol.batchNo("T-ENT-A", "PAYROLL-202612-01"),
                PayrollProtocol.businessKey("T-ENT-A", "PAYROLL-202612-01"),
                "CNY", 2, 30000L, "trace-a06-1", "2027-01-01T12:00:00Z");
        JsonNode json = MAPPER.readTree(MAPPER.writeValueAsBytes(event));
        assertEquals("A06-PAYROLL-1", json.get("schemaVersion").asText());
        assertEquals("BATCH_ACCEPTED", json.get("eventType").asText());
        assertEquals(2, json.get("totalCount").asInt());
        assertEquals(30000L, json.get("totalFen").asLong());
        String wire = MAPPER.writeValueAsString(event);
        assertFalse(wire.contains("payee"), "事件不得携带收款引用或明文");
        assertFalse(wire.contains("payerAccountId"), "事件不得携带付款账户明细");
        assertFalse(wire.contains("BEN-001"));
    }

    @Test
    void redeliveryUsesAnotherEventIdButTheOriginalBusinessKey() {
        String key = PayrollProtocol.businessKey("T-ENT-A", "PAYROLL-202612-01");
        PayrollBatchEvent first = PayrollBatchEvent.accepted("evt-1", "T-ENT-A", "PAYROLL-202612-01", "PB-0123456789ABCDEF01234567",
                "CNY", 2, 30000L, "trace-1", "2027-01-01T12:00:00Z");
        PayrollBatchEvent again = PayrollBatchEvent.redelivery("evt-2", "T-ENT-A", "PAYROLL-202612-01", "PB-0123456789ABCDEF01234567",
                "CNY", 2, 30000L, "trace-2", "2027-01-01T12:00:05Z");
        assertEquals(key, first.businessKey());
        assertEquals(key, again.businessKey());
        assertNotEquals(first.eventId(), again.eventId());
        assertEquals(PayrollProtocol.EVENT_REDELIVER, again.eventType());
    }
}
