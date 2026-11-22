package com.hybrid.blockchain.consensus;

import com.hybrid.blockchain.TestKeyPair;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [HC-125] f + 1 VIEW_CHANGEs for higher views make a node join the smallest of them.
 * [HC-126] A view-change quorum reached by concurrent votes is processed once.
 */
class ViewJoinTest {

    private static final TestKeyPair[] K = {new TestKeyPair(1), new TestKeyPair(2), new TestKeyPair(3), new TestKeyPair(4)};
    private final List<PBFTConsensus> started = new ArrayList<>();

    private PBFTConsensus node(int local) {
        Map<String, byte[]> vs = new LinkedHashMap<>();
        for (TestKeyPair k : K) vs.put(k.getAddress(), k.getPublicKey());
        PBFTConsensus p = new PBFTConsensus(vs, K[local].getAddress(), K[local].getPrivateKey());
        started.add(p);
        return p;
    }

    @AfterEach
    void stop() {
        started.forEach(PBFTConsensus::shutdown);
    }

    private static void vote(PBFTConsensus p, int signer, long newView) {
        PBFTConsensus.PBFTMessage m = new PBFTConsensus.PBFTMessage(PBFTConsensus.Phase.VIEW_CHANGE, newView, 0,
                "VIEW_CHANGE_PROOF", K[signer].getAddress());
        m.sign(K[signer].getPrivateKey());
        p.addViewChangeVote(newView, 0, K[signer].getAddress(), m.signature);
    }

    @Test
    void aLaggingNodeJoinsTheViewOfFPlusOneOthers() {
        PBFTConsensus p = node(0);   // in view 0; the others have moved on to view 3
        vote(p, 1, 3);
        assertThat(p.getViewNumber()).as("one vote (f) is not enough").isZero();
        vote(p, 2, 3);
        // f + 1 = 2 others ask for view 3: this node joins, which makes the quorum of 3
        assertThat(p.getViewNumber()).isEqualTo(3);
    }

    @Test
    void aQuorumReachedConcurrentlyIsProcessedOnce() throws Exception {
        for (int round = 0; round < 20; round++) {
            PBFTConsensus p = node(0);
            long view = 1;
            while (!K[0].getAddress().equals(p.selectLeader(view))) view++;   // this node leads the new view
            PBFTConsensus.PBFTMessenger messenger = Mockito.mock(PBFTConsensus.PBFTMessenger.class);
            p.setMessenger(messenger);
            long target = view;
            CountDownLatch go = new CountDownLatch(1);
            List<Thread> threads = new ArrayList<>();
            for (int s = 1; s <= 3; s++) {
                int signer = s;
                Thread t = new Thread(() -> {
                    try { go.await(); vote(p, signer, target); } catch (Exception ignored) { }
                });
                t.start();
                threads.add(t);
            }
            go.countDown();
            for (Thread t : threads) t.join();
            assertThat(p.getViewNumber()).isEqualTo(target);
            Mockito.verify(messenger, Mockito.atMost(1)).broadcastNewViewProof(Mockito.any());
        }
    }
}
