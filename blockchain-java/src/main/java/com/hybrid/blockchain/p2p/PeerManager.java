package com.hybrid.blockchain.p2p;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manages peer connections, health tracking, and reputation scoring.
 */
public class PeerManager {

    private static final Logger log = LoggerFactory.getLogger(PeerManager.class);

    public static class PeerInfo {
        private final String id;
        private final String address;
        private final int port;
        private double score;
        private long lastSeen;
        private long latency;
        private long blockHeight;
        private long slashedUntil; // 0 if not slashed
        /** [HC-084] the port the peer LISTENS on (its own announcement); -1 until known */
        private volatile int listenPort = -1;
        private final Map<P2PMessage.Type, AtomicInteger> messageCounts = new ConcurrentHashMap<>();

        public PeerInfo(String id, String address, int port) {
            this.id = id;
            this.address = address;
            this.port = port;
            this.score = 50.0; // Initial neutral score
            this.lastSeen = System.currentTimeMillis();
            this.blockHeight = 0;
        }

        public void updateScore(double delta) {
            this.score = Math.max(0, Math.min(100, this.score + delta));
            if (this.score <= 0.1) {
                // Slashed for 24 hours
                this.slashedUntil = System.currentTimeMillis() + (24 * 60 * 60 * 1000);
                log.warn("[SECURITY] Peer {} SLASHED for 24 hours due to zero reputation.", id);
            }
        }

        public boolean isSlashed() {
            return slashedUntil > System.currentTimeMillis();
        }

        public long getSlashedUntil() { return slashedUntil; }

        public synchronized void recordLatency(long ms) {
            // Moving average
            this.latency = (this.latency == 0) ? ms : (this.latency * 7 + ms * 3) / 10;
        }

        public void recordMessage(P2PMessage.Type type) {
            messageCounts.computeIfAbsent(type, k -> new AtomicInteger(0)).incrementAndGet();
            this.lastSeen = System.currentTimeMillis();
        }

        public String getId() { return id; }
        public String getAddress() { return address; }
        public int getPort() { return port; }
        public double getScore() { return score; }
        public long getLastSeen() { return lastSeen; }
        public long getLatency() { return latency; }
        public long getBlockHeight() { return blockHeight; }
        public int getListenPort() { return listenPort; }
        public void setListenPort(int p) { if (p > 0 && p <= 65535) this.listenPort = p; }
        public void setBlockHeight(long height) { this.blockHeight = height; }
    }

    private final Map<String, PeerInfo> peers = new ConcurrentHashMap<>();
    /**
     * [HC-153] IP -> ban expiry. Bans used to be permanent, so a node that banned an honest peer
     * (for example while it was itself lagging) never talked to it again.
     */
    private final Map<String, Long> bannedIps = new ConcurrentHashMap<>();
    /** [HC-153] How long an IP ban lasts. */
    public static final long BAN_DURATION_MS = 10 * 60 * 1000L;
    /** [HC-153] Peers that are never banned or removed for their score (the configured validators). */
    private volatile java.util.function.Predicate<String> protectedPeers = id -> false;
    private volatile java.util.function.LongSupplier clock = System::currentTimeMillis;

    /** [HC-153] Peers matching {@code p} (the validator set) keep a score of at least 10 and are never banned. */
    public void setProtectedPeers(java.util.function.Predicate<String> p) {
        this.protectedPeers = p == null ? id -> false : p;
    }

    /** Test hook: the clock used for ban expiry. */
    void setClock(java.util.function.LongSupplier c) { this.clock = c; }
    private static final int MAX_PEERS = 50;
    /**
     * [HC-001] Minimum connected peers before gossip is sent. The old default of 4 exceeded the
     * 3 peers each node has in the minimum PBFT network (n = 4), so no vote, block or tx was ever
     * sent unless the test-only -DMIN_PEERS=1 override was present. Withholding messages does not
     * protect against eclipse (that is peer authorisation, HC-011); default 1, overridable with
     * -DMIN_PEERS or the MIN_PEERS environment variable.
     */
    public static final int MIN_PEERS = Math.max(1, Integer.parseInt(
            System.getProperty("MIN_PEERS", System.getenv().getOrDefault("MIN_PEERS", "1"))));

