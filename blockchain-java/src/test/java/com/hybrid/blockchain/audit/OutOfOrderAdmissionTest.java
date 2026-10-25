package com.hybrid.blockchain.audit;

import com.hybrid.blockchain.Block;
import com.hybrid.blockchain.Config;
import com.hybrid.blockchain.TestKeyPair;
import com.hybrid.blockchain.Transaction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * [HC-121] Found by the IoT lab run of 2026-10-25: a node that received one sender's transactions
 * out of order (gossip gives no order) refused every one after a gap ("Invalid nonce: expected 1
 * got 3"), so a chain of transactions was complete only on the node it was submitted to. A pending
 * transaction may now carry any nonce above the committed one, within MAX_NONCE_GAP and not taken by
 * another pending transaction; blocks still take each sender's contiguous prefix only.
 */
class OutOfOrderAdmissionTest {

    @Test
    @DisplayName("nonces 3, 1, 2 arriving in that order are all admitted and included in order")
    void outOfOrderArrivalIsAdmitted() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair a = new TestKeyPair(12101), b = new TestKeyPair(12102);
            f.fund(a.getAddress());
            long n = f.chain.getNonce(a.getAddress()), fee = Math.max(1, f.chain.getCurrentBaseFee());
            Transaction t1 = LedgerPoCFixture.transfer(a, b.getAddress(), 1, fee, n + 1);
            Transaction t2 = LedgerPoCFixture.transfer(a, b.getAddress(), 2, fee, n + 2);
            Transaction t3 = LedgerPoCFixture.transfer(a, b.getAddress(), 3, fee, n + 3);
            f.chain.addTransaction(t3);   // ahead of a gap: waits
            Block early = f.propose();
            assertThat(early.getTransactions()).as("nothing ready while n+1 is missing").noneMatch(t -> t.getId().equals(t3.getId()));
            f.chain.addTransaction(t1);
            f.chain.addTransaction(t2);
            f.propose();
            assertThat(f.chain.getState().getBalance(b.getAddress())).isEqualTo(6);
            assertThat(f.chain.getNonce(a.getAddress())).isEqualTo(n + 3);
        }
    }

    @Test
    @DisplayName("still refused: a nonce already used, already pending, or beyond MAX_NONCE_GAP")
    void boundsStillHold() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair a = new TestKeyPair(12103), b = new TestKeyPair(12104);
            f.fund(a.getAddress());
            long n = f.chain.getNonce(a.getAddress()), fee = Math.max(1, f.chain.getCurrentBaseFee());
            f.chain.addTransaction(LedgerPoCFixture.transfer(a, b.getAddress(), 1, fee, n + 2));
            assertThatThrownBy(() -> f.chain.addTransaction(LedgerPoCFixture.transfer(a, b.getAddress(), 9, fee, n + 2)))
                    .as("same nonce as a pending tx").hasMessageContaining("nonce");
            assertThatThrownBy(() -> f.chain.addTransaction(LedgerPoCFixture.transfer(a, b.getAddress(), 1, fee, n)))
                    .as("already committed").hasMessageContaining("nonce");
            assertThatThrownBy(() -> f.chain.addTransaction(LedgerPoCFixture.transfer(a, b.getAddress(), 1, fee, n + Config.MAX_NONCE_GAP + 1)))
                    .as("beyond the gap").hasMessageContaining("once");
        }
    }
}
