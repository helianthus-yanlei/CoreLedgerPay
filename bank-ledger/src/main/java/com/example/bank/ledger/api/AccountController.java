package com.example.bank.ledger.api;

import com.example.bank.ledger.api.dto.AccountResponse;
import com.example.bank.ledger.api.dto.BalanceResponse;
import com.example.bank.ledger.api.dto.EntriesDtos.EntriesResponse;
import com.example.bank.ledger.api.dto.OpenAccountRequest;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.service.AccountService;
import com.example.bank.ledger.service.LedgerQueryService;
import com.example.bank.ledger.service.command.OpenAccountCommand;
import com.example.bank.ledger.support.RequestIds;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 账户开户与查询。注意：本控制器不提供任何记账、调账、修改余额或录入凭证的 HTTP 接口；
 * 记账只能经服务内部的 InternalPostingService 发起。
 */
@RestController
@RequestMapping("/v1/accounts")
public class AccountController {

    private final AccountService accountService;
    private final LedgerQueryService queryService;

    public AccountController(AccountService accountService, LedgerQueryService queryService) {
        this.accountService = accountService;
        this.queryService = queryService;
    }

    @PostMapping
    public AccountResponse openAccount(
            @RequestHeader(value = "X-Client-Id", required = false) String clientIdHeader,
            @RequestHeader(value = "X-Trace-Id", required = false) String traceIdHeader,
            @RequestBody(required = false) OpenAccountRequest request) {
        if (request == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String traceId = RequestIds.resolveTraceId(traceIdHeader);
        String clientId = RequestIds.resolveClientId(clientIdHeader, request.requestNo());
        return accountService.openAccount(new OpenAccountCommand(
                clientId, request.customerId(), request.productCode(), request.currency(), request.requestNo(), traceId));
    }

    @GetMapping("/{accountId}")
    public AccountResponse getAccount(@PathVariable("accountId") String accountId) {
        return accountService.getAccount(accountId);
    }

    @GetMapping("/{accountId}/balance")
    public BalanceResponse getBalance(@PathVariable("accountId") String accountId) {
        return accountService.getBalance(accountId);
    }

    /** A02 账户流水分页：fromDate/toDate 闭区间，cursor 为不透明游标，limit 1..200（缺省 50）。 */
    @GetMapping("/{accountId}/entries")
    public EntriesResponse getEntries(@PathVariable("accountId") String accountId,
                                      @RequestParam(value = "fromDate", required = false) String fromDate,
                                      @RequestParam(value = "toDate", required = false) String toDate,
                                      @RequestParam(value = "cursor", required = false) String cursor,
                                      @RequestParam(value = "limit", required = false) String limit) {
        return queryService.getEntries(accountId, fromDate, toDate, cursor, limit);
    }
}
