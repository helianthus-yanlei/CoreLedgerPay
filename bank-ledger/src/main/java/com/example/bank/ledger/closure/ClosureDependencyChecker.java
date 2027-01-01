package com.example.bank.ledger.closure;

/**
 * 销户在途依赖检查接口（A02 只定义端口，支付/差错系统尚未接入）。
 *
 * <p>每个检查器以 {@link #name()} 标识依赖项；A02 必需的依赖项为 "payment-in-flight" 与 "clearing-exceptions"。
 * 生产环境未配置任何检查器时，策略返回 UNAVAILABLE，销户保持 CLOSING，禁止默认放行。
 * 测试用隔离替身实现该接口以演示查证成功、未决与不可用三种结果。</p>
 */
public interface ClosureDependencyChecker {

    /** 依赖项名称，例如 "payment-in-flight"、"clearing-exceptions"。 */
    String name();

    /** 检查账户在该依赖项下是否存在未决/不可用状态；实现不应抛出异常（抛出会被策略视为 UNAVAILABLE）。 */
    ClosureDependencyResult check(String accountId);
}
