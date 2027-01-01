package com.example.bank.crypto;

/** 稳定国密错误码（不携带明文、密钥、原始报文体）。 */
public class CryptoException extends RuntimeException {
    private final String code;

    public CryptoException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
