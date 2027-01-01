package com.example.bank.contracts;

/** 令牌校验失败。code 为稳定原因码：MALFORMED / BAD_SIGNATURE / BAD_ISSUER / BAD_AUDIENCE / TOKEN_EXPIRED / SERVER_CONFIG。 */
public class TokenException extends RuntimeException {

    private final String code;

    public TokenException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
