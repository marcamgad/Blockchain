package com.hybrid.blockchain.p2p;

import com.hybrid.blockchain.BlockValidationException;
import com.hybrid.blockchain.PeerNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * [HC-153] A node that falls behind used to ban the honest leader: every proposal for a height it
 * did not have yet cost the signer 10 points, five of them took a validator from 50 to 0, and the
 * IP ban never expired. The lagging node could then never catch up.
 */
class PeerPenaltyTest {

    @Test
    @DisplayName("a configured validator is never banned or removed, however often it is penalised")
    void validatorsAreNeverBanned() {
        PeerManager pm = new PeerManager();
        pm.setProtectedPeers(id -> id.equals("validator-1"));
        pm.addPeer("validator-1", "10.0.0.1", 6001);
        for (int i = 0; i < 20; i++) pm.updatePeerScore("validator-1", -10.0);
        assertThat(pm.getPeer("validator-1")).as("still a peer").isNotNull();
        assertThat(pm.isBanned("10.0.0.1")).isFalse();
    }

    @Test
    @DisplayName("a ban expires")
    void bansExpire() {
        AtomicLong now = new AtomicLong(1_000_000L);
        PeerManager pm = new PeerManager();
        pm.setClock(now::get);
        pm.addPeer("stranger", "10.0.0.9", 6001);
        pm.updatePeerScore("stranger", -45.0);   // 50 -> 5: banned
        assertThat(pm.isBanned("10.0.0.9")).isTrue();
        now.addAndGet(PeerManager.BAN_DURATION_MS + 1);
        assertThat(pm.isBanned("10.0.0.9")).as("ban expired").isFalse();
    }

    @Test
    @DisplayName("only provable misbehaviour costs score; rejections caused by the receiver's own state are free")
    void onlyProvableMisbehaviourIsPenalised() {
        // the receiver's own state: it lags, it is on another branch, its clock differs
        for (String m : new String[]{"Block height mismatch: expected 5 got 9", "Block prevHash does not chain to tip",
                "Block timestamp too far in future", "Block size 3000000 exceeds limit 2097152"}) {
            assertThat(PeerNode.blockPenalty(new BlockValidationException(m, "h", 9))).as(m).isZero();
        }
        // provable: the signer produced something invalid whatever the receiver's state
        for (String m : new String[]{"Invalid proposer signature", "Block hash mismatch", "Invalid tx root",
                "Unknown validator: hbx", "Block has no signature"}) {
            assertThat(PeerNode.blockPenalty(new BlockValidationException(m, "h", 9))).as(m).isNegative();
        }
        assertThat(PeerNode.blockPenalty(new IllegalStateException("anything else"))).isZero();
    }
}
