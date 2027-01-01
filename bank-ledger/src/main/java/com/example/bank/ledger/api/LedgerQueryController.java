package com.example.bank.ledger.api;

import com.example.bank.ledger.api.dto.CashDtos.TransactionResponse;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.service.LedgerQueryService;
import com.example.bank.ledger.support.RequestIds;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * A03 交易查单（/v1/transactions/{bizNo}?type=...）：按调用方（X-Client-Id）与业务类型精确匹配，
 * type 必填（CASH_DEPOSIT、CASH_WITHDRAWAL、TRANSFER）；可解释现金交付状态并返回转账原凭证。
 */
@RestController
@RequestMapping("/v1/transactions")
public class LedgerQueryController {

    private final LedgerQueryService queryService;

    public LedgerQueryController(LedgerQueryService queryService) {
        this.queryService = queryService;
    }

    @GetMapping("/{bizNo}")
    public TransactionResponse getTransaction(
            @PathVariable("bizNo") String bizNo,
            @RequestParam(value = "type", required = false) String type,
            @RequestHeader(value = "X-Client-Id", required = false) String clientIdHeader) {
        if (type == null || type.isBlank()) {
            throw LedgerException.invalid("type 不能为空（仅支持 CASH_DEPOSIT、CASH_WITHDRAWAL、TRANSFER）", null);
        }
        String clientId = RequestIds.resolveClientId(clientIdHeader, null);
        return queryService.getTransaction(bizNo, type, clientId);
    }
}
