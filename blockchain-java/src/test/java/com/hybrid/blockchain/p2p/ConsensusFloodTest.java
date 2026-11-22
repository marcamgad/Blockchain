package com.hybrid.blockchain.p2p;

import com.hybrid.blockchain.TestKeyPair;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [HC-155] Proposals and consensus votes are relayed to every connected peer (low score included);
 * transactions keep the random fan-out.
 */
class ConsensusFloodTest {

    @Test
    void consensusMessagesReachEveryPeer() {
        PeerManager peers = new PeerManager();
        for (int i = 0; i < 7; i++) peers.addPeer("peer" + i, "10.0.0." + (i + 1), 6001);
        peers.updatePeerScore("peer6", -30);   // 20: connected, but below the gossip threshold of 30
        GossipEngine g = new GossipEngine(peers, 3);
        Set<String> reached = new HashSet<>();
        g.setRelayDispatcher((target, msg) -> reached.add(target.getId()));

        TestKeyPair k = new TestKeyPair(15501);
        byte[] vote = "{\"subtype\":\"PREPARE\",\"sequenceNumber\":5}".getBytes(StandardCharsets.UTF_8);
        assertThat(g.onMessageReceived(P2PMessage.create(k.getAddress(), k.getPrivateKey(), P2PMessage.Type.CONSENSUS, vote), "peer0")).isTrue();
        assertThat(reached).containsExactlyInAnyOrder("peer1", "peer2", "peer3", "peer4", "peer5", "peer6");

        reached.clear();
        byte[] tx = "{\"tx\":1}".getBytes(StandardCharsets.UTF_8);
        g.onMessageReceived(P2PMessage.create(k.getAddress(), k.getPrivateKey(), P2PMessage.Type.TRANSACTION, tx), "peer0");
        assertThat(reached).hasSizeLessThanOrEqualTo(3).doesNotContain("peer6");
    }
}
