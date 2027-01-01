package com.example.bank.ledger.domain;

/**
 * 金额边界（单位：分，Java long / MySQL BIGINT）。
 *
 * <p>单条分录金额必须大于 0 且不超过 {@link #MAX_AMOUNT_FEN}；借贷合计用
 * {@link Math#addExact(long, long)} 校验溢出。上限用于把“金额越界”显式拒绝在入口，
 * 而不是依赖 long 静默溢出。</p>
 */
public final class AmountLimits {

    /** 单条分录金额上限：10^18 分。 */
    public static final long MAX_AMOUNT_FEN = 1_000_000_000_000_000_000L;

    private AmountLimits() {
    }
}
