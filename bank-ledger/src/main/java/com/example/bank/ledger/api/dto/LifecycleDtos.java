package com.example.bank.ledger.api.dto;

import java.time.OffsetDateTime;
import java.util.List;

/** A02 账户限制与销户 HTTP 契约。 */
public final class LifecycleDtos {

    private LifecycleDtos() {
    }

    public record RestrictionRequest(String requestNo, String action, String reason, String approvalNo) {
    }

    public record RestrictionResponse(long eventId, String accountId, String action, String beforeStatus,
                                      String afterStatus, String status, String reason, String approvalNo,
                                      boolean replayed, OffsetDateTime occurredAt) {
    }

    public record ClosureRequest(String requestNo, String approvalNo) {
    }

    public record DependencyView(String name, String state, String detail) {
    }

    /**
     * 销户响应。status: CLOSING / CLOSED；closureStatus: PENDING_DEPENDENCIES（有未决依赖）、
     * PENDING_VERIFICATION（依赖不可查，保持待核实）或 COMPLETED（已销户）。
     */
    public record ClosureResponse(String accountId, String requestNo, String status, String closureStatus,
                                  boolean replayed, long bookFen, long frozenFen, List<DependencyView> dependencies,
                                  String explanation) {
    }
}
