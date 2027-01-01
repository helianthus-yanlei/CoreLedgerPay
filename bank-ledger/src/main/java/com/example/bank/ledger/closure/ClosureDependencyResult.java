package com.example.bank.ledger.closure;

/** 单个销户依赖项的查证结果：CLEAR 已查清无未决；PENDING 存在未决（在途/待处理）；UNAVAILABLE 不可查（保持待核实）。 */
public record ClosureDependencyResult(String name, State state, String detail) {

    public enum State {
        CLEAR,
        PENDING,
        UNAVAILABLE
    }

    public static ClosureDependencyResult clear(String name, String detail) {
        return new ClosureDependencyResult(name, State.CLEAR, detail);
    }

    public static ClosureDependencyResult pending(String name, String detail) {
        return new ClosureDependencyResult(name, State.PENDING, detail);
    }

    public static ClosureDependencyResult unavailable(String name, String detail) {
        return new ClosureDependencyResult(name, State.UNAVAILABLE, detail);
    }
}
