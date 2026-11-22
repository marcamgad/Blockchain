package com.hybrid.blockchain;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [HC-148] Signature verification results are cached by the transaction's complete signed content
 * (never by the txid it carries): a second check of the same transaction costs no signature
 * verification, and any change to the body, a key or a signature is verified afresh.
 */
class SignatureCacheTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static Transaction signed(TestKeyPair k, long amount) {
        return new Transaction.Builder().type(Transaction.Type.ACCOUNT).from(k.getAddress()).to("hb" + "22".repeat(20))
                .amount(amount).fee(1).nonce(1).sign(k.getPrivateKey(), k.getPublicKey());
    }

    @SuppressWarnings("unchecked")
    private static Transaction reencoded(Transaction tx, String field, Object value) {
        Map<String, Object> raw = M.convertValue(tx, Map.class);
        raw.put(field, value);
        return M.convertValue(raw, Transaction.class);
    }

    @Test
    void aVerifiedTransactionIsNotVerifiedTwice() {
        Transaction tx = signed(new TestKeyPair(14801), 5);
        assertThat(tx.verify()).isTrue();
        long before = Transaction.signatureVerifications();
        assertThat(tx.verify()).isTrue();
        assertThat(reencoded(tx, "fee", tx.getFee()).verify()).as("same content, another object").isTrue();
        assertThat(Transaction.signatureVerifications() - before).isZero();
    }

    @Test
    void aChangedBodyOrSignatureIsVerifiedAgain() {
        Transaction tx = signed(new TestKeyPair(14802), 5);
        assertThat(tx.verify()).isTrue();
        // same signature, same txid field, different amount: must not ride on the cached result
        Transaction tampered = reencoded(tx, "amount", 5_000_000L);
        assertThat(tampered.verify()).isFalse();
        // another key's signature over the same body
        Transaction other = signed(new TestKeyPair(14803), 5);
        Map<String, Object> raw = M.convertValue(tx, Map.class);
        raw.put("signature", M.convertValue(other, Map.class).get("signature"));
        assertThat(M.convertValue(raw, Transaction.class).verify()).isFalse();
    }
}
