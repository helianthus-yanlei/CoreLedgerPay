package com.example.bank.contracts;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A04 身份协议单元测试：签发/校验、签名篡改、签发者、受众、过期、未来签发时间、密钥强度。 */
class TokenCodecTest {

    private static final String SECRET = "synthetic-unit-test-secret-0123456789";

    private PrincipalClaims claims(long iat, long exp, String iss, Set<String> aud) {
        return new PrincipalClaims("P-ENT-A-01", "T-ENT-A", "USER", Set.of("ENTERPRISE_OPERATOR"),
                Set.of("CUST-A"), Set.of("ACC-A"), "jti-1", 3L, iat, exp, iss, aud);
    }

    @Test
    void roundTripKeepsClaimsAndValidatesAudience() {
        long now = 1_800_000_000L;
        String token = TokenCodec.sign(claims(now - 5, now + 120, "bank-iam", Set.of("bank-gateway", "bank-ledger")), SECRET);
        PrincipalClaims v = TokenCodec.verify(token, SECRET, "bank-iam", "bank-ledger", now);
        assertEquals("P-ENT-A-01", v.sub());
        assertEquals("T-ENT-A", v.tenantId());
        assertEquals(Set.of("ACC-A"), v.accountIds());
        assertEquals(3L, v.authzVersion());
        assertTrue(token.split("\\.").length == 3);
    }

    @Test
    void tamperedSignatureOrPayloadIsRejected() {
        long now = 1_800_000_000L;
        String token = TokenCodec.sign(claims(now - 5, now + 120, "bank-iam", Set.of("bank-ledger")), SECRET);
        String tampered = token.substring(0, token.length() - 2) + (token.endsWith("AA") ? "BB" : "AA");
        assertThrows(TokenException.class, () -> TokenCodec.verify(tampered, SECRET, "bank-iam", "bank-ledger", now));
        String[] parts = token.split("\\.");
        String forgedPayload = parts[0] + "." + parts[1].substring(0, parts[1].length() - 1) + (parts[1].endsWith("A") ? "B" : "A") + "." + parts[2];
        TokenException ex = assertThrows(TokenException.class, () -> TokenCodec.verify(forgedPayload, SECRET, "bank-iam", "bank-ledger", now));
        assertEquals("BAD_SIGNATURE", ex.getCode());
    }

    @Test
    void expiredAndFutureIssuedTokensAreRejected() {
        long now = 1_800_000_000L;
        String expired = TokenCodec.sign(claims(now - 120, now - 1, "bank-iam", Set.of("bank-ledger")), SECRET);
        assertEquals("TOKEN_EXPIRED", assertThrows(TokenException.class, () -> TokenCodec.verify(expired, SECRET, "bank-iam", "bank-ledger", now)).getCode());
        String future = TokenCodec.sign(claims(now + 600, now + 900, "bank-iam", Set.of("bank-ledger")), SECRET);
        assertEquals("MALFORMED", assertThrows(TokenException.class, () -> TokenCodec.verify(future, SECRET, "bank-iam", "bank-ledger", now)).getCode());
    }

    @Test
    void wrongAudienceOrIssuerOrSecretIsRejected() {
        long now = 1_800_000_000L;
        String token = TokenCodec.sign(claims(now - 5, now + 120, "bank-iam", Set.of("bank-payment")), SECRET);
        assertEquals("BAD_AUDIENCE", assertThrows(TokenException.class, () -> TokenCodec.verify(token, SECRET, "bank-iam", "bank-ledger", now)).getCode());
        String other = TokenCodec.sign(claims(now - 5, now + 120, "evil-issuer", Set.of("bank-ledger")), SECRET);
        assertEquals("BAD_ISSUER", assertThrows(TokenException.class, () -> TokenCodec.verify(other, SECRET, "bank-iam", "bank-ledger", now)).getCode());
        String good = TokenCodec.sign(claims(now - 5, now + 120, "bank-iam", Set.of("bank-ledger")), SECRET);
        assertEquals("BAD_SIGNATURE", assertThrows(TokenException.class, () -> TokenCodec.verify(good, "another-synthetic-secret-987654", "bank-iam", "bank-ledger", now)).getCode());
    }

    @Test
    void weakOrMissingSecretIsRejected() {
        TokenException ex = assertThrows(TokenException.class, () -> TokenCodec.verify("a.b.c", "", "bank-iam", "bank-ledger", 1L));
        assertEquals("SERVER_CONFIG", ex.getCode());
        assertThrows(TokenException.class, () -> TokenCodec.sign(claims(1L, 2L, "bank-iam", Set.of("bank-ledger")), "short"));
    }
}
