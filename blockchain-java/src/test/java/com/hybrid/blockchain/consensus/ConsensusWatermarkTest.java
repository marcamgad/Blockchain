package com.hybrid.blockchain.consensus;

import com.hybrid.blockchain.TestKeyPair;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [HC-127] Consensus messages are kept only inside a window around the committed height and the
 * current view, and each commit prunes what fell below it.
 */
class ConsensusWatermarkTest {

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

    private static void prepares(PBFTConsensus p, long seq, String hash) {
        for (int s = 1; s <= 3; s++) {
            PBFTConsensus.PBFTMessage m = new PBFTConsensus.PBFTMessage(PBFTConsensus.Phase.PREPARE, p.getViewNumber(), seq, hash, K[s].getAddress());
            m.sign(K[s].getPrivateKey());
            p.addPrepareVote(seq, hash, K[s].getAddress(), m.signature);
        }
    }

    @Test
    void votesFarAboveTheCommittedHeightAreNotKept() {
        PBFTConsensus p = node();
        prepares(p, 1, "aa".repeat(32));
        assertThat(p.getQuorumHash(1, PBFTConsensus.Phase.PREPARE)).isEqualTo("aa".repeat(32));
        long far = PBFTConsensus.SEQ_HIGH_WATERMARK + 10;
        prepares(p, far, "bb".repeat(32));
        assertThat(p.getQuorumHash(far, PBFTConsensus.Phase.PREPARE)).isNull();
    }

    @Test
    void aCommitPrunesOldHeights() {
        PBFTConsensus p = node();
        prepares(p, 1, "aa".repeat(32));
        p.markCommitted("cc".repeat(32), PBFTConsensus.SEQ_KEEP + 5, K[0].getAddress());
        assertThat(p.getQuorumHash(1, PBFTConsensus.Phase.PREPARE)).isNull();
    }

    @Test
    void aRestartedNodeAcceptsVotesAtItsHeight() {
        PBFTConsensus p = node();
        p.recordCommittedHeight(5_000);   // Blockchain.init reports the tip
        prepares(p, 5_001, "dd".repeat(32));
        assertThat(p.getQuorumHash(5_001, PBFTConsensus.Phase.PREPARE)).isEqualTo("dd".repeat(32));
    }

    @Test
    void viewChangesFarAboveTheCurrentViewAreNotKept() {
        PBFTConsensus p = node();
        long far = PBFTConsensus.VIEW_HIGH_WATERMARK + 5;
        for (int s = 1; s <= 3; s++) {
            PBFTConsensus.PBFTMessage m = new PBFTConsensus.PBFTMessage(PBFTConsensus.Phase.VIEW_CHANGE, far, 0,
                    "VIEW_CHANGE_PROOF", K[s].getAddress());
            m.sign(K[s].getPrivateKey());
            p.addViewChangeVote(far, 0, K[s].getAddress(), m.signature);
        }
        assertThat(p.getViewNumber()).isZero();
    }
}
