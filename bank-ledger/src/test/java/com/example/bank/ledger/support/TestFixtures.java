package com.example.bank.ledger.support;

import com.example.bank.ledger.api.dto.AccountResponse;
import com.example.bank.ledger.api.dto.CustomerResponse;
import com.example.bank.ledger.posting.InternalPostingCommand;
import com.example.bank.ledger.posting.InternalPostingLine;
import com.example.bank.ledger.posting.InternalPostingResult;
import com.example.bank.ledger.posting.InternalPostingService;
import com.example.bank.ledger.service.AccountService;
import com.example.bank.ledger.service.CustomerService;
import com.example.bank.ledger.service.command.OpenAccountCommand;
import com.example.bank.ledger.service.command.OpenCustomerCommand;
import com.example.bank.ledger.service.command.OpenInternalAccountCommand;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** 测试数据工厂：只使用合成标识（SIM-…），每个用例生成唯一业务号，测试之间数据互不依赖。 */
public final class TestFixtures {

    public static final String CLIENT = "it-client";
    public static final LocalDate BIZ_DATE = LocalDate.of(2027, 1, 1);

    private TestFixtures() {
    }

    public static String uid() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    public static String trace() {
        return "trace-" + uid();
    }

    public static CustomerResponse newCustomer(CustomerService service, String customerType) {
        String u = uid();
        return service.openCustomer(new OpenCustomerCommand(
                CLIENT, customerType, "SIM-REF-" + u, "REQ-CUS-" + u, trace()));
    }

    public static AccountResponse newAccount(AccountService service, String customerId) {
        String u = uid();
        return service.openAccount(new OpenAccountCommand(
                CLIENT, customerId, AccountService.PRODUCT_DEMAND_CNY, "CNY", "REQ-ACC-" + u, trace()));
    }

    public static AccountResponse newCustomerAccount(CustomerService customerService, AccountService accountService,
                                                     String customerType) {
        CustomerResponse customer = newCustomer(customerService, customerType);
        return newAccount(accountService, customer.customerId());
    }

    public static AccountResponse newInternalAccount(AccountService service, String subjectCode) {
        String u = uid();
        return service.openInternalAccount(new OpenInternalAccountCommand(
                CLIENT, subjectCode, "CNY", "REQ-IACC-" + u, trace()));
    }

    /** 括号内为正常入金方向：借 清算资金（1002，资产借增）、贷 企业存款（2002，负债贷增）。 */
    public static InternalPostingCommand funding(String bizNo, AccountResponse clearing, AccountResponse customer,
                                                 long amountFen) {
        return new InternalPostingCommand(CLIENT, bizNo, BIZ_DATE, "INTERNAL_FUNDING", trace(),
                List.of(new InternalPostingLine(clearing.accountId(), "DEBIT", amountFen, "CNY"),
                        new InternalPostingLine(customer.accountId(), "CREDIT", amountFen, "CNY")));
    }

    public static InternalPostingResult postFunding(InternalPostingService service, String bizNo,
                                                    AccountResponse clearing, AccountResponse customer, long amountFen) {
        return service.postInternal(funding(bizNo, clearing, customer, amountFen));
    }

    public static InternalPostingCommand command(String bizNo, String journalType, List<InternalPostingLine> lines) {
        return new InternalPostingCommand(CLIENT, bizNo, BIZ_DATE, journalType, trace(), lines);
    }
}
