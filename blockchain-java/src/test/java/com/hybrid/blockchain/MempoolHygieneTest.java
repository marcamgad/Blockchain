package com.hybrid.blockchain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * [HC-161] entries that can never be included used to stay in the mempool for ever (occupying
 * slots and counting against the sender's balance); [HC-162] admission re-encoded the whole pool.
 */
class MempoolHygieneTest {

    private static Transaction transfer(TestKeyPair k, long nonce, long fee) {
        return new Transaction.Builder().type(Transaction.Type.ACCOUNT).from(k.getAddress())
                .to("hb" + "22".repeat(20)).amount(1).fee(fee).nonce(nonce).sign(k.getPrivateKey(), k.getPublicKey());
    }

    @Test
    @DisplayName("[HC-161] entries whose nonce is already committed are purged after a block")
    void committedNoncesArePurged() {
        TestKeyPair k = new TestKeyPair(16101);
        AccountState committed = new AccountState();
        Mempool pool = new Mempool(100);
        pool.add(transfer(k, 1, 5));
        pool.add(transfer(k, 2, 5));
        pool.add(transfer(k, 3, 5));
        committed.ensure(k.getAddress());
        committed.setNonce(k.getAddress(), 2);   // nonces 1 and 2 were committed by OTHER transactions
        assertThat(pool.purgeStale(committed, System.currentTimeMillis())).isEqualTo(2);
        assertThat(pool.size()).isEqualTo(1);
        assertThat(pool.pendingFrom(k.getAddress())).extracting(Transaction::getNonce).containsExactly(3L);
    }

    @Test
    @DisplayName("[HC-161] an entry that never becomes ready expires")
    void neverReadyEntriesExpire() {
        TestKeyPair k = new TestKeyPair(16102);
        AccountState committed = new AccountState();
        Mempool pool = new Mempool(100);
        pool.add(transfer(k, 5, 5));   // a gap: nonces 1..4 never arrive
        long later = System.currentTimeMillis() + Mempool.TX_TTL_MS + 1;
        assertThat(pool.purgeStale(committed, later)).isEqualTo(1);
        assertThat(pool.size()).isZero();
    }

    @Test
    @DisplayName("[HC-162] a replacement needs a 10 % higher fee")
    void replacementNeedsAMeaningfulBump() {
        TestKeyPair k = new TestKeyPair(16103);
        Mempool pool = new Mempool(100);
        pool.add(transfer(k, 1, 100));
        assertThatThrownBy(() -> pool.add(transfer(k, 1, 101))).hasMessageContaining("Replacement fee too low");
        pool.add(transfer(k, 1, 110));
        assertThat(pool.pendingFrom(k.getAddress())).extracting(Transaction::getFee).containsExactly(110L);
    }
}
