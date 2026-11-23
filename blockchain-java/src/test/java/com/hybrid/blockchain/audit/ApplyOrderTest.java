package com.hybrid.blockchain.audit;

import com.hybrid.blockchain.Block;
import com.hybrid.blockchain.Crypto;
import com.hybrid.blockchain.OpCode;
import com.hybrid.blockchain.TestKeyPair;
import com.hybrid.blockchain.Transaction;
import com.hybrid.blockchain.testutil.TestTransactionFactory;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [HC-190] Found while wiring the UTXO ledger (HC-176): the leader simulated a block in mempool
 * order (fee density across senders) but every node applies it sorted by (sender, nonce). For
 * transactions whose result depends on their order (two callers writing one contract slot), the
 * leader's state root differed from the one every validator computes: the block was refused, the
 * transactions stayed in the mempool, and every next leader built the same invalid block.
 */
class ApplyOrderTest {

    /** slot 0 := CALLER (the last caller wins). */
    private static byte[] lastWriterWins() {
        ByteArrayOutputStream c = new ByteArrayOutputStream();
        c.write(OpCode.PUSH.getByte());
        for (int i = 0; i < 8; i++) c.write(0);
        c.write(OpCode.CALLER.getByte());
        c.write(OpCode.SSTORE.getByte());
        c.write(OpCode.STOP.getByte());
        return c.toByteArray();
    }

    @Test
    void orderDependentTransactionsFromTwoSendersMakeAValidBlock() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair a = new TestKeyPair(19001), b = new TestKeyPair(19002);
            for (TestKeyPair k : new TestKeyPair[]{a, b})
                while (f.chain.getState().getBalance(k.getAddress()) < 1000) f.fund(k.getAddress());
            long n = f.chain.getNonce(a.getAddress());
            f.chain.addTransaction(TestTransactionFactory.createContractCreation(a, lastWriterWins(), 200, n + 1));
            f.propose();
            String contract = Crypto.deriveAddress(Crypto.hash((a.getAddress() + (n + 1)).getBytes()));

            // fee order is the reverse of the (sender) apply order
            TestKeyPair first = a.getAddress().compareTo(b.getAddress()) < 0 ? a : b;
            TestKeyPair second = first == a ? b : a;
            long base = Math.max(5, f.chain.getCurrentBaseFee());
            Transaction low = TestTransactionFactory.createContractCall(first, contract, new byte[0], 0, base + 50,
                    f.chain.getNonce(first.getAddress()) + 1);
            Transaction high = TestTransactionFactory.createContractCall(second, contract, new byte[0], 0, base + 400,
                    f.chain.getNonce(second.getAddress()) + 1);
            f.chain.addTransaction(low);
            f.chain.addTransaction(high);

            long h = f.chain.getHeight();
            Block b1 = f.propose();   // threw "Invalid state root" before
            assertThat(f.chain.getHeight()).isEqualTo(h + 1);
            assertThat(b1.getTransactions()).anyMatch(t -> t.getId().equals(low.getId()))
                    .anyMatch(t -> t.getId().equals(high.getId()));
        }
    }
}
