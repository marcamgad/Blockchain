package com.hybrid.blockchain;

import com.hybrid.blockchain.consensus.PBFTConsensus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [HC-135] Idle connections carry PINGs, and a peer that stays silent past the idle timeout is
 * dropped (its entry no longer swallows messages, and mesh dialling can replace it).
 */
class PeerKeepaliveTest {

    private static final TestKeyPair[] K = {new TestKeyPair(13501), new TestKeyPair(13502), new TestKeyPair(13503), new TestKeyPair(13504)};
    private final List<PeerNode> nodes = new ArrayList<>();
    private final List<PBFTConsensus> engines = new ArrayList<>();

    private PeerNode node(int i, int port) throws Exception {
        Map<String, byte[]> vs = new LinkedHashMap<>();
        for (TestKeyPair k : K) vs.put(k.getAddress(), k.getPublicKey());
        PBFTConsensus pbft = new PBFTConsensus(vs, K[i].getAddress(), K[i].getPrivateKey());
        engines.add(pbft);
        PeerNode n = new PeerNode(port, Mockito.mock(Blockchain.class), pbft, K[i].getPrivateKey());
        nodes.add(n);
        return n;
    }

    private static int freePort() throws Exception {
        try (java.net.ServerSocket s = new java.net.ServerSocket(0)) { return s.getLocalPort(); }
    }

    @org.junit.jupiter.api.BeforeAll
    static void allowTestTls() {
        System.setProperty(com.hybrid.blockchain.security.SSLUtils.INSECURE_TEST_PROPERTY, "true");
    }

    @org.junit.jupiter.api.AfterAll
    static void restoreTls() {
        System.clearProperty(com.hybrid.blockchain.security.SSLUtils.INSECURE_TEST_PROPERTY);
    }

    @AfterEach
    void stop() {
        for (PeerNode n : nodes) try { n.shutdown(); } catch (Exception ignored) { }
        engines.forEach(PBFTConsensus::shutdown);
    }

    private static boolean waitFor(java.util.function.BooleanSupplier c, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (c.getAsBoolean()) return true;
            Thread.sleep(50);
        }
        return c.getAsBoolean();
    }

    @Test
    void anIdleHealthyConnectionStaysUp() throws Exception {
        int pa = freePort(), pb = freePort();
        PeerNode a = node(0, pa), b = node(1, pb);
        a.setKeepalive(200, 800);
        b.setKeepalive(200, 800);
        a.start();
        b.start();
        a.connectToPeer("localhost", pb);
        assertThat(waitFor(() -> !a.getPeers().isEmpty() && !b.getPeers().isEmpty(), 10_000)).isTrue();
        Thread.sleep(2_500);   // three idle timeouts with nothing to send but PINGs
        assertThat(a.getPeers()).isNotEmpty();
        assertThat(b.getPeers()).isNotEmpty();
    }

    @Test
    void aSilentPeerIsDropped() throws Exception {
        int pa = freePort(), pb = freePort();
        PeerNode a = node(0, pa), b = node(1, pb);
        a.setKeepalive(200, 800);
        b.setKeepalive(0, 60_000);   // b stays connected but never sends anything
        a.start();
        b.start();
        a.connectToPeer("localhost", pb);
        assertThat(waitFor(() -> !a.getPeers().isEmpty(), 10_000)).isTrue();
        assertThat(waitFor(() -> a.getPeers().isEmpty(), 5_000)).as("a drops the silent peer").isTrue();
    }
}
