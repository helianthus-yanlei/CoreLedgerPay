package com.example.bank.crypto;

import org.bouncycastle.asn1.gm.GMNamedCurves;
import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.crypto.engines.SM2Engine;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.params.ParametersWithRandom;
import org.bouncycastle.crypto.signers.SM2Signer;

import java.math.BigInteger;
import java.security.SecureRandom;

/**
 * SM2（sm2p256v1）：SM3withSM2 签名/验签与独立 SM2 公钥加密/私钥解密（仅用于封装随机 SM4 会话密钥）。
 * 公钥编码：未压缩点 65 字节（04||X||Y）；私钥 32 字节大端。签名输出 DER（标准 SM2 签名编码）。
 */
public final class Sm2 {

    private static final X9ECParameters X9 = GMNamedCurves.getByName("sm2p256v1");
    private static final ECDomainParameters DOMAIN = new ECDomainParameters(X9.getCurve(), X9.getG(), X9.getN(), X9.getH());
    private static final SecureRandom RANDOM = new SecureRandom();

    private Sm2() {
    }

    public record KeyPair(byte[] privateKey, byte[] publicKey) {
    }

    public static KeyPair generate() {
        BigInteger d = new BigInteger(1, Sm3.randomBytes(32)).mod(DOMAIN.getN().subtract(BigInteger.ONE)).add(BigInteger.ONE);
        byte[] priv = toFixed(d.toByteArray(), 32);
        ECPublicKeyParameters q = new ECPublicKeyParameters(DOMAIN.getG().multiply(d).normalize(), DOMAIN);
        return new KeyPair(priv, q.getQ().getEncoded(false));
    }

    private static byte[] toFixed(byte[] in, int len) {
        byte[] out = new byte[len];
        int copy = Math.min(in.length, len);
        System.arraycopy(in, in.length - copy, out, len - copy, copy);
        return out;
    }

    private static ECPrivateKeyParameters priv(byte[] privateKey) {
        return new ECPrivateKeyParameters(new BigInteger(1, privateKey), DOMAIN);
    }

    private static ECPublicKeyParameters pub(byte[] publicKey) {
        return new ECPublicKeyParameters(DOMAIN.getCurve().decodePoint(publicKey), DOMAIN);
    }

    public static byte[] sign(byte[] privateKey, byte[] message) {
        try {
            SM2Signer signer = new SM2Signer();
            signer.init(true, new ParametersWithRandom(priv(privateKey), RANDOM));
            signer.update(message, 0, message.length);
            return signer.generateSignature();
        } catch (Exception e) {
            throw new CryptoException("SIGN_FAILED", "SM2 签名失败");
        }
    }

    public static boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
        try {
            SM2Signer signer = new SM2Signer();
            signer.init(false, pub(publicKey));
            signer.update(message, 0, message.length);
            return signer.verifySignature(signature);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** SM2 加密（C1C3C2 新格式），用于密钥封装。 */
    public static byte[] encrypt(byte[] publicKey, byte[] plaintext) {
        try {
            SM2Engine engine = new SM2Engine(SM2Engine.Mode.C1C3C2);
            engine.init(true, new ParametersWithRandom(pub(publicKey), RANDOM));
            return engine.processBlock(plaintext, 0, plaintext.length);
        } catch (Exception e) {
            throw new CryptoException("KEY_WRAP_FAILED", "SM2 密钥封装失败");
        }
    }

    public static byte[] decrypt(byte[] privateKey, byte[] ciphertext) {
        try {
            SM2Engine engine = new SM2Engine(SM2Engine.Mode.C1C3C2);
            engine.init(false, priv(privateKey));
            return engine.processBlock(ciphertext, 0, ciphertext.length);
        } catch (Exception e) {
            throw new CryptoException("KEY_UNWRAP_FAILED", "SM2 密钥解封装失败");
        }
    }
}
