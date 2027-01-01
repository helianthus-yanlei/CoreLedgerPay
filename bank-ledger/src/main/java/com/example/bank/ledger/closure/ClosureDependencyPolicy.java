package com.example.bank.ledger.closure;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 销户依赖检查策略：按固定清单逐项查证。任何必需依赖没有已配置的检查器、检查器报错或返回空结果时，
 * 一律按 UNAVAILABLE 处理（fail closed）；只有全部结果为 CLEAR 才允许完成销户。
 */
@Component
public class ClosureDependencyPolicy {

    /** A02 必需的在途依赖：支付在途指令、清算待处理差错。 */
    public static final List<String> REQUIRED_DEPENDENCIES = List.of("payment-in-flight", "clearing-exceptions");

    private final ObjectProvider<ClosureDependencyChecker> checkers;

    public ClosureDependencyPolicy(ObjectProvider<ClosureDependencyChecker> checkers) {
        this.checkers = checkers;
    }

    public List<ClosureDependencyResult> checkAll(String accountId) {
        List<ClosureDependencyChecker> configured = checkers.orderedStream().toList();
        List<ClosureDependencyResult> results = new ArrayList<>();
        for (String required : REQUIRED_DEPENDENCIES) {
            boolean found = false;
            for (ClosureDependencyChecker checker : configured) {
                if (!required.equals(checker.name())) {
                    continue;
                }
                found = true;
                results.add(safeCheck(checker, required, accountId));
            }
            if (!found) {
                results.add(ClosureDependencyResult.unavailable(required,
                        "dependency checker not configured (A02 has no payment/clearing integration)"));
            }
        }
        return List.copyOf(results);
    }

    private ClosureDependencyResult safeCheck(ClosureDependencyChecker checker, String requiredName, String accountId) {
        try {
            ClosureDependencyResult result = checker.check(accountId);
            if (result == null || result.state() == null) {
                return ClosureDependencyResult.unavailable(requiredName, "dependency checker returned no result");
            }
            return new ClosureDependencyResult(requiredName, result.state(),
                    result.detail() == null ? "" : result.detail());
        } catch (RuntimeException ex) {
            return ClosureDependencyResult.unavailable(requiredName,
                    "dependency checker error: " + ex.getClass().getSimpleName());
        }
    }
}
