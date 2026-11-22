package com.hybrid.blockchain.consensus;

import com.hybrid.blockchain.TestKeyPair;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [HC-130] A VIEW_CHANGE is bound to the height it was cast at: once a later block is committed it
 * no longer counts, so isolated timeouts (or replayed old votes) cannot add up to a view change.
 */
class ViewChangeExpiryTest {

    private static final TestKeyPair[] K = {new TestKeyPair(1), new TestKeyPair(2), new TestKeyPair(3), new TestKeyPair(4)};
    private PBFTConsensus pbft;

    private PBFTConsensus node() {
        Map<String, byte[]> vs = new LinkedHashMap<>();
        for (TestKeyPair k : K) vs.put(k.getAddress(), k.getPublicKey());
        pbft = new PBFTConsensus(vs, K[0].getAddress(), K[0].getPrivateKey());
        return pbft;
    }

    @AfterEach
    void stop() {
        if (pbft != null) pbft.shutdown();
    }

    private static void vote(PBFTConsensus p, int signer, long newView, long lastSeq) {
        PBFTConsensus.PBFTMessage m = new PBFTConsensus.PBFTMessage(PBFTConsensus.Phase.VIEW_CHANGE, newView, lastSeq,
                "VIEW_CHANGE_PROOF", K[signer].getAddress());
        m.sign(K[signer].getPrivateKey());
        p.addViewChangeVote(newView, lastSeq, K[signer].getAddress(), m.signature);
    }

    @Test
    void votesCastBeforeACommitDoNotAddUp() {
        PBFTConsensus p = node();
        vote(p, 1, 1, 0);   // an isolated timeout
        p.markCommitted("aa".repeat(32), 1, K[0].getAddress());   // the chain moved on
        vote(p, 2, 1, 1);   // another isolated timeout, later
        vote(p, 3, 1, 0);   // a late (or replayed) vote from before that commit
        // if the stale votes of 1 and 3 still counted, they and 2 would reach f + 1 (join), then a quorum
        assertThat(p.getViewNumber()).as("one current vote; the others were stale").isZero();
    }

    @Test
    void currentVotesStillChangeTheView() {
        PBFTConsensus p = node();
        p.markCommitted("aa".repeat(32), 1, K[0].getAddress());
        vote(p, 1, 1, 1);
        vote(p, 2, 1, 1);
        vote(p, 3, 1, 1);
        assertThat(p.getViewNumber()).isEqualTo(1);
    }
}
