package com.hybrid.blockchain.consensus;

import com.hybrid.blockchain.TestKeyPair;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * [HC-131] A vote is verified against the view it was signed in, kept with that view, and never
 * reported as an invalid signature because the receiver is in another view.
 */
class VoteViewTest {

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

    private static byte[] sig(PBFTConsensus.Phase phase, long view, long seq, String hash, int signer) {
        PBFTConsensus.PBFTMessage m = new PBFTConsensus.PBFTMessage(phase, view, seq, hash, K[signer].getAddress());
        m.sign(K[signer].getPrivateKey());
        return m.signature;
    }

    @Test
    void aVoteFromTheNextViewIsKeptNotRejected() {
        PBFTConsensus p = node();   // still in view 0
        String h = "aa".repeat(32);
        for (int s = 1; s <= 3; s++)
            p.addCommitVote(1, 1, h, K[s].getAddress(), sig(PBFTConsensus.Phase.COMMIT, 1, 1, h, s));
        // the three view-1 COMMITs form a quorum in view 1, and a certificate of that view
        assertThat(p.getQuorumHash(1, PBFTConsensus.Phase.COMMIT)).isEqualTo(h);
        assertThat(p.buildCommitCertificate(1, h)).hasSize(3).allMatch(c -> c.view == 1);
    }

    @Test
    void aLateVoteFromAnOlderViewDoesNotReplaceANewerOne() {
        PBFTConsensus p = node();
        String h = "bb".repeat(32);
        p.addPrepareVote(2, 1, h, K[1].getAddress(), sig(PBFTConsensus.Phase.PREPARE, 2, 1, h, 1));
        p.addPrepareVote(2, 1, h, K[2].getAddress(), sig(PBFTConsensus.Phase.PREPARE, 2, 1, h, 2));
        p.addPrepareVote(1, 1, "cc".repeat(32), K[2].getAddress(), sig(PBFTConsensus.Phase.PREPARE, 1, 1, "cc".repeat(32), 2));
        p.addPrepareVote(2, 1, h, K[3].getAddress(), sig(PBFTConsensus.Phase.PREPARE, 2, 1, h, 3));
        assertThat(p.getQuorumHash(1, PBFTConsensus.Phase.PREPARE)).as("validator 2's view-2 vote still counts").isEqualTo(h);
    }

    @Test
    void aBadSignatureIsStillRejected() {
        PBFTConsensus p = node();
        String h = "dd".repeat(32);
        byte[] signedForView1 = sig(PBFTConsensus.Phase.PREPARE, 1, 1, h, 1);
        assertThatThrownBy(() -> p.addPrepareVote(2, 1, h, K[1].getAddress(), signedForView1))
                .isInstanceOf(SecurityException.class);
    }
}
