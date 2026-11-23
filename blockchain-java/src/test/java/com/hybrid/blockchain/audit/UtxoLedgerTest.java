package com.hybrid.blockchain.audit;

import com.hybrid.blockchain.Block;
import com.hybrid.blockchain.Blockchain;
import com.hybrid.blockchain.TestKeyPair;
import com.hybrid.blockchain.Transaction;
import com.hybrid.blockchain.UTXOSet;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * [HC-176] The UTXO half of the ledger is usable: UTXO_DEPOSIT moves native balance into outputs,
 * a UTXO spend can pay outputs and withdraw to an account, supply is conserved, and the UTXO set
 * is covered by the block state root.
 */
class UtxoLedgerTest {

    @Test
    void depositSpendAndWithdraw() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair alice = new TestKeyPair(17601), bob = new TestKeyPair(17602), carol = new TestKeyPair(17603);
            while (f.chain.getState().getBalance(alice.getAddress()) < 100) f.fund(alice.getAddress());
            long fee = Math.max(1, f.chain.getCurrentBaseFee());
            long aliceBefore = f.chain.getState().getBalance(alice.getAddress());

            Transaction deposit = new Transaction.Builder().type(Transaction.Type.UTXO_DEPOSIT).from(alice.getAddress())
                    .amount(50).fee(fee).nonce(f.chain.getNonce(alice.getAddress()) + 1)
                    .addOutput(alice.getAddress(), 30).addOutput(bob.getAddress(), 20)
                    .sign(alice.getPrivateKey(), alice.getPublicKey());
            f.chain.addTransaction(deposit);
            Block b1 = f.propose();
            assertThat(b1.getTransactions()).anyMatch(t -> t.getId().equals(deposit.getId()));
            assertThat(f.chain.getState().getBalance(alice.getAddress())).isEqualTo(aliceBefore - 50 - fee);
            assertThat(f.chain.getUTXOSet().getBalance(bob.getAddress())).isEqualTo(20);
            assertThat(LedgerPoCFixture.totalSupply(f.chain)).as("balances + UTXO == total minted").isEqualTo(f.chain.getTotalMinted());

            // the block's state root covers the UTXO set
            assertThat(b1.getStateRoot()).isEqualTo(Blockchain.stateRoot(f.chain.getState(), f.chain.getUTXOSet()));
            assertThat(b1.getStateRoot()).isNotEqualTo(f.chain.getState().calculateStateRoot());
            UTXOSet other = UTXOSet.fromMap(f.chain.getUTXOSet().toJSON());
            other.addOutput("x", 0, carol.getAddress(), 1);
            assertThat(Blockchain.stateRoot(f.chain.getState(), other)).isNotEqualTo(b1.getStateRoot());

            // bob spends his output: 12 to carol (UTXO), 7 withdrawn to his account, fee from the inputs
            long bobFee = 1;
            Transaction spend = new Transaction.Builder().type(Transaction.Type.UTXO).from(bob.getAddress())
                    .to(bob.getAddress()).amount(7).fee(bobFee).addInput(deposit.getId(), 1).addOutput(carol.getAddress(), 12)
                    .sign(bob.getPrivateKey(), bob.getPublicKey());
            f.chain.addTransaction(spend);
            f.propose();
            assertThat(f.chain.getUTXOSet().getBalance(bob.getAddress())).isZero();
            assertThat(f.chain.getUTXOSet().getBalance(carol.getAddress())).isEqualTo(12);
            assertThat(f.chain.getState().getBalance(bob.getAddress())).isEqualTo(7);
            assertThat(LedgerPoCFixture.totalSupply(f.chain)).isEqualTo(f.chain.getTotalMinted());
        }
    }

    @Test
    void aDepositMustMatchItsOutputsAndBeFunded() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair alice = new TestKeyPair(17604);
            while (f.chain.getState().getBalance(alice.getAddress()) < 100) f.fund(alice.getAddress());
            long fee = Math.max(1, f.chain.getCurrentBaseFee());
            long n = f.chain.getNonce(alice.getAddress()) + 1;
            Transaction mismatched = new Transaction.Builder().type(Transaction.Type.UTXO_DEPOSIT).from(alice.getAddress())
                    .amount(10).fee(fee).nonce(n).addOutput(alice.getAddress(), 11).sign(alice.getPrivateKey(), alice.getPublicKey());
            assertThat(catchThrowable(() -> f.chain.addTransaction(mismatched))).hasMessageContaining("outputs");
            long tooMuch = f.chain.getState().getBalance(alice.getAddress()) + 1;
            Transaction unfunded = new Transaction.Builder().type(Transaction.Type.UTXO_DEPOSIT).from(alice.getAddress())
                    .amount(tooMuch).fee(fee).nonce(n).addOutput(alice.getAddress(), tooMuch).sign(alice.getPrivateKey(), alice.getPublicKey());
            assertThat(catchThrowable(() -> f.chain.addTransaction(unfunded))).isNotNull();
        }
    }

    @Test
    void aSpendCannotWithdrawMoreThanItsInputs() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair alice = new TestKeyPair(17605);
            while (f.chain.getState().getBalance(alice.getAddress()) < 100) f.fund(alice.getAddress());
            long fee = Math.max(1, f.chain.getCurrentBaseFee());
            Transaction deposit = new Transaction.Builder().type(Transaction.Type.UTXO_DEPOSIT).from(alice.getAddress())
                    .amount(10).fee(fee).nonce(f.chain.getNonce(alice.getAddress()) + 1).addOutput(alice.getAddress(), 10)
                    .sign(alice.getPrivateKey(), alice.getPublicKey());
            f.chain.addTransaction(deposit);
            f.propose();
            Transaction greedy = new Transaction.Builder().type(Transaction.Type.UTXO).from(alice.getAddress())
                    .to(alice.getAddress()).amount(10).fee(1).addInput(deposit.getId(), 0)
                    .sign(alice.getPrivateKey(), alice.getPublicKey());
            assertThat(catchThrowable(() -> f.chain.addTransaction(greedy))).hasMessageContaining("Insufficient UTXO input");
        }
    }
}