    private final Map<String, Long> slashedNodes = new ConcurrentHashMap<>(); // ID -> slashedUntil

    public void addPeer(String id, String address, int port) {
        if (isBanned(address)) return;
        
        Long slashedUntil = slashedNodes.get(id);
        if (slashedUntil != null) {
            if (slashedUntil > System.currentTimeMillis()) {
                log.debug("[P2P] Rejecting connection: Node {} is slashed until {}", id, new java.util.Date(slashedUntil));
                return;
            } else {
                slashedNodes.remove(id); // Slashing expired
            }
        }

        if (peers.size() >= MAX_PEERS) return;
        peers.putIfAbsent(id, new PeerInfo(id, address, port));
    }

    /**
     * @deprecated BUG FIX: Do NOT use this method — it hardcoded "127.0.0.1" which is
     * always wrong in multi-node deployments. Call
     * {@link #addPeer(String, String, int)} directly with the real socket address
     * obtained from {@code socket.getInetAddress().getHostAddress()}.
     */
    @Deprecated(forRemoval = true)
    public void onPeerConnected(String id) {
        // Backward-safe bridge: keep running while directing callers to the correct API.
        log.warn("[PeerManager] Deprecated onPeerConnected(id) used for {}. " +
            "Call addPeer(id, realIp, realPort) with actual socket address.", id);
        addPeer(id, "127.0.0.1", 0);
    }

    public void removePeer(String id) {
        peers.remove(id);
    }

    public PeerInfo getPeer(String id) {
        return peers.get(id);
    }

    public Collection<PeerInfo> getAllPeers() {
        return peers.values();
    }

    public int getPeerCount() {
        return peers.size();
    }

    public List<PeerInfo> getTopPeers(int count) {
        List<PeerInfo> list = new ArrayList<>(peers.values());
        list.sort((a, b) -> Double.compare(b.getScore(), a.getScore()));
        return list.subList(0, Math.min(count, list.size()));
    }

    public void updatePeerScore(String id, double delta) {
        PeerInfo info = peers.get(id);
        if (info != null) {
            if (protectedPeers.test(id)) {
                // [HC-153] a validator loses priority, never its connection: banning one cost the
                // banning node its sync source and its votes, and with it the quorum
                info.updateScore(Math.max(delta, 10.0 - info.getScore()));
                return;
            }
            info.updateScore(delta);
            if (info.isSlashed()) {
                slashedNodes.put(id, info.getSlashedUntil());
                log.warn("[PeerManager] Node {} slashed and removed", id);
                removePeer(id);
            } else if (info.getScore() < 10) {
                log.warn("[PeerManager] Peer {} banned for {} min due to low score", id, BAN_DURATION_MS / 60_000);
                bannedIps.put(info.getAddress(), clock.getAsLong() + BAN_DURATION_MS);
                removePeer(id);
            }
        }
    }

    public void banIp(String ip) {
        bannedIps.put(ip, clock.getAsLong() + BAN_DURATION_MS);
        peers.values().removeIf(p -> p.getAddress().equals(ip));
    }

    public boolean isBanned(String ip) {
        Long until = bannedIps.get(ip);
        if (until == null) return false;
        if (until <= clock.getAsLong()) {   // [HC-153] expired
            bannedIps.remove(ip, until);
            return false;
        }
        return true;
    }

    /**
     * Selects a random subset of peers for gossip.
     */
    public List<PeerInfo> selectGossipPeers(int fanout, String excludeId) {
        if (peers.size() < MIN_PEERS) {
            log.warn("[PeerManager] Eclipse protection: waiting for at least {} peers (current: {})", MIN_PEERS, peers.size());
            return Collections.emptyList();
        }
        List<PeerInfo> eligible = new ArrayList<>();
        for (PeerInfo p : peers.values()) {
            if (!p.getId().equals(excludeId) && p.getScore() >= 30) {
                eligible.add(p);
            }
        }
        Collections.shuffle(eligible);
        return eligible.subList(0, Math.min(fanout, eligible.size()));
    }
}
