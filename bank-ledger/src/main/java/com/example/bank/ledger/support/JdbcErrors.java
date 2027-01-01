package com.example.bank.ledger.support;

/** 识别 MySQL 唯一键冲突的具体约束名（消息形如 for key 'table.key_name'）。 */
public final class JdbcErrors {

    private JdbcErrors() {
    }

    public static boolean isDuplicateOn(Throwable error, String keyName) {
        Throwable current = error;
        while (current != null) {
            String message = current.getMessage();
            if (message != null && message.contains(keyName)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /** 仅 ledger_command 主键冲突代表幂等键竞争；其他唯一键/约束冲突不得按幂等冲突处理。 */
    public static boolean isLedgerCommandDuplicate(Throwable error) {
        return isDuplicateOn(error, "ledger_command.PRIMARY");
    }
}
