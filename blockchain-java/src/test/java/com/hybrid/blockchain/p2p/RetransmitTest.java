package com.hybrid.blockchain.p2p;

import com.hybrid.blockchain.TestKeyPair;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [HC-188] A node re-sending its own message reaches the network again. A VIEW_CHANGE re-sent on
 * the next timeout is byte-identical to the first one (same view, height and RFC 6979 signature),
 * and the node's own duplicate check dropped it before it left: after a partition healed, every
 * validator re-sent its view-change vote into nothing and the chain stalled for good (live 7-node
 * run 2026-11-23, partition/healed).
 */
class RetransmitTest {

    @Test
    void anIdenticalOwnMessageIsSentAgain() {
        PeerManager peers = new PeerManager();
        for (int i = 0; i < 6; i++) peers.addPeer("peer" + i, "10.0.0." + (i + 1), 6001);
        GossipEngine g = new GossipEngine(peers, 3);
        List<String> sent = new ArrayList<>();
        g.setRelayDispatcher((target, msg) -> sent.add(target.getId()));
        AtomicInteger handled = new AtomicInteger();
        g.registerHandler(P2PMessage.Type.CONSENSUS, m -> handled.incrementAndGet());

        TestKeyPair k = new TestKeyPair(18801);
        byte[] vc = "{\"subtype\":\"VIEW_CHANGE\",\"newView\":2,\"lastSeq\":6}".getBytes(StandardCharsets.UTF_8);
        g.originate(P2PMessage.create(k.getAddress(), k.getPrivateKey(), P2PMessage.Type.CONSENSUS, vc));
        assertThat(sent).hasSize(6);
        sent.clear();

        g.originate(P2PMessage.create(k.getAddress(), k.getPrivateKey(), P2PMessage.Type.CONSENSUS, vc));
        assertThat(sent).as("the re-sent copy goes out again").hasSize(6);
        assertThat(handled.get()).as("but is handled locally once").isEqualTo(1);
    }

    @Test
    void aRelayedDuplicateIsStillDropped() {
        PeerManager peers = new PeerManager();
        for (int i = 0; i < 4; i++) peers.addPeer("peer" + i, "10.0.0." + (i + 1), 6001);
        GossipEngine g = new GossipEngine(peers, 3);
        List<String> sent = new ArrayList<>();
        g.setRelayDispatcher((target, msg) -> sent.add(target.getId()));

        TestKeyPair k = new TestKeyPair(18802);
        P2PMessage m = P2PMessage.create(k.getAddress(), k.getPrivateKey(), P2PMessage.Type.CONSENSUS,
                "{\"subtype\":\"PREPARE\"}".getBytes(StandardCharsets.UTF_8));
        assertThat(g.onMessageReceived(m, "peer0")).isTrue();
        sent.clear();
        assertThat(g.onMessageReceived(m, "peer1")).isFalse();
        assertThat(sent).isEmpty();
    }
}
