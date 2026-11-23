package com.hybrid.blockchain.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hybrid.blockchain.Block;
import com.hybrid.blockchain.Crypto;
import com.hybrid.blockchain.OpCode;
import com.hybrid.blockchain.TestKeyPair;
import com.hybrid.blockchain.Transaction;
import com.hybrid.blockchain.TransactionReceipt;
import com.hybrid.blockchain.testutil.TestTransactionFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * [HC-118] Found while testing the IoT ingress path: createBlock dropped a candidate whose execution
 * failed AFTER its fee and nonce were charged, but kept those changes in its simulation. The block
 * then committed to a state root no validator could reproduce ("Invalid state root"), and since
 * the transaction stayed in the mempool, every next leader built the same invalid block: one
 * failing IOT_MANAGEMENT transaction (e.g. a PROVISION) or one out-of-gas contract call stopped the
 * chain. Now a failed candidate leaves no trace in the simulation, and a charged failure is
 * included with its FAILED receipt, exactly as applyBlockInternal executes it.
 */
class FailedCandidateTest {

    @Test
    @DisplayName("[HC-145] a management transaction that fails in execution is charged and included, and blocks keep coming")
    void failedManagementTransactionIsCharged() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {   // no trusted manufacturer: every PROVISION fails
            TestKeyPair owner = new TestKeyPair(11801), other = new TestKeyPair(11802);
            f.fund(owner.getAddress());
            long fee = Math.max(1, f.chain.getCurrentBaseFee());
            Transaction provision = new Transaction.Builder().type(Transaction.Type.IOT_MANAGEMENT).from(owner.getAddress())
                    .to("dev-x").fee(fee).nonce(f.chain.getNonce(owner.getAddress()) + 1)
                    .data(new ObjectMapper().writeValueAsBytes(Map.of("action", "PROVISION", "deviceId", "dev-x",
                            "manufacturer", "nobody", "model", "m", "devicePublicKey", "02" + "11".repeat(32),
                            "manufacturerSignature", "00".repeat(64))))
                    .sign(owner.getPrivateKey(), owner.getPublicKey());
            f.chain.addTransaction(provision);
            long balanceBefore = f.chain.getState().getBalance(owner.getAddress());

            long h = f.chain.getHeight();
            Block b = f.propose();
            assertThat(f.chain.getHeight()).as("the block is valid").isEqualTo(h + 1);
            // [HC-145] it used to be dropped for free (fee and nonce untouched) while the leader paid a
            // full re-simulation for it. Now it is a charged failure: included with a FAILED receipt.
            assertThat(b.getTransactions()).anyMatch(t -> t.getId().equals(provision.getId()));
            assertThat(f.chain.getStorage().loadReceipt(provision.getTxid()).getStatus()).isEqualTo(TransactionReceipt.STATUS_FAILED);
            assertThat(f.chain.getNonce(owner.getAddress())).as("nonce charged").isEqualTo(provision.getNonce());
            assertThat(f.chain.getState().getBalance(owner.getAddress())).as("fee charged").isEqualTo(balanceBefore - fee);
            assertThat(f.chain.getMempool().toArray()).noneMatch(t -> t.getId().equals(provision.getId()));
            assertThat(catchThrowable(() -> f.chain.getState().getLifecycleManager().getDeviceRecord("dev-x")))
                    .as("no device was left behind").isNotNull();

            // the owner's next nonce follows the charged one, and a transfer goes through
            Transaction pay = LedgerPoCFixture.transfer(owner, other.getAddress(), 5, fee, f.chain.getNonce(owner.getAddress()) + 1);
            f.chain.addTransaction(pay);
            f.propose();
            assertThat(f.chain.getState().getBalance(other.getAddress())).isEqualTo(5);
        }
    }

    @Test
    @DisplayName("an out-of-gas contract call is included with a FAILED receipt, and the block is valid")
    void chargedFailureIsIncluded() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair user = new TestKeyPair(11803);
            while (f.chain.getState().getBalance(user.getAddress()) < 300) f.fund(user.getAddress());   // a block reward each
            List<Byte> ops = new ArrayList<>();
            for (int i = 0; i < 100; i++) {   // 100 SSTOREs: far more gas than a fee of 5 buys
                ops.add(OpCode.PUSH.getByte());
                for (int j = 0; j < 7; j++) ops.add((byte) 0);
                ops.add((byte) i);
                ops.add(OpCode.PUSH.getByte());
                for (int j = 0; j < 8; j++) ops.add((byte) 0);
                ops.add(OpCode.SSTORE.getByte());
            }
            ops.add(OpCode.STOP.getByte());
            byte[] code = new byte[ops.size()];
            for (int i = 0; i < code.length; i++) code[i] = ops.get(i);
            long n = f.chain.getNonce(user.getAddress());
            f.chain.addTransaction(TestTransactionFactory.createContractCreation(user, code, 100, n + 1));
            f.propose();
            String contract = Crypto.deriveAddress(Crypto.hash((user.getAddress() + (n + 1)).getBytes()));

            long fee = Math.max(5, f.chain.getCurrentBaseFee());
            Transaction call = TestTransactionFactory.createContractCall(user, contract, new byte[0], 0, fee, n + 2);
            f.chain.addTransaction(call);
            long h = f.chain.getHeight();
            Block b = f.propose();
            assertThat(f.chain.getHeight()).as("the block is valid").isEqualTo(h + 1);
            assertThat(b.getTransactions()).anyMatch(t -> t.getId().equals(call.getId()));
            assertThat(f.chain.getStorage().loadReceipt(call.getTxid()).getStatus()).isEqualTo(TransactionReceipt.STATUS_FAILED);
            assertThat(f.chain.getNonce(user.getAddress())).as("nonce charged").isEqualTo(n + 2);
        }
    }
}
