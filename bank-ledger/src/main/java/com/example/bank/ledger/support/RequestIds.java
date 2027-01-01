package com.example.bank.ledger.support;

import com.example.bank.ledger.domain.LedgerException;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 请求标识的格式校验与缺省值。A01 尚无鉴权（A04 接入身份），clientId 仅作为幂等键的一部分，
 * 由调用方通过 X-Client-Id 传入。
 */
public final class RequestIds {

    public static final String DEFAULT_CLIENT_ID = "default-client";

    private static final Pattern SHORT_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern JOURNAL_TYPE = Pattern.compile("[A-Z][A-Z0-9_]{1,31}");
    /**
     * 显式模拟证件引用：必须以 SIM- 开头，后缀 4-60 位字母、数字或 ._-，且必须包含字母、
     * 不能是纯数字或证件号形态（15/18 位数字、17 位数字+数字或 X）。真实证件/卡号形态一律拒绝。
     */
    private static final Pattern CREDENTIAL_REF = Pattern.compile("SIM-[A-Za-z0-9._-]{4,60}");
    private static final Pattern DIGITS_ONLY = Pattern.compile("[0-9]+");
    private static final Pattern LETTER = Pattern.compile("[A-Za-z]");
    private static final Pattern ID_SHAPED = Pattern.compile("[0-9]{15}|[0-9]{17}[0-9Xx]|[0-9]{18}");
    private static final String CREDENTIAL_REF_MESSAGE =
            "credentialRef 必须为明确的模拟引用：SIM- 加 4-60 位字母、数字或 ._-，且含字母、非证件号形态（仅合成标识，不接收真实证件信息）";
    private static final Pattern ACCOUNT_ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern SUBJECT_CODE = Pattern.compile("[0-9]{4}");
    /** 合成柜员引用（A02 本地合成身份，A04 接入鉴权后替换）。 */
    private static final Pattern TELLER_REF = Pattern.compile("TELLER-[A-Za-z0-9][A-Za-z0-9._-]{1,44}");
    /** 合成审批引用（账户限制、冻结/解冻、销户审批）。 */
    private static final Pattern APPROVAL_REF = Pattern.compile("APR-[A-Za-z0-9][A-Za-z0-9._-]{3,50}");
    /** 合成柜面授权/实收引用（现金存取）。 */
    private static final Pattern AUTHORIZATION_REF = Pattern.compile("AUTH-[A-Za-z0-9][A-Za-z0-9._-]{3,50}");
    /** 合成交付确认引用。 */
    private static final Pattern CONFIRMATION_REF = Pattern.compile("CONF-[A-Za-z0-9][A-Za-z0-9._-]{3,50}");

    private RequestIds() {
    }

    /** HTTP 入口：缺省为 default-client；提供但非法时拒绝。 */
    public static String resolveClientId(String headerValue, String bizNo) {
        if (headerValue == null || headerValue.isBlank()) {
            return DEFAULT_CLIENT_ID;
        }
        return require(SHORT_ID, headerValue, "X-Client-Id 非法", bizNo);
    }

    /** HTTP 入口：缺省生成新的 traceId；提供但非法时拒绝。 */
    public static String resolveTraceId(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            return UUID.randomUUID().toString();
        }
        return require(SHORT_ID, headerValue, "X-Trace-Id 非法", null);
    }

    /** 内部服务调用：必须显式提供合法的 clientId。 */
    public static String requireClientId(String value, String bizNo) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("clientId 不能为空", bizNo);
        }
        return require(SHORT_ID, value, "clientId 非法", bizNo);
    }

    /** 内部服务调用/HTTP 解析后：必须显式提供合法的 traceId。 */
    public static String requireTraceId(String value) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("traceId 不能为空", null);
        }
        return require(SHORT_ID, value, "traceId 非法", null);
    }

    public static String requireBizNo(String value) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("业务号不能为空", null);
        }
        return require(SHORT_ID, value, "业务号仅允许 1-64 位字母、数字、._-", value);
    }

    public static String requireJournalType(String value, String bizNo) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("journalType 不能为空", bizNo);
        }
        if (!JOURNAL_TYPE.matcher(value).matches()) {
            throw LedgerException.invalid("journalType 仅允许大写字母、数字、下划线（2-32 位且以字母开头）", bizNo);
        }
        return value;
    }

    public static String requireCredentialRef(String value, String bizNo) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("credentialRef 不能为空", bizNo);
        }
        if (!CREDENTIAL_REF.matcher(value).matches()) {
            throw LedgerException.invalid(CREDENTIAL_REF_MESSAGE, bizNo);
        }
        String suffix = value.substring("SIM-".length());
        if (DIGITS_ONLY.matcher(suffix).matches() || !LETTER.matcher(suffix).find()
                || ID_SHAPED.matcher(suffix).matches()) {
            throw LedgerException.invalid(CREDENTIAL_REF_MESSAGE, bizNo);
        }
        return value;
    }

    public static String requireAccountId(String value, String bizNo) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("accountId 不能为空", bizNo);
        }
        return require(ACCOUNT_ID, value, "accountId 非法", bizNo);
    }

    public static String requireSubjectCode(String value, String bizNo) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("subjectCode 不能为空", bizNo);
        }
        return require(SUBJECT_CODE, value, "subjectCode 必须为 4 位数字", bizNo);
    }

    public static String requireTellerId(String value) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("tellerId 不能为空", null);
        }
        return require(TELLER_REF, value, "tellerId 必须为合成柜员引用 TELLER-…", null);
    }

    public static String requireApprovalRef(String value, String bizNo) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("审批引用不能为空", bizNo);
        }
        return require(APPROVAL_REF, value, "审批引用必须为合成格式 APR-…", bizNo);
    }

    public static String requireAuthorizationRef(String value, String bizNo) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("authorizationRef 不能为空", bizNo);
        }
        return require(AUTHORIZATION_REF, value, "authorizationRef 必须为合成格式 AUTH-…", bizNo);
    }

    public static String requireConfirmationRef(String value, String bizNo) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("confirmationRef 不能为空", bizNo);
        }
        return require(CONFIRMATION_REF, value, "confirmationRef 必须为合成格式 CONF-…", bizNo);
    }

    public static String requireSessionId(String value, String bizNo) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("sessionId 不能为空", bizNo);
        }
        return require(ACCOUNT_ID, value, "sessionId 非法", bizNo);
    }

    public static String requireTillId(String value, String bizNo) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("tillId 不能为空", bizNo);
        }
        return require(ACCOUNT_ID, value, "tillId 非法", bizNo);
    }

    public static String requireHoldNo(String value) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid("holdNo 不能为空", null);
        }
        return require(SHORT_ID, value, "holdNo 仅允许 1-64 位字母、数字、._-", value);
    }

    /** 说明/原因等文本字段：非空、长度受限、不得含控制字符。错误消息不回显原值。 */
    public static String requireField(String value, int maxLength, String fieldName, String bizNo) {
        if (value == null || value.isBlank()) {
            throw LedgerException.invalid(fieldName + " 不能为空", bizNo);
        }
        if (value.length() > maxLength) {
            throw LedgerException.invalid(fieldName + " 长度不能超过 " + maxLength, bizNo);
        }
        for (int i = 0; i < value.length(); i++) {
            if (Character.isISOControl(value.charAt(i))) {
                throw LedgerException.invalid(fieldName + " 不能包含控制字符", bizNo);
            }
        }
        return value;
    }

    private static String require(Pattern pattern, String value, String message, String bizNo) {
        if (!pattern.matcher(value).matches()) {
            throw LedgerException.invalid(message, bizNo);
        }
        return value;
    }
}
