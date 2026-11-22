package com.hybrid.blockchain;

import com.hybrid.blockchain.consensus.PBFTConsensus;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [HC-129] Votes, block signatures and checkpoint signatures carry the network id: a signature
 * made on one network (test) does not verify on another (production) with the same keys.
 */
class ChainIdDomainTest {

    @Test
    void theNetworkIdIsPartOfEverySignedConsensusDigest() {
        int here = Config.NETWORK_ID;
        int other = here + 1;

        PBFTConsensus.PBFTMessage vote = new PBFTConsensus.PBFTMessage(PBFTConsensus.Phase.COMMIT, 0, 5, "aa".repeat(32), "v");
        assertThat(PBFTConsensus.PBFTMessage.signingDigest(vote, here))
                .isNotEqualTo(PBFTConsensus.PBFTMessage.signingDigest(vote, other));

        Block b = new Block(5, 1, new ArrayList<>(), "00".repeat(32), 4, "11".repeat(32));
        b.setValidatorId("v");
        assertThat(b.signingDigest(here)).isNotEqualTo(b.signingDigest(other));
        assertThat(b.signingDigest()).isEqualTo(b.signingDigest(here));

        Checkpoint cp = new Checkpoint(5, "aa".repeat(32), "bb".repeat(32), "cc".repeat(32), 1, new HashMap<>());
        assertThat(cp.computeCheckpointHash(here)).isNotEqualTo(cp.computeCheckpointHash(other));
        assertThat(cp.computeCheckpointHash()).isEqualTo(cp.computeCheckpointHash(here));
    }
}
