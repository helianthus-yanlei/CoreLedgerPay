package com.example.bank.ledger.api;

import com.example.bank.ledger.api.dto.TransferDtos.TransferRequest;
import com.example.bank.ledger.api.dto.TransferDtos.TransferResponse;
import com.example.bank.ledger.domain.LedgerException;
import com.example.bank.ledger.domain.TransferOutcomeUnknownException;
import com.example.bank.ledger.service.TransferService;
import com.example.bank.ledger.support.RequestIds;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * A03 行内转账（POST /v1/transfers）。不存在通用记账/改余额接口；转账只能经本命令完成。
 * 调用方由 X-Client-Id（合成，A04 接入鉴权后由认证主体替代）标识，参与幂等键。
 */
@RestController
public class TransferController {

    private static final Logger log = LoggerFactory.getLogger(TransferController.class);

    private final TransferService transferService;

    public TransferController(TransferService transferService) {
        this.transferService = transferService;
    }

    @PostMapping("/v1/transfers")
    public TransferResponse transfer(
            @RequestHeader(value = "X-Client-Id", required = false) String clientIdHeader,
            @RequestHeader(value = "X-Trace-Id", required = false) String traceIdHeader,
            @RequestBody(required = false) TransferRequest request) {
        if (request == null) {
            throw LedgerException.invalid("请求体不能为空", null);
        }
        String traceId = RequestIds.resolveTraceId(traceIdHeader);
        String clientId = RequestIds.resolveClientId(clientIdHeader, request.transferNo());
        try {
            return transferService.transfer(request, clientId, traceId);
        } catch (LedgerException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            // A03-R1 P1-02：未预期的内部异常统一转为安全的 5xx 业务错误（不泄露底层 SQL/异常细节，不提供任何生产故障开关）。
            // 只记录调用可追踪标识与异常类型，不记录底层驱动消息，避免敏感信息进入日志或响应。
            log.error("transfer outcome unknown traceId={} bizNoPresent={} causeType={}",
                    traceId, request.transferNo() != null, ex.getClass().getName());
            throw new TransferOutcomeUnknownException(request.transferNo(), traceId, ex.getClass().getName());
        }
    }
}
