package com.hybrid.blockchain.audit;

import com.hybrid.blockchain.Block;
import com.hybrid.blockchain.Crypto;
import com.hybrid.blockchain.OpCode;
import com.hybrid.blockchain.TestKeyPair;
import com.hybrid.blockchain.Transaction;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Regression tests for the findings of the 2026-11 total-coverage audit (HC-123 to HC-187,
 * {@code audit/AUDIT_REPORT.md}). Each test failed on the code before its fix.
 */
class AuditRound3Test {

    /** [HC-141] The only transaction without a sender is the block's single MINT. */
    @Test
    void hc141_senderlessAccountTransferIsRejectedInABlock() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair thief = new TestKeyPair(14101);
            f.fund(thief.getAddress());
            long supplyBefore = LedgerPoCFixture.totalSupply(f.chain);
            int heightBefore = f.chain.getHeight();
            Transaction free = new Transaction.Builder().type(Transaction.Type.ACCOUNT)
                    .to(thief.getAddress()).amount(1_000_000_000_000L).build();   // no sender, no signature
            Block b = f.build(List.of(free), 0);

            assertThat(catchThrowable(() -> f.chain.validateBlock(b))).as("pre-vote check").isNotNull();
            assertThat(catchThrowable(() -> f.commitAndApply(b))).as("apply").isNotNull();
            assertThat(LedgerPoCFixture.totalSupply(f.chain)).isEqualTo(supplyBefore);
            assertThat(f.chain.getHeight()).isEqualTo(heightBefore);
        }
    }

    /** The VM's address key: first 8 bytes of SHA-256(address), as Blockchain fills the registry. */
    static long key(String address) {
        return ByteBuffer.wrap(Crypto.hash(address.getBytes(StandardCharsets.UTF_8)), 0, 8).getLong();
    }

    /** Longs become PUSH &lt;8 bytes&gt;; OpCodes are emitted as-is. */
    static byte[] code(Object... ops) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (Object o : ops) {
            if (o instanceof OpCode) {
                b.write(((OpCode) o).getByte());
            } else {
                b.write(OpCode.PUSH.getByte());
                b.writeBytes(ByteBuffer.allocate(8).putLong((Long) o).array());
            }
        }
        return b.toByteArray();
    }

    /** [HC-142] Transaction data is never run as code at an address that has no code. */
    @Test
    void hc142_aCallToAnAddressWithoutCodeCannotMoveItsBalance() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair victim = new TestKeyPair(14201), attacker = new TestKeyPair(14202);
            f.fund(victim.getAddress());
            f.fund(attacker.getAddress());
            long victimBefore = f.chain.getState().getBalance(victim.getAddress());
            // CALL pops: gas, to, value, inOffset, inLen, outOffset, outLen (pushed in reverse)
            byte[] bytecode = code(0L, 0L, 0L, 0L, victimBefore, key(attacker.getAddress()), 0L, OpCode.CALL, OpCode.STOP);
            long fee = Math.max(1, f.chain.getCurrentBaseFee());
            Transaction tx = new Transaction.Builder().type(Transaction.Type.CONTRACT).from(attacker.getAddress())
                    .to(victim.getAddress()).amount(0).fee(fee).nonce(f.chain.getNonce(attacker.getAddress()) + 1)
                    .data(bytecode).sign(attacker.getPrivateKey(), attacker.getPublicKey());

            assertThat(catchThrowable(() -> f.chain.addTransaction(tx))).as("admission").isNotNull();
            // a proposer that includes it anyway: the block must not move the victim's balance
            Block b = f.build(List.of(tx), 0);
            catchThrowable(() -> f.commitAndApply(b));
            assertThat(f.chain.getState().getBalance(victim.getAddress())).isEqualTo(victimBefore);
        }
    }

    /** [HC-142] The amount of a contract call moves from the sender to the contract. */
    @Test
    void hc142_aContractCallMovesItsAmount() throws Exception {
        try (LedgerPoCFixture f = new LedgerPoCFixture()) {
            TestKeyPair user = new TestKeyPair(14203);
            f.fund(user.getAddress());
            long fee = Math.max(1, f.chain.getCurrentBaseFee());
            long n = f.chain.getNonce(user.getAddress());
            f.chain.addTransaction(new Transaction.Builder().type(Transaction.Type.CONTRACT).from(user.getAddress())
                    .amount(0).fee(fee).nonce(++n).data(code(OpCode.STOP))
                    .sign(user.getPrivateKey(), user.getPublicKey()));
            f.propose();
            String contract = f.chain.getState().getAllAddresses().stream()
                    .filter(a -> f.chain.getState().getAccount(a) != null && f.chain.getState().getAccount(a).getCode() != null)
                    .findFirst().orElseThrow();
            long userBefore = f.chain.getState().getBalance(user.getAddress());
            fee = Math.max(1, f.chain.getCurrentBaseFee());
            f.chain.addTransaction(new Transaction.Builder().type(Transaction.Type.CONTRACT).from(user.getAddress())
                    .to(contract).amount(7).fee(fee).nonce(++n).data(new byte[0])
                    .sign(user.getPrivateKey(), user.getPublicKey()));
            f.propose();
            assertThat(f.chain.getState().getBalance(contract)).isEqualTo(7);
            assertThat(f.chain.getState().getBalance(user.getAddress())).isEqualTo(userBefore - 7 - fee);
        }
    }
}
