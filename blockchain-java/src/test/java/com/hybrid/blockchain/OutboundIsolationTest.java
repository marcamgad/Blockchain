package com.hybrid.blockchain;

import com.hybrid.blockchain.consensus.PBFTConsensus;
import com.hybrid.blockchain.p2p.P2PMessage;
import com.hybrid.blockchain.testutil.ChainFixture;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [HC-134] sendMessage was synchronized on the PeerNode: a peer that kept its connection open and
 * stopped reading blocked one writer inside it once the TCP buffer was full, and every other send
 * (votes, proposals, relays, sync) waited on the same monitor. One Byzantine validator could stop
 * the network.
 */
class OutboundIsolationTest {

    private static String previousDebug, previousAes;

    @BeforeAll
    static void productionMode() {   // ChainFixture requires DEBUG=false
        previousDebug = System.getProperty("DEBUG");
        previousAes = System.getProperty("STORAGE_AES_KEY");
        System.setProperty("DEBUG", "false");
        byte[] aes = new byte[16];
        new java.security.SecureRandom().nextBytes(aes);
        System.setProperty("STORAGE_AES_KEY", HexUtils.encode(aes));
        System.setProperty("NODE_PRIVATE_KEY", "1111111111111111111111111111111111111111111111111111111111111111");
    }

    @AfterAll
    static void restoreMode() {
        if (previousDebug == null) System.clearProperty("DEBUG"); else System.setProperty("DEBUG", previousDebug);
        if (previousAes == null) System.clearProperty("STORAGE_AES_KEY"); else System.setProperty("STORAGE_AES_KEY", previousAes);
    }

    /** A connection whose peer never reads: every write blocks until the stream is closed. */
    static final class StuckStream extends OutputStream {
        final CountDownLatch closed = new CountDownLatch(1);
        @Override public void write(int b) throws java.io.IOException {
            try { closed.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            throw new java.io.IOException("closed");
        }
        @Override public void close() { closed.countDown(); }
    }

    @Test
    @DisplayName("a peer that stops reading does not delay messages to the other peers")
    void aStuckPeerDoesNotBlockTheOthers() throws Exception {
        TestKeyPair[] k = {new TestKeyPair(13401), new TestKeyPair(13402), new TestKeyPair(13403), new TestKeyPair(13404)};
        Map<String, byte[]> set = new HashMap<>();
        for (TestKeyPair t : k) set.put(t.getAddress(), t.getPublicKey());
        try (ChainFixture fx = new ChainFixture()) {
            PBFTConsensus pbft = new PBFTConsensus(set, k[0].getAddress(), k[0].getPrivateKey());
            fx.getBlockchain().setConsensus(pbft);
            fx.getBlockchain().init();
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("EC", "BC");
            g.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            PeerNode node = new PeerNode(9076, fx.getBlockchain(), pbft, k[0].getPrivateKey(), g.generateKeyPair(),
                    new com.hybrid.blockchain.security.CertificateAuthority(Crypto.hash("test-network-ca".getBytes())));
            StuckStream stuck = new StuckStream();
            DataOutputStream toStuck = new DataOutputStream(stuck);
            ByteArrayOutputStream healthyBytes = new ByteArrayOutputStream();
            DataOutputStream toHealthy = new DataOutputStream(healthyBytes);
            try {
                P2PMessage msg = P2PMessage.create(k[0].getAddress(), k[0].getPrivateKey(), P2PMessage.Type.TRANSACTION,
                        "payload".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                Thread t1 = new Thread(() -> node.sendMessage(toStuck, msg));
                t1.setDaemon(true);
                t1.start();
                t1.join(200);   // the first send is now stuck (old code) or queued (new code)

                Thread t2 = new Thread(() -> node.sendMessage(toHealthy, msg));
                t2.setDaemon(true);
                t2.start();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (healthyBytes.size() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
                assertThat(healthyBytes.size()).as("the healthy peer got its message").isPositive();
            } finally {
                stuck.close();
                node.shutdown();
                pbft.shutdown();
            }
        }
    }
}
