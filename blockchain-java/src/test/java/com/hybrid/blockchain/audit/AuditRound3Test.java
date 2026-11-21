package com.hybrid.blockchain.audit;

import com.hybrid.blockchain.Block;
import com.hybrid.blockchain.TestKeyPair;
import com.hybrid.blockchain.Transaction;
import org.junit.jupiter.api.Test;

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
}
