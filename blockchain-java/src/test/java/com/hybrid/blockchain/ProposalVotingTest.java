package com.hybrid.blockchain;

import com.hybrid.blockchain.consensus.PBFTConsensus;
import com.hybrid.blockchain.testutil.ChainFixture;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * [HC-087] Found while writing docs/ARCHITECTURE_DEEP_DIVE.md. A validator PREPARE-voted on every
 * proposal it accepted, from ANY validator, and turned its own second vote at one (view, height)
 * into equivocation evidence against itself. One Byzantine validator could send a competing block,
 * collect every honest validator's two conflicting PREPAREs and get them all jailed on-chain. The
 * leader also re-proposed an uncommitted height every 60 s (view timeout 135 s), so ordinary delay
 * made honest validators sign two blocks for one height in one view.
 */
class ProposalVotingTest {

    private static String previousDebug, previousAes;

    @BeforeAll
    static void productionMode() {   // ChainFixture requires DEBUG=false (same setup as MeshFormationTest)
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

    /** Records what the node broadcasts instead of sending it. */
    static final class Captured implements PBFTConsensus.PBFTMessenger {
        final List<String> prepares = new CopyOnWriteArrayList<>();
        final List<String> commits = new CopyOnWriteArrayList<>();
        public void broadcastPrepare(long s, String h, String v, byte[] sig) { prepares.add(s + ":" + h); }
        public void broadcastCommit(long s, String h, String v, byte[] sig) { commits.add(s + ":" + h); }
        public void broadcastViewChange(long nv, long ls, String v, byte[] sig) { }
        public void broadcastNewView(long nv, List<PBFTConsensus.PBFTMessage> p, List<Block> b, String v) { }
    }

    private static Block proposal(Blockchain chain, TestKeyPair proposer, long timestamp) {
        Block tip = chain.getLatestBlock();
        // [HC-140] validators execute a proposal before voting: an honest empty block commits to the
        // post-state root at its own height (before, the tip's root was used, which no node can apply)
        AccountState post = chain.getState().cloneState();
        post.setBlockHeight(tip.getIndex() + 1);
        Block b = new Block(tip.getIndex() + 1, timestamp, new ArrayList<>(), tip.getHash(), tip.getDifficulty(), post.calculateStateRoot());
        b.setValidatorId(proposer.getAddress());
        b.setHash(b.calculateHash());
        b.setSignature(Crypto.sign(b.signingDigest(), proposer.getPrivateKey()));
        return b;
    }

    @Test
    @DisplayName("a validator votes once per (view, height), only for the view's leader, and never reports itself")
    void onePrepareOnlyForTheLeader() throws Exception {
        TestKeyPair[] k = {new TestKeyPair(8701), new TestKeyPair(8702), new TestKeyPair(8703), new TestKeyPair(8704)};
        Map<String, byte[]> set = new HashMap<>();
        for (TestKeyPair t : k) set.put(t.getAddress(), t.getPublicKey());

        // this node: a validator that is NOT the leader of view 0
        PBFTConsensus probe = new PBFTConsensus(set, k[0].getAddress(), k[0].getPrivateKey());
        String leaderId = probe.getCurrentLeader();
        probe.shutdown();
        TestKeyPair leader = null, local = null, other = null;
        for (TestKeyPair t : k) {
            if (t.getAddress().equals(leaderId)) leader = t;
            else if (local == null) local = t;
            else if (other == null) other = t;
        }

        try (ChainFixture fx = new ChainFixture()) {
            PBFTConsensus pbft = new PBFTConsensus(set, local.getAddress(), local.getPrivateKey());
            fx.getBlockchain().setConsensus(pbft);
            fx.getBlockchain().init();
            Captured out = new Captured();
            pbft.setMessenger(out);
            List<PBFTConsensus.EquivocationEvidence> evidence = new CopyOnWriteArrayList<>();
            pbft.setEvidenceListener(evidence::add);

            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("EC", "BC");
            g.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            PeerNode node = new PeerNode(9071, fx.getBlockchain(), pbft, local.getPrivateKey(), g.generateKeyPair(),
                    new com.hybrid.blockchain.security.CertificateAuthority(Crypto.hash("test-network-ca".getBytes())));
            try {
                // proposals are made "now" (HC-103: a proposal far behind the validator's clock is ignored)
                long t0 = System.currentTimeMillis();

                // (a) a validly signed block from a validator that is not this view's leader: no vote
                node.onProposal(proposal(fx.getBlockchain(), other, t0));
                assertThat(out.prepares).as("no PREPARE for a non-leader's proposal").isEmpty();

                // (e) [HC-103] a leader's proposal timestamped far behind this validator's clock: no vote
                Block stale = proposal(fx.getBlockchain(), leader, t0 - 10 * Config.MAX_TIMESTAMP_DRIFT);
                java.util.List<String> before = new java.util.ArrayList<>(out.prepares);
                node.onProposal(stale);
                assertThat(out.prepares).as("no PREPARE for a stale proposal").isEqualTo(before);

                // (b) the leader's proposal: exactly one PREPARE
                Block a = proposal(fx.getBlockchain(), leader, t0 + 1);
                node.onProposal(a);
                node.onProposal(a);   // the same block again (gossip duplicate) is harmless
                assertThat(out.prepares).containsOnly("1:" + a.getHash());

                // (c) a second, different block from the leader at the same height and view
                Block b = proposal(fx.getBlockchain(), leader, t0 + 2);
                node.onProposal(b);
                assertThat(out.prepares).as("never a second PREPARE at one (view, height)").doesNotContain("1:" + b.getHash());
                assertThat(evidence).as("an honest node never produces evidence against itself").isEmpty();

                // (d) the proposer guard: this height already has our vote in this view
                assertThat(pbft.hasOwnVote(PBFTConsensus.Phase.PREPARE, pbft.getViewNumber(), 1)).isTrue();
                assertThat(pbft.hasOwnVote(PBFTConsensus.Phase.PREPARE, pbft.getViewNumber(), 2)).isFalse();
            } finally {
                node.shutdown();
                pbft.shutdown();
            }
        }
    }

    @Test
    @DisplayName("[HC-140] a validator executes the leader's proposal before it PREPAREs: a wrong state root gets no vote")
    void noVoteForAnUnexecutableProposal() throws Exception {
        TestKeyPair[] k = {new TestKeyPair(8721), new TestKeyPair(8722), new TestKeyPair(8723), new TestKeyPair(8724)};
        Map<String, byte[]> set = new HashMap<>();
        for (TestKeyPair t : k) set.put(t.getAddress(), t.getPublicKey());
        PBFTConsensus probe = new PBFTConsensus(set, k[0].getAddress(), k[0].getPrivateKey());
        String leaderId = probe.getCurrentLeader();
        probe.shutdown();
        TestKeyPair leader = null, local = null;
        for (TestKeyPair t : k) {
            if (t.getAddress().equals(leaderId)) leader = t;
            else if (local == null) local = t;
        }
        try (ChainFixture fx = new ChainFixture()) {
            PBFTConsensus pbft = new PBFTConsensus(set, local.getAddress(), local.getPrivateKey());
            fx.getBlockchain().setConsensus(pbft);
            fx.getBlockchain().init();
            Captured out = new Captured();
            pbft.setMessenger(out);
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("EC", "BC");
            g.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            PeerNode node = new PeerNode(9072, fx.getBlockchain(), pbft, local.getPrivateKey(), g.generateKeyPair(),
                    new com.hybrid.blockchain.security.CertificateAuthority(Crypto.hash("test-network-ca".getBytes())));
            try {
                Block tip = fx.getBlockchain().getLatestBlock();
                Block bad = new Block(tip.getIndex() + 1, System.currentTimeMillis(), new ArrayList<>(), tip.getHash(),
                        tip.getDifficulty(), "ab".repeat(32));
                bad.setValidatorId(leader.getAddress());
                bad.setHash(bad.calculateHash());
                bad.setSignature(Crypto.sign(bad.signingDigest(), leader.getPrivateKey()));
                catchThrowable(() -> node.onProposal(bad));
                assertThat(out.prepares).as("no PREPARE for a block no node can apply").isEmpty();
                assertThat(pbft.hasOwnVote(PBFTConsensus.Phase.PREPARE, pbft.getViewNumber(), 1)).isFalse();
            } finally {
                node.shutdown();
                pbft.shutdown();
            }
        }
    }

    @Test
    @DisplayName("[HC-132] after it COMMITs A at a height, a validator never PREPAREs another block there in a later view")
    void commitLockSurvivesAViewChange() throws Exception {
        TestKeyPair[] k = {new TestKeyPair(8731), new TestKeyPair(8732), new TestKeyPair(8733), new TestKeyPair(8734)};
        Map<String, byte[]> set = new HashMap<>();
        for (TestKeyPair t : k) set.put(t.getAddress(), t.getPublicKey());
        PBFTConsensus probe = new PBFTConsensus(set, k[0].getAddress(), k[0].getPrivateKey());
        String leader0Id = probe.getCurrentLeader();
        TestKeyPair leader0 = null, local = null;
        for (TestKeyPair t : k) {
            if (t.getAddress().equals(leader0Id)) leader0 = t;
            else if (local == null) local = t;
        }
        long nextView = 1;   // the first later view this node does not lead
        while (probe.selectLeader(nextView).equals(local.getAddress())) nextView++;
        String leader1Id = probe.selectLeader(nextView);
        probe.shutdown();
        TestKeyPair leader1 = null;
        for (TestKeyPair t : k) if (t.getAddress().equals(leader1Id)) leader1 = t;

        try (ChainFixture fx = new ChainFixture()) {
            PBFTConsensus pbft = new PBFTConsensus(set, local.getAddress(), local.getPrivateKey());
            fx.getBlockchain().setConsensus(pbft);
            fx.getBlockchain().init();
            Captured out = new Captured();
            pbft.setMessenger(out);
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("EC", "BC");
            g.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            PeerNode node = new PeerNode(9073, fx.getBlockchain(), pbft, local.getPrivateKey(), g.generateKeyPair(),
                    new com.hybrid.blockchain.security.CertificateAuthority(Crypto.hash("test-network-ca".getBytes())));
            try {
                long t0 = System.currentTimeMillis();
                Block a = proposal(fx.getBlockchain(), leader0, t0);
                // two other validators' PREPAREs for A arrive first; this node's own makes the quorum
                int others = 0;
                for (TestKeyPair t : k) {
                    if (t == local || others == 2) continue;
                    PBFTConsensus.PBFTMessage m = new PBFTConsensus.PBFTMessage(PBFTConsensus.Phase.PREPARE, 0, 1, a.getHash(), t.getAddress());
                    m.sign(t.getPrivateKey());
                    pbft.addPrepareVote(1, a.getHash(), t.getAddress(), m.signature);
                    others++;
                }
                node.onProposal(a);
                assertThat(out.commits).as("A is prepared: this node COMMITs it").contains("1:" + a.getHash());

                // a view change certified by 2f+1 signed VIEW_CHANGEs (A was not applied here yet)
                for (TestKeyPair t : k) {
                    if (t == local) continue;
                    PBFTConsensus.PBFTMessage vc = new PBFTConsensus.PBFTMessage(PBFTConsensus.Phase.VIEW_CHANGE, nextView, 0,
                            "VIEW_CHANGE_PROOF", t.getAddress());
                    vc.sign(t.getPrivateKey());
                    pbft.addViewChangeVote(nextView, 0, t.getAddress(), vc.signature);
                }
                assertThat(pbft.getViewNumber()).isEqualTo(nextView);

                // the new leader proposes a different block at the same height, without a NEW_VIEW
                Block b = proposal(fx.getBlockchain(), leader1, t0 + 5);
                node.onProposal(b);
                assertThat(out.prepares).as("no PREPARE for B at a height where this node COMMITted A")
                        .doesNotContain("1:" + b.getHash());
            } finally {
                node.shutdown();
                pbft.shutdown();
            }
        }
    }

    @Test
    @DisplayName("[HC-133] the commit lock survives a restart: it is rebuilt from the durable signing record")
    void commitLockSurvivesARestart() throws Exception {
        TestKeyPair[] k = {new TestKeyPair(8741), new TestKeyPair(8742), new TestKeyPair(8743), new TestKeyPair(8744)};
        Map<String, byte[]> set = new HashMap<>();
        for (TestKeyPair t : k) set.put(t.getAddress(), t.getPublicKey());
        PBFTConsensus probe = new PBFTConsensus(set, k[0].getAddress(), k[0].getPrivateKey());
        String leader0Id = probe.getCurrentLeader();
        TestKeyPair leader0 = null, local = null;
        for (TestKeyPair t : k) {
            if (t.getAddress().equals(leader0Id)) leader0 = t;
            else if (local == null) local = t;
        }
        long nextView = 1;
        while (probe.selectLeader(nextView).equals(local.getAddress())) nextView++;
        String leader1Id = probe.selectLeader(nextView);
        probe.shutdown();
        TestKeyPair leader1 = null;
        for (TestKeyPair t : k) if (t.getAddress().equals(leader1Id)) leader1 = t;

        java.nio.file.Path record = java.nio.file.Files.createTempDirectory("hc133-").resolve("signing-record.json");
        java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("EC", "BC");
        g.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
        try (ChainFixture fx = new ChainFixture()) {
            long t0 = System.currentTimeMillis();
            Block a;
            // first life: A is prepared, this node COMMITs it, then the process stops before applying A
            PBFTConsensus first = new PBFTConsensus(set, local.getAddress(), local.getPrivateKey());
            first.useSigningRecord(record);
            fx.getBlockchain().setConsensus(first);
            fx.getBlockchain().init();
            Captured out1 = new Captured();
            first.setMessenger(out1);
            PeerNode node1 = new PeerNode(9074, fx.getBlockchain(), first, local.getPrivateKey(), g.generateKeyPair(),
                    new com.hybrid.blockchain.security.CertificateAuthority(Crypto.hash("test-network-ca".getBytes())));
            try {
                a = proposal(fx.getBlockchain(), leader0, t0);
                int others = 0;
                for (TestKeyPair t : k) {
                    if (t == local || others == 2) continue;
                    PBFTConsensus.PBFTMessage m = new PBFTConsensus.PBFTMessage(PBFTConsensus.Phase.PREPARE, 0, 1, a.getHash(), t.getAddress());
                    m.sign(t.getPrivateKey());
                    first.addPrepareVote(1, a.getHash(), t.getAddress(), m.signature);
                    others++;
                }
                node1.onProposal(a);
                assertThat(out1.commits).contains("1:" + a.getHash());
            } finally {
                node1.shutdown();
                first.shutdown();
            }

            // second life: same record, empty memory
            PBFTConsensus pbft = new PBFTConsensus(set, local.getAddress(), local.getPrivateKey());
            pbft.useSigningRecord(record);
            fx.getBlockchain().setConsensus(pbft);
            Captured out = new Captured();
            pbft.setMessenger(out);
            PeerNode node = new PeerNode(9075, fx.getBlockchain(), pbft, local.getPrivateKey(), g.generateKeyPair(),
                    new com.hybrid.blockchain.security.CertificateAuthority(Crypto.hash("test-network-ca".getBytes())));
            try {
                for (TestKeyPair t : k) {
                    if (t == local) continue;
                    PBFTConsensus.PBFTMessage vc = new PBFTConsensus.PBFTMessage(PBFTConsensus.Phase.VIEW_CHANGE, nextView, 0,
                            "VIEW_CHANGE_PROOF", t.getAddress());
                    vc.sign(t.getPrivateKey());
                    pbft.addViewChangeVote(nextView, 0, t.getAddress(), vc.signature);
                }
                assertThat(pbft.getViewNumber()).isEqualTo(nextView);
                Block b = proposal(fx.getBlockchain(), leader1, t0 + 5);
                node.onProposal(b);
                assertThat(out.prepares).as("no PREPARE for B after a restart: the COMMIT for A is in the signing record")
                        .doesNotContain("1:" + b.getHash());
            } finally {
                node.shutdown();
                pbft.shutdown();
            }
        }
    }

    @Test
    @DisplayName("[HC-138] a block whose COMMIT quorum arrived first is applied when the block arrives")
    void commitQuorumBeforeTheBlock() throws Exception {
        TestKeyPair[] k = {new TestKeyPair(8721), new TestKeyPair(8722), new TestKeyPair(8723), new TestKeyPair(8724)};
        Map<String, byte[]> set = new HashMap<>();
        for (TestKeyPair t : k) set.put(t.getAddress(), t.getPublicKey());
        PBFTConsensus probe = new PBFTConsensus(set, k[0].getAddress(), k[0].getPrivateKey());
        String leaderId = probe.getCurrentLeader();
        probe.shutdown();
        TestKeyPair leader = null, local = null;
        for (TestKeyPair t : k) {
            if (t.getAddress().equals(leaderId)) leader = t;
            else if (local == null) local = t;
        }
        try (ChainFixture fx = new ChainFixture()) {
            PBFTConsensus pbft = new PBFTConsensus(set, local.getAddress(), local.getPrivateKey());
            fx.getBlockchain().setConsensus(pbft);
            fx.getBlockchain().init();
            pbft.setMessenger(new Captured());
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("EC", "BC");
            g.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            PeerNode node = new PeerNode(9076, fx.getBlockchain(), pbft, local.getPrivateKey(), g.generateKeyPair(),
                    new com.hybrid.blockchain.security.CertificateAuthority(Crypto.hash("test-network-ca".getBytes())));
            try {
                Block b = proposal(fx.getBlockchain(), leader, System.currentTimeMillis());
                int voters = 0;
                for (TestKeyPair t : k) {   // the three other validators' COMMITs arrive before the block
                    if (t == local) continue;
                    PBFTConsensus.PBFTMessage c = new PBFTConsensus.PBFTMessage(PBFTConsensus.Phase.COMMIT, 0, 1, b.getHash(), t.getAddress());
                    c.sign(t.getPrivateKey());
                    pbft.addCommitVote(0, 1, b.getHash(), t.getAddress(), c.signature);
                    voters++;
                }
                assertThat(voters).isEqualTo(3);
                assertThat(fx.getBlockchain().getHeight()).isZero();
                node.onProposal(b);
                assertThat(fx.getBlockchain().getHeight()).as("applied on arrival").isEqualTo(1);
            } finally {
                node.shutdown();
            }
        }
    }

    @Test
    @DisplayName("[HC-189] a jailed validator does not vote, but still follows the chain")
    void jailedValidatorFollowsWithoutVoting() throws Exception {
        TestKeyPair[] k = {new TestKeyPair(8731), new TestKeyPair(8732), new TestKeyPair(8733), new TestKeyPair(8734)};
        Map<String, byte[]> set = new HashMap<>();
        for (TestKeyPair t : k) set.put(t.getAddress(), t.getPublicKey());
        PBFTConsensus probe = new PBFTConsensus(set, k[0].getAddress(), k[0].getPrivateKey());
        String leaderId = probe.getCurrentLeader();
        probe.shutdown();
        TestKeyPair leader = null, local = null;
        for (TestKeyPair t : k) {
            if (t.getAddress().equals(leaderId)) leader = t;
            else if (local == null) local = t;
        }
        try (ChainFixture fx = new ChainFixture()) {
            PBFTConsensus pbft = new PBFTConsensus(set, local.getAddress(), local.getPrivateKey());
            fx.getBlockchain().setConsensus(pbft);
            fx.getBlockchain().init();
            Captured sent = new Captured();
            pbft.setMessenger(sent);
            pbft.setJailedValidators(java.util.Set.of(local.getAddress()));
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("EC", "BC");
            g.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            PeerNode node = new PeerNode(9077, fx.getBlockchain(), pbft, local.getPrivateKey(), g.generateKeyPair(),
                    new com.hybrid.blockchain.security.CertificateAuthority(Crypto.hash("test-network-ca".getBytes())));
            try {
                Block b = proposal(fx.getBlockchain(), leader, System.currentTimeMillis());
                Throwable t = catchThrowable(() -> node.onProposal(b));
                assertThat(t).as("live run: 'Validator is jailed' on every block").isNull();
                assertThat(sent.prepares).isEmpty();
                for (TestKeyPair v : k) {
                    if (v == local) continue;
                    PBFTConsensus.PBFTMessage c = new PBFTConsensus.PBFTMessage(PBFTConsensus.Phase.COMMIT, 0, 1, b.getHash(), v.getAddress());
                    c.sign(v.getPrivateKey());
                    pbft.addCommitVote(0, 1, b.getHash(), v.getAddress(), c.signature);
                }
                node.onProposal(b);
                assertThat(fx.getBlockchain().getHeight()).as("follows the committed chain").isEqualTo(1);
                assertThat(sent.prepares).isEmpty();
                assertThat(sent.commits).isEmpty();
                assertThat(catchThrowable(pbft::triggerViewChange)).isNull();
            } finally {
                node.shutdown();
            }
        }
    }

    @Test
    @DisplayName("PBFTConsensus refuses to record a conflicting vote under its own id")
    void ownConflictingVoteRefused() {
        TestKeyPair[] k = {new TestKeyPair(8711), new TestKeyPair(8712), new TestKeyPair(8713), new TestKeyPair(8714)};
        Map<String, byte[]> set = new HashMap<>();
        for (TestKeyPair t : k) set.put(t.getAddress(), t.getPublicKey());
        PBFTConsensus me = new PBFTConsensus(set, k[0].getAddress(), k[0].getPrivateKey());
        List<PBFTConsensus.EquivocationEvidence> evidence = new ArrayList<>();
        me.setEvidenceListener(evidence::add);
        try {
            assertThat(me.reserveOwnVote(PBFTConsensus.Phase.PREPARE, 0, 5, "aa".repeat(32))).isTrue();
            assertThat(me.reserveOwnVote(PBFTConsensus.Phase.PREPARE, 0, 5, "aa".repeat(32))).as("same hash again").isTrue();
            assertThat(me.reserveOwnVote(PBFTConsensus.Phase.PREPARE, 0, 5, "bb".repeat(32))).as("different hash").isFalse();
            assertThat(me.reserveOwnVote(PBFTConsensus.Phase.PREPARE, 1, 5, "bb".repeat(32))).as("next view").isTrue();

            for (String hash : new String[]{"cc".repeat(32), "dd".repeat(32)}) {
                PBFTConsensus.PBFTMessage m = new PBFTConsensus.PBFTMessage(PBFTConsensus.Phase.PREPARE, me.getViewNumber(), 7, hash, k[0].getAddress());
                m.sign(k[0].getPrivateKey());
                try {
                    me.addPrepareVote(7, hash, k[0].getAddress(), m.signature);
                } catch (IllegalStateException refused) {
                    // expected for the second one
                }
            }
            assertThat(evidence).as("no self-evidence even if a caller skips the reservation").isEmpty();
        } finally {
            me.shutdown();
        }
    }
}
