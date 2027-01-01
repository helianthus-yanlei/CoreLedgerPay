package com.example.bank.ledger.support;

/**
 * 账号展示格式：对外一律掩码，完整合成账号只保存在数据库内部并与 accountId 关联。
 */
public final class AccountNumbers {

    private static final int PREFIX_KEEP = 2;
    private static final int SUFFIX_KEEP = 4;

    private AccountNumbers() {
    }

    /**
     * 掩码：保留前 2 位与后 4 位，其余替换为 *（A01 的 18 位合成账号形如 62************1234）。
     * 长度不足以同时保留前后缀时全部掩码。
     */
    public static String mask(String accountNo) {
        if (accountNo == null) {
            return null;
        }
        int length = accountNo.length();
        if (length <= PREFIX_KEEP + SUFFIX_KEEP) {
            return "*".repeat(length);
        }
        return accountNo.substring(0, PREFIX_KEEP)
                + "*".repeat(length - PREFIX_KEEP - SUFFIX_KEEP)
                + accountNo.substring(length - SUFFIX_KEEP);
    }
}
