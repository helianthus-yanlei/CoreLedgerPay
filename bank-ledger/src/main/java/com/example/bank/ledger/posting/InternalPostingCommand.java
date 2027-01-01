package com.example.bank.ledger.posting;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 内部记账命令（仅服务内调用，不经 HTTP 暴露）。
 * 幂等键：clientId + INTERNAL_POST + bizNo；请求指纹覆盖 bizDate、journalType 与排序后的全部分录。
 *
 * <p>构造时对 {@code lines} 做一次防御性复制并包装为不可变视图：调用方之后修改自己持有的原 List
 * 不会影响本命令。{@code lines == null} 保持为 null（由服务入口按业务拒绝处理），列表中的 null 元素
 * 也保留到入口校验再拒绝，避免在构造阶段抛出非业务异常。</p>
 */
public record InternalPostingCommand(
        String clientId,
        String bizNo,
        LocalDate bizDate,
        String journalType,
        String traceId,
        List<InternalPostingLine> lines) {

    public InternalPostingCommand {
        lines = (lines == null) ? null : Collections.unmodifiableList(new ArrayList<>(lines));
    }
}
