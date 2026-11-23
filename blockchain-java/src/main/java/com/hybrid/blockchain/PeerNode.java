package com.hybrid.blockchain;

import java.net.*;
import javax.net.ssl.*;
import java.io.*;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hybrid.blockchain.consensus.PBFTConsensus;
import com.hybrid.blockchain.p2p.GossipEngine;
import com.hybrid.blockchain.p2p.P2PMessage;
import com.hybrid.blockchain.p2p.PeerManager;
import com.hybrid.blockchain.security.CertificateAuthority;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bouncycastle.jce.spec.ECParameterSpec;
import org.bouncycastle.jce.spec.ECPrivateKeySpec;
import org.bouncycastle.jce.spec.ECPublicKeySpec;
import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.crypto.ec.CustomNamedCurves;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * P2P Node for distributed blockchain communication.
 * Manages peer connections, gossip propagation, and consensus message routing.
 */
public class PeerNode implements PBFTConsensus.PBFTMessenger {
    private static final Logger log = LoggerFactory.getLogger(PeerNode.class);

    private final int port;
    private final ExecutorService executor;
    private final ScheduledExecutorService peerSyncScheduler;
    private volatile ScheduledFuture<?> peerSyncTask;
    private ServerSocket serverSocket;
    private final java.math.BigInteger privateKey;
    private final byte[] localPubKey;
    private final String localAddress;
    private final String localDID;
    private Blockchain blockchain;
    private Consensus consensus;
    private SSLContext sslContext;

    private final PeerManager peerManager;
    private final GossipEngine gossipEngine;
    private final Map<String, DataOutputStream> peerConnections = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Integer> ipConnectionCounts = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_CONN_PER_IP = 3;
    private final Map<Long, AtomicBoolean> appliedSequences = new ConcurrentHashMap<>();
    /** [O-1] seq -> "hash@view" of the COMMIT this node sent for that height. */
    private final Map<Long, String> sentCommits = new ConcurrentHashMap<>();
    private final Map<Integer, Checkpoint> pendingCheckpoints = new ConcurrentHashMap<>();

    /** [HC-045] bounded list of discovered (unconnected) peers; never used as gossip targets */
    static final int MAX_DISCOVERED_PEERS = 64;
    private final Map<String, String> discoveredPeers = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<String, String>(16, 0.75f, false) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, String> e) {
                    return size() > MAX_DISCOVERED_PEERS;
                }
            });

    void recordCandidate(String id, String address, int port) {
        recordCandidate(id, address, port, false);
    }

    /**
     * [HC-139] Any peer could set the dial address of any validator: a Byzantine validator announcing
     * wrong addresses every 30 s made honest nodes redial the wrong host after a disconnect (or an
     * attacker-chosen internal address). Now a third-party announcement can only fill in an id that
     * has no address yet, never replace one, and only for ids this node would admit; first-hand
     * knowledge (the socket address of a directly connected peer, with the port it announced)
     * always wins.
     */
    void recordCandidate(String id, String address, int port, boolean firstHand) {
        if (id == null || address == null || port <= 0 || port > 65535) return;
        if (!isAuthorisedPeer(id)) return;
        // [HC-139] an unsigned address from a third party is never used: only the node itself (a
        // self-signed record, acceptSignedAddress) or a direct connection can say where it is
        if (!firstHand) return;
        if (signedAddresses.containsKey(id)) return;   // the node's own signed announcement wins
        discoveredPeers.put(id, address + ":" + port);
    }

    // ── [HC-139] self-signed address records ─────────────────────────────────

    /** [HC-139] host announced in this node's signed address record (Config.P2P_ADVERTISED_HOST). */
    private volatile String advertisedHost = Config.P2P_ADVERTISED_HOST;

    public void setAdvertisedHost(String host) {
        this.advertisedHost = host;
    }

    /** A signed record is accepted at most this far ahead of the local clock. */
    static final long ADDRESS_MAX_FUTURE_MS = 10 * 60_000L;

    /** id -> the newest valid self-signed address record seen for it (relayed as received). */
    private final Map<String, Map<String, Object>> signedAddresses = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<String, Map<String, Object>>(16, 0.75f, false) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Map<String, Object>> e) {
                    return size() > MAX_DISCOVERED_PEERS;
                }
            });

    static byte[] addressDigest(String id, String host, int port, long ts) {
        return Crypto.hashWithDomain("HC-P2P-ADDR-v1",
                java.nio.ByteBuffer.allocate(4).putInt(Config.NETWORK_ID).array(),
                id.getBytes(StandardCharsets.UTF_8), host.getBytes(StandardCharsets.UTF_8),
                java.nio.ByteBuffer.allocate(4).putInt(port).array(),
                java.nio.ByteBuffer.allocate(8).putLong(ts).array());
    }

    /** The record a node announces about itself: host, port, time, its key and its signature. */
    public static Map<String, Object> signedAddress(java.math.BigInteger key, String host, int port, long ts) {
        byte[] pub = Crypto.derivePublicKey(key);
        String id = Crypto.deriveAddress(pub);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", id);
        r.put("address", host);
        r.put("port", port);
        r.put("ts", ts);
        r.put("pub", HexUtils.encode(pub));
        r.put("addrSig", HexUtils.encode(Crypto.sign(addressDigest(id, host, port, ts), key)));
        return r;
    }

    /**
     * Accepts a self-signed address record from anyone (it is relayed): the key must be the id's
     * own key, the signature valid, the time not far ahead, and newer than the one already held.
     */
    boolean acceptSignedAddress(Map<String, Object> r) {
        try {
            if (!(r.get("id") instanceof String) || !(r.get("address") instanceof String)
                    || !(r.get("port") instanceof Number) || !(r.get("ts") instanceof Number)
                    || !(r.get("pub") instanceof String) || !(r.get("addrSig") instanceof String)) return false;
            String id = (String) r.get("id"), host = (String) r.get("address");
            int port = ((Number) r.get("port")).intValue();
            long ts = ((Number) r.get("ts")).longValue();
            if (id.equals(localAddress) || !isAuthorisedPeer(id)) return false;
            if (host.isEmpty() || host.length() > 253 || port <= 0 || port > 65535) return false;
            if (ts > System.currentTimeMillis() + ADDRESS_MAX_FUTURE_MS) return false;
            byte[] pub = HexUtils.decode((String) r.get("pub"));
            if (!id.equals(Crypto.deriveAddress(pub))) return false;
            if (!Crypto.verify(addressDigest(id, host, port, ts), HexUtils.decode((String) r.get("addrSig")), pub)) return false;
            synchronized (signedAddresses) {
                Map<String, Object> held = signedAddresses.get(id);
                if (held != null && ((Number) held.get("ts")).longValue() >= ts) return false;
                Map<String, Object> copy = new LinkedHashMap<>();
                for (String k : new String[]{"id", "address", "port", "ts", "pub", "addrSig"}) copy.put(k, r.get(k));
                signedAddresses.put(id, copy);
            }
            discoveredPeers.put(id, host + ":" + port);
            return true;
        } catch (Exception malformed) {
            return false;
        }
    }

    /** Discovered peer candidates (id -> host:port), e.g. for an operator or a future dialer. */
    public Map<String, String> getDiscoveredPeers() {
        synchronized (discoveredPeers) { return new java.util.HashMap<>(discoveredPeers); }
    }

    /** [HC-096] which peer to catch up from */
    private final com.hybrid.blockchain.p2p.SyncPeerSelector syncSelector =
            new com.hybrid.blockchain.p2p.SyncPeerSelector(new java.util.Random());

    /** [HC-012] unauthenticated-phase bounds */
    static final int HANDSHAKE_TIMEOUT_MS = 10_000;
    static final int MAX_PENDING_HANDSHAKES = 16;
    private final java.util.concurrent.atomic.AtomicInteger pendingHandshakes = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * [HC-011] Who may join after a successful handshake. Under PBFT: validators only, unless the
     * operator explicitly allows read-only observer nodes (ALLOW_OBSERVER_PEERS=true).
     */
    boolean isAuthorisedPeer(String peerAddress) {
        if (!(consensus instanceof PBFTConsensus)) return true;
        if (consensus.isValidator(peerAddress)) return true;
        String allow = System.getProperty("ALLOW_OBSERVER_PEERS", System.getenv("ALLOW_OBSERVER_PEERS"));
        return Boolean.parseBoolean(allow);
    }

    /**
     * Message types for peer-to-peer communication.
     */
    public enum MsgType {
        HELLO, CHALLENGE, HANDSHAKE_OK, TRANSACTION, BLOCK, PEER_LIST,
        PBFT_PRE_PREPARE, PBFT_PREPARE, PBFT_COMMIT, PBFT_VIEW_CHANGE, PBFT_NEW_VIEW,
        REQUEST_BLOCKS, BLOCKS_RESPONSE, CHECKPOINT
    }

    // [HC-042] v2: handshake signatures are domain-separated (see handshakeDigest).
    private static final int PROTOCOL_VERSION = 3;   // [HC-154] HELLO carries the genesis hash
    /** [HC-067] most blocks served or accepted per sync message */
    static final int MAX_SYNC_BATCH = 50;

    /** [HC-068] Peer heights are hints only: every synced block is still fully verified. */
    void recordPeerHeight(String peerId, long height) {
        PeerManager.PeerInfo info = peerManager.getPeer(peerId);
        if (info != null && height > info.getBlockHeight()) info.setBlockHeight(height);
    }

    /** [HC-043] A checkpoint matches our chain if we hold that block with that hash and state root. */
    boolean matchesLocalChain(Checkpoint cp) {
        Block local = blockchain.getStorage().loadBlockByHeight(cp.getBlockHeight());
        return local != null && local.getHash().equals(cp.getBlockHash())
                && local.getStateRoot() != null && local.getStateRoot().equals(cp.getStateRoot());
    }

    /**
     * [HC-043] Adds to {@code pending} only the signatures in {@code incoming} that are by a known
     * validator and verify over the SAME checkpoint content. Before, any signature map was merged
     * unverified (and across different checkpoints of one height), so fabricated entries could
     * "finalise" a checkpoint. Returns the number of signatures added.
     */
    int mergeVerifiedSignatures(Checkpoint pending, Checkpoint incoming) {
        if (!pending.computeCheckpointHash().equals(incoming.computeCheckpointHash())) return 0;
        byte[] digest = HexUtils.decode(pending.computeCheckpointHash());
        int added = 0;
        for (Map.Entry<String, String> e : incoming.getValidatorSignatures().entrySet()) {
            Validator v = consensus.getValidators().stream()
                    .filter(x -> x.getId().equals(e.getKey())).findFirst().orElse(null);
            if (v == null || pending.getValidatorSignatures().containsKey(e.getKey())) continue;
            if (Crypto.verify(digest, HexUtils.decode(e.getValue()), v.getPublicKey())) {
                pending.getValidatorSignatures().put(e.getKey(), e.getValue());
                added++;
            }
        }
        return added;
    }

    /** HELLO body: version (4) + network id (4) + rule flags (4) + nonce (32) + genesis hash (32, HC-154). */
    private static final int HELLO_LENGTH = 4 + 4 + 4 + 32 + 32;

    /**
     * [HC-008] Consensus-rule flags a node must agree on with its peers. REQUIRE_QUANTUM_SIG is read
     * per node from the environment and changes which transactions are valid; two nodes configured
     * differently would fork on the first EC-only transaction. Now they refuse to connect instead.
     */
    static int ruleFlags() {
        return Config.REQUIRE_QUANTUM_SIG ? 1 : 0;
    }

    private static void checkRuleFlags(int remote) throws IOException {
        if (remote != ruleFlags())
            throw new IOException("Consensus rule mismatch (REQUIRE_QUANTUM_SIG local=" + Config.REQUIRE_QUANTUM_SIG
                    + ", remote=" + ((remote & 1) == 1) + ")");
    }

    /**
     * [HC-154] This node's genesis hash (32 bytes; zeros when unknown). Peers with another genesis
     * (another validator set, network id, trusted manufacturers or activation heights) are refused
     * at HELLO; they used to connect and then disagree on leaders, quorums and certificates.
     */
    private byte[] localGenesis() {
        String g = blockchain == null ? null : blockchain.getGenesisHash();
        if (g == null || g.length() != 64) return new byte[32];
        return HexUtils.decode(g);
    }

    private void checkGenesis(DataInputStream in) throws IOException {
        byte[] remote = new byte[32];
        in.readFully(remote);
        if (!java.util.Arrays.equals(remote, localGenesis()))
            throw new IOException("Genesis mismatch: the peer runs another network configuration (HC-154)");
    }

    /** [HC-007] fixed CHALLENGE payload size: compressed secp256k1 key (33) + signature (64). */
    private static final int CHALLENGE_LENGTH = 33 + 64;

    /**
     * [HC-042] Digest a node signs to prove key possession during the handshake.
     *
     * <p>Previously the node signed the peer-chosen 32-byte nonce directly with its consensus key.
     * Because transaction payloads and block hashes are also 32-byte digests, a peer could send one
     * of those as its "nonce" and receive a valid transaction or block signature. The domain tag
     * makes a handshake signature unusable for anything else, and binding both identities and the
     * network id stops it being relayed to a third party.
     */
    static byte[] handshakeDigest(byte[] nonce, String signerAddress, int networkId) {
        return Crypto.hashWithDomain("HC-P2P-HANDSHAKE-v2", nonce,
                signerAddress.getBytes(StandardCharsets.UTF_8),
                java.nio.ByteBuffer.allocate(4).putInt(networkId).array());
    }

    public PeerNode(int port, Blockchain blockchain, Consensus consensus) {
        this(port, blockchain, consensus, Config.getNodePrivateKey(), new ArrayList<>());
    }

    public PeerNode(int port, Blockchain blockchain, Consensus consensus, BigInteger privateKey) {
        this(port, blockchain, consensus, privateKey, new ArrayList<>());
    }

    /**
     * Create a PeerNode with legacy self-signed certificates.
     *
     * @param port the P2P port
     * @param blockchain the blockchain instance
     * @param consensus the consensus instance
     * @param privateKey the node's private key
     * @param trustedCerts list of trusted peer certificates
     */
    public PeerNode(int port, Blockchain blockchain, Consensus consensus, BigInteger privateKey, List<X509Certificate> trustedCerts) {
        this.port = port;
        this.executor = Executors.newCachedThreadPool();
        this.peerSyncScheduler = Executors.newSingleThreadScheduledExecutor();
        this.serverSocket = null;
        this.privateKey = privateKey;
        this.localPubKey = Crypto.derivePublicKey(this.privateKey);
        this.localAddress = Crypto.deriveAddress(localPubKey);
        this.localDID = com.hybrid.blockchain.security.IdentityUtils.addressToDID(localAddress);
        this.blockchain = blockchain;
        this.consensus = consensus;

        this.peerManager = new PeerManager();
        // [HC-153] the configured validators are never banned for their score
        this.peerManager.setProtectedPeers(id -> this.consensus != null && this.consensus.isValidator(id));
        this.gossipEngine = new GossipEngine(peerManager, 3); // Fan-out = 3

        initializeGossipHandlers();

        try {
            // Use real blockchain private key for TLS identity
            X9ECParameters ecParams = CustomNamedCurves.getByName(Config.EC_CURVE);
            ECParameterSpec spec = new ECParameterSpec(ecParams.getCurve(), ecParams.getG(), ecParams.getN(), ecParams.getH());

            KeyFactory kf = KeyFactory.getInstance("EC", "BC");
            PrivateKey ecPrivateKey = kf.generatePrivate(new ECPrivateKeySpec(privateKey, spec));
            PublicKey ecPublicKey = kf.generatePublic(new ECPublicKeySpec(ecParams.getG().multiply(privateKey), spec));

            KeyPair tlsKeyPair = new KeyPair(ecPublicKey, ecPrivateKey);
            this.sslContext = com.hybrid.blockchain.security.SSLUtils.createSSLContext(tlsKeyPair, localAddress, trustedCerts);
        } catch (Exception e) {
            log.error("[P2P] Failed to initialize SSLContext: {}", e.getMessage(), e);
            try {
                KeyPairGenerator fallbackGen = KeyPairGenerator.getInstance("EC");
                fallbackGen.initialize(256);
                KeyPair fallbackKeyPair = fallbackGen.generateKeyPair();
                this.sslContext = com.hybrid.blockchain.security.SSLUtils.createSSLContext(fallbackKeyPair, localAddress, trustedCerts);
            } catch (Exception fallbackError) {
                throw new RuntimeException("Unable to initialize SSL context for P2P node", fallbackError);
            }
        }
    }

    /**
     * Create a PeerNode with CA-signed certificates (recommended for production).
     *
     * @param port the P2P port
     * @param blockchain the blockchain instance
     * @param consensus the consensus instance
     * @param privateKey the node's consensus private key
     * @param nodeKeyPair the node's TLS certificate keypair
     * @param ca the CertificateAuthority for mTLS
     */
    public PeerNode(int port, Blockchain blockchain, Consensus consensus, BigInteger privateKey,
                    KeyPair nodeKeyPair, CertificateAuthority ca) {
        this.port = port;
        this.executor = Executors.newCachedThreadPool();
        this.peerSyncScheduler = Executors.newSingleThreadScheduledExecutor();
        this.serverSocket = null;
        this.privateKey = privateKey;
        this.localPubKey = Crypto.derivePublicKey(this.privateKey);
        this.localAddress = Crypto.deriveAddress(localPubKey);
        this.localDID = com.hybrid.blockchain.security.IdentityUtils.addressToDID(localAddress);
        this.blockchain = blockchain;
        this.consensus = consensus;

        this.peerManager = new PeerManager();
        // [HC-153] the configured validators are never banned for their score
        this.peerManager.setProtectedPeers(id -> this.consensus != null && this.consensus.isValidator(id));
        this.gossipEngine = new GossipEngine(peerManager, 3); // Fan-out = 3

        initializeGossipHandlers();

        try {
            this.sslContext = com.hybrid.blockchain.security.SSLUtils.createSSLContextWithCA(ca, nodeKeyPair, localAddress);
            log.info("[P2P] SSLContext initialized with CA-signed certificate for {}", localAddress);
        } catch (Exception e) {
            log.error("[P2P] Failed to initialize SSLContext with CA: {}", e.getMessage(), e);
            throw new RuntimeException("Unable to initialize SSL context for P2P node with CA", e);
        }
    }


    private void initializeGossipHandlers() {
        gossipEngine.setRelayDispatcher((target, message) -> {
            DataOutputStream out = peerConnections.get(target.getId());
            if (out != null) {
                sendMessage(out, message);
            }
        });

        gossipEngine.registerHandler(P2PMessage.Type.TRANSACTION, msg -> {
            Transaction tx;
            try {
                tx = blockchain.deserializeTransaction(msg.getPayload());
            } catch (Exception e) {
                log.warn("[P2P] Undecodable gossiped transaction from {}: {}", msg.getSenderId(), e.getMessage());
                peerManager.updatePeerScore(msg.getSenderId(), -1.0);   // malformed: provable
                return;
            }
            try {
                blockchain.addTransaction(tx);
                log.debug("[P2P] Indexed transaction via gossip: {}", tx.getId());
            } catch (Exception e) {
                // [HC-153] no penalty: admission depends on this node's own state (a nonce it has
                // not seen yet, a full mempool, a lagging chain), not only on the transaction
                log.debug("[P2P] Gossiped transaction {} not admitted: {}", tx.getId(), e.getMessage());
            }
        });

        gossipEngine.registerHandler(P2PMessage.Type.BLOCK, msg -> {
            try {
                onProposal(blockchain.deserializeBlock(msg.getPayload()));
            } catch (Exception e) {
                double penalty = blockPenalty(e);   // [HC-153] provable misbehaviour only
                log.warn("[P2P] Block from {} not accepted ({}): {}", msg.getSenderId(),
                        penalty < 0 ? "penalised" : "no penalty", e.getMessage());
                if (penalty < 0) peerManager.updatePeerScore(msg.getSenderId(), penalty);
            }
        });

        gossipEngine.registerHandler(P2PMessage.Type.CONSENSUS, msg -> {
            handleConsensusMessage(msg);
        });

        gossipEngine.registerHandler(P2PMessage.Type.PEER_DISCOVERY, msg -> {
            try {
                ObjectMapper mapper = new ObjectMapper();
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> peerList = mapper.readValue(msg.getPayload(), List.class);
                for (Map<String, Object> p : peerList) {
                    String id = (String) p.get("id");
                    // [HC-068] the sender's own entry carries its height (the message is signed by
                    // the sender, so it can only speak for itself). Heights were never recorded,
                    // so every peer looked like height 0 and a lagging node never synced.
                    if (id != null && id.equals(msg.getSenderId())) {
                        if (p.get("height") instanceof Number) recordPeerHeight(id, ((Number) p.get("height")).longValue());
                        // [HC-084] a directly connected peer tells us the port it listens on; the
                        // socket only shows its ephemeral outgoing port for inbound connections
                        if (p.get("addrSig") != null) acceptSignedAddress(p);   // [HC-139] its own record
                        PeerManager.PeerInfo info = peerManager.getPeer(id);
                        if (info != null && p.get("port") instanceof Number) {
                            info.setListenPort(((Number) p.get("port")).intValue());
                            // [HC-139] first-hand: its socket address and the port it listens on
                            recordCandidate(id, info.getAddress(), info.getListenPort(), true);
                        }
                        continue;
                    }
                    // [HC-045] Discovered peers are only CANDIDATES. They used to be inserted into the
                    // gossip peer table without any connection: they filled its 50 slots (so real
                    // authenticated peers could no longer be added) and were picked as gossip
                    // targets that silently dropped every message.
                    // [HC-139] about a third party, only that party's own signed record counts
                    if (id != null && !id.equals(localAddress)) {
                        acceptSignedAddress(p);
                    }
                }
            } catch (Exception e) {
                log.error("[P2P] Peer discovery error: {}", e.getMessage());
            }
        });

        gossipEngine.registerHandler(P2PMessage.Type.REQUEST_BLOCKS, msg -> {
            try {
                ObjectMapper mapper = new ObjectMapper();
                @SuppressWarnings("unchecked")
                Map<String, Object> req = mapper.readValue(msg.getPayload(), Map.class);
                long from = ((Number) req.get("fromHeight")).longValue();
                long to = ((Number) req.get("toHeight")).longValue();
                // [HC-067] the requester chose the range: one message could make us load and
                // serialise the whole chain. Clamp to MAX_SYNC_BATCH blocks of what we have.
                from = Math.max(1, from);
                to = Math.min(Math.min(to, from + MAX_SYNC_BATCH - 1), blockchain.getHeight());

                List<Block> blocks = new ArrayList<>();
                for (long i = from; i <= to; i++) {
                    Block b = blockchain.getStorage().loadBlockByHeight((int) i);
                    if (b != null) blocks.add(b);
                    else break;
                }

                if (!blocks.isEmpty()) {
                    byte[] payload = mapper.writeValueAsBytes(blocks);
                    P2PMessage resp = P2PMessage.create(localAddress, privateKey, P2PMessage.Type.BLOCKS_RESPONSE, payload);
                    DataOutputStream out = peerConnections.get(msg.getSenderId());
                    if (out != null) sendMessage(out, resp);
                }
            } catch (Exception e) {
                log.warn("[P2P] Error handling block request: {}", e.getMessage());
            }
        });

        gossipEngine.registerHandler(P2PMessage.Type.BLOCKS_RESPONSE, msg -> {
            try {
                ObjectMapper mapper = new ObjectMapper();
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> rawBlocks = mapper.readValue(msg.getPayload(), List.class);
                if (rawBlocks.size() > MAX_SYNC_BATCH) {
                    peerManager.updatePeerScore(msg.getSenderId(), -5.0);
                    return;
                }
                for (Map<String, Object> raw : rawBlocks) {
                    Block b = mapper.convertValue(raw, Block.class);
                    if (b.getIndex() == blockchain.getHeight() + 1) {
                        try {
                            blockchain.validateBlock(b);
                            // [HC-046] applyBlock -> verifyBlock requires the commit certificate
                            blockchain.applyBlock(b);
                            recordPeerHeight(msg.getSenderId(), b.getIndex());
                            if (consensus instanceof PBFTConsensus)   // [HC-105] catch up with the network's view
                                ((PBFTConsensus) consensus).adoptViewFromCertificate(b);
                        } catch (Exception ve) {
                            log.warn("[P2P] Sync block {} rejected: {}", b.getIndex(), ve.getMessage());
                            peerManager.updatePeerScore(msg.getSenderId(), -5.0);
                            syncSelector.onRejected(msg.getSenderId(), System.currentTimeMillis());   // [HC-096]
                            break; // Stop processing this response
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("[P2P] Error handling blocks response: {}", e.getMessage());
            }
        });

        gossipEngine.registerHandler(P2PMessage.Type.CHECKPOINT, msg -> {
            try {
                ObjectMapper mapper = new ObjectMapper();
                Checkpoint cp = mapper.readValue(msg.getPayload(), Checkpoint.class);

                if (cp.getValidatorSignatures().isEmpty()) {
                    // This is a signature request
                    // [HC-043] sign only a checkpoint that matches OUR chain at that height
                    if (consensus instanceof PBFTConsensus && ((PBFTConsensus) consensus).isValidator(localAddress)
                            && matchesLocalChain(cp)) {
                        String hash = cp.computeCheckpointHash();
                        byte[] sig = Crypto.sign(HexUtils.decode(hash), privateKey);
                        cp.getValidatorSignatures().put(localAddress, HexUtils.encode(sig));

                        byte[] payload = mapper.writeValueAsBytes(cp);
                        P2PMessage resp = P2PMessage.create(localAddress, privateKey, P2PMessage.Type.CHECKPOINT, payload);
                        DataOutputStream out = peerConnections.get(msg.getSenderId());
                        if (out != null) sendMessage(out, resp);
                    }
                } else {
                    // This is a signature response or a finalized checkpoint
                    // [HC-043] only for a checkpoint WE requested, same content, verified signatures
                    Checkpoint pending = pendingCheckpoints.get(cp.getBlockHeight());
                    if (pending == null) return;
                    mergeVerifiedSignatures(pending, cp);

                    if (consensus instanceof PBFTConsensus) {
                        PBFTConsensus pbft = (PBFTConsensus) consensus;
                        int quorum = pbft.quorumSize();   // [HC-002] same bound as commit
                        if (pending.getValidatorSignatures().size() >= quorum) {
                            blockchain.getStorage().saveCheckpoint(pending);
                            log.info("[CHECKPOINT] Finalized checkpoint at height {} with quorum", pending.getBlockHeight());
                            // Optional: broadcast final checkpoint once
                            pendingCheckpoints.remove(pending.getBlockHeight());
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("[P2P] Error handling checkpoint: {}", e.getMessage());
            }
        });

        gossipEngine.registerHandler(P2PMessage.Type.FL_MODEL_BROADCAST, msg -> {
            try {
                String raw = new String(msg.getPayload(), StandardCharsets.UTF_8);
                String[] parts = raw.split(":", 3);
                if (parts.length != 3) {
                    log.warn("[FL] Malformed FL_MODEL_BROADCAST payload");
                    return;
                }

                // [HC-051] only validators may distribute models (sender authenticated by HC-044)
                if (consensus == null || !consensus.isValidator(msg.getSenderId())) {
                    log.warn("[FL] Ignoring model broadcast from non-validator {}", msg.getSenderId());
                    return;
                }
                int round = Integer.parseInt(parts[0]);
                String modelHash = parts[1].trim();
                double[] weights = bytesToWeights(Base64.getDecoder().decode(parts[2]));

                int currentRound = com.hybrid.blockchain.ai.FederatedLearningManager.getInstance().getRoundNumber();
                if (round < currentRound) {
                    log.debug("[FL] Ignoring stale model round={} currentRound={}", round, currentRound);
                    return;
                }

                // [HC-137] only a model whose hash a validator committed on chain
                if (!com.hybrid.blockchain.ai.FederatedLearningManager.getInstance()
                        .applyBroadcastModel(modelHash, weights, round, blockchain.getStorage())) return;

                if (weights.length >= 2) {
                    double phi1 = Math.max(0.0, Math.min(0.99, weights[0]));
                    double theta1 = Math.max(0.0, Math.min(0.99, weights[1]));
                    // [PHASE-0] FIX-1: Global coefficients removed in favor of per-device stats.
                    // New devices will start with these as defaults if implemented in TelemetryAnomalyDetector.
                    log.info("[FL] Received new model round={} hash={} baseline_phi1={} baseline_theta1={}",
                            round,
                            modelHash.length() > 12 ? modelHash.substring(0, 12) : modelHash,
                            String.format("%.3f", phi1),
                            String.format("%.3f", theta1));
                }
            } catch (Exception e) {
                log.warn("[FL] Error applying FL model broadcast: {}", e.getMessage());
            }
        });
    }

    /**
     * Start the peer synchronization loop.
     * Periodically syncs the blockchain state with peers and broadcasts peer lists.
     */
    public void startPeerSync() {
        if (peerSyncTask != null && !peerSyncTask.isCancelled()) {
            return;
        }

        final java.util.concurrent.atomic.AtomicInteger noProgressCount = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicLong lastSyncHeight =
                new java.util.concurrent.atomic.AtomicLong(blockchain.getLatestBlock().getIndex());

        peerSyncTask = peerSyncScheduler.scheduleWithFixedDelay(() -> {
            try {
                boolean progress = syncBlocksWithPeers();

                long currentHeight = blockchain.getLatestBlock().getIndex();
                if (currentHeight == lastSyncHeight.get() && !progress) {
                    int idleRounds = noProgressCount.incrementAndGet();
                    if (idleRounds >= 3) {
                        log.warn("[SYNC] No progress in 3 rounds.");
                        noProgressCount.set(0);
                    }
                } else {
                    noProgressCount.set(0);
                    lastSyncHeight.set(currentHeight);
                }

                broadcastPeerList();
            } catch (Throwable t) {   // a throwing periodic task is cancelled silently
                log.warn("[SYNC] Error during sync: {}", t.getMessage());
            }
        }, 30, 30, TimeUnit.SECONDS);
    }

    /**
     * Attempt to synchronize blocks with connected peers.
     * Requests missing blocks starting from local tip height.
     *
     * @return true if progress was made, false otherwise
     */
    private boolean syncBlocksWithPeers() {
        try {
            long localHeight = blockchain.getLatestBlock().getIndex();
            Collection<PeerManager.PeerInfo> peers = peerManager.getAllPeers();

            if (peers.isEmpty()) {
                return false; // No peers to sync with
            }

            // [HC-096] a random peer among those claiming to be ahead, skipping peers that did not
            // deliver last round or sent rejected blocks (it used to be always the highest claim,
            // so one peer advertising a huge height and delivering nothing stalled catch-up)
            long now = System.currentTimeMillis();
            syncSelector.beforeRound(localHeight, now);
            PeerManager.PeerInfo peer = syncSelector.choose(peers, localHeight, now);
            if (peer == null) return false;
            syncSelector.onRequested(peer.getId(), localHeight + 1);
            return requestBlocksFromPeer(peer, localHeight + 1, peer.getBlockHeight());
        } catch (Exception e) {
            log.warn("[SYNC] Error syncing blocks: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Request missing blocks from a peer.
     *
     * @param peer the peer to request from
     * @param fromHeight the starting block height (inclusive)
     * @param toHeight the ending block height (inclusive)
     * @return true if blocks were received, false otherwise
     */
    private boolean requestBlocksFromPeer(PeerManager.PeerInfo peer, long fromHeight, long toHeight) {
        try {
            DataOutputStream out = peerConnections.get(peer.getId());
            if (out == null) {
                log.debug("[SYNC] No connection to peer {}, skipping block request", peer.getId());
                return false;
            }

            Map<String, Object> data = new HashMap<>();
            data.put("fromHeight", fromHeight);
            data.put("toHeight", Math.min(toHeight, fromHeight + 49)); // Request max 50 blocks at a time

            String payloadJson = new ObjectMapper().writeValueAsString(data);
            byte[] payload = payloadJson.getBytes(java.nio.charset.StandardCharsets.UTF_8);

            // Create and send REQUEST_BLOCKS message
            P2PMessage msg = P2PMessage.create(localAddress, privateKey,
                    P2PMessage.Type.REQUEST_BLOCKS, payload);

            sendMessage(out, msg);
            log.debug("[SYNC] Requested blocks {} to {} from peer {}", fromHeight, data.get("toHeight"), peer.getId());

            return true;
        } catch (Exception e) {
            log.warn("[SYNC] Error requesting blocks from peer: {}", e.getMessage());
            return false;
        }
    }

    public void broadcastPeerList() {  // public: also called by App.java (com.hybrid) seed broadcaster
        try {
            List<Map<String, Object>> list = new ArrayList<>();
            Map<String, Object> self = new HashMap<>();   // [HC-068] advertise our height
            self.put("id", localAddress);
            self.put("height", blockchain.getHeight());
            self.put("port", port);                        // [HC-084] and our listening port
            // [HC-084] the gossip id is hash(sender, type, payload): without a timestamp an
            // unchanged list (same height, e.g. on a stalled chain) is dropped as already seen
            long now = System.currentTimeMillis();
            self.put("ts", now);
            if (advertisedHost != null && !advertisedHost.isBlank()) {
                // [HC-139] where to reach this node, signed with its key so that peers can relay it
                Map<String, Object> signed = signedAddress(privateKey, advertisedHost.trim(), port, now);
                self.put("address", signed.get("address"));
                self.put("pub", signed.get("pub"));
                self.put("addrSig", signed.get("addrSig"));
            }
            list.add(self);
            // [HC-139] about other nodes, relay only their own signed records: an address this node
            // merely observed is not something its receivers can verify (it was, so any peer could
            // point every node at a wrong or internal host)
            List<Map<String, Object>> relayed;
            synchronized (signedAddresses) { relayed = new ArrayList<>(signedAddresses.values()); }
            for (Map<String, Object> r : relayed) {
                if (list.size() > 10) break;
                list.add(r);
            }
            byte[] payload = new ObjectMapper().writeValueAsBytes(list);
            P2PMessage msg = P2PMessage.create(localAddress, privateKey, P2PMessage.Type.PEER_DISCOVERY, payload);
            gossipEngine.originate(msg);   // [HC-188] own message: re-sent copies go out again
        } catch (Exception e) {
            log.warn("[P2P] Error broadcasting peer list: {}", e.getMessage());
        }
    }

    public void start() throws IOException {
        SSLServerSocketFactory ssf = sslContext.getServerSocketFactory();
        serverSocket = ssf.createServerSocket(this.port);
        ((SSLServerSocket) serverSocket).setNeedClientAuth(true); // Force mTLS

        log.info("Secure P2P Node (mTLS) started on port {} ID: {}", port, Crypto.deriveAddress(localPubKey));
        executor.submit(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Socket client = serverSocket.accept();
                    String remoteIp = client.getInetAddress().getHostAddress();

                    // Enforce global peer limit
                    if (peerConnections.size() >= Config.MAX_PEERS) {
                        log.warn("[P2P] Rejecting connection from {}: global peer limit reached", remoteIp);
                        client.close();
                        continue;
                    }

                    // Enforce per-IP limit
                    int count = ipConnectionCounts.getOrDefault(remoteIp, 0);
                    if (count >= MAX_CONN_PER_IP) {
                        log.warn("[P2P] Rejecting connection from {}: per-IP limit reached", remoteIp);
                        client.close();
                        continue;
                    }

                    ipConnectionCounts.put(remoteIp, count + 1);
                    handleConnection(client, true);
                } catch (SocketException e) {
                    break;
                } catch (IOException e) {
                    log.error("[P2P] Error accepting connection", e);
                }
            }
        });
    }

    private void handleConnection(Socket socket, boolean isInbound) {
        executor.submit(() -> {
            DataOutputStream out = null;
            String remotePeerId = null;
            try {
                DataInputStream in = new DataInputStream(socket.getInputStream());
                out = new DataOutputStream(socket.getOutputStream());

                byte[] localNonce = new byte[32];
                new SecureRandom().nextBytes(localNonce);

                if (peerConnections.size() >= Config.MAX_PEERS) {
                    log.warn("[P2P] Rejecting connection: MAX_PEERS ({}) reached.", Config.MAX_PEERS);
                    socket.close();
                    return;
                }

                // [HC-012] Bound the unauthenticated phase: at most MAX_PENDING_HANDSHAKES at once,
                // each must complete within HANDSHAKE_TIMEOUT_MS. Before, there was no timeout at
                // all, so a peer that opened a socket and sent nothing held a thread forever, and
                // half-open connections were not counted against any limit.
                if (pendingHandshakes.incrementAndGet() > MAX_PENDING_HANDSHAKES) {
                    pendingHandshakes.decrementAndGet();
                    log.warn("[P2P] Rejecting connection: {} handshakes already pending", MAX_PENDING_HANDSHAKES);
                    socket.close();
                    return;
                }
                try {
                    socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
                    remotePeerId = !isInbound ? performOutboundHandshake(in, out, localNonce)
                            : performInboundHandshake(in, out, localNonce);
                } finally {
                    pendingHandshakes.decrementAndGet();
                }
                // [HC-135] authenticated peers send a PING when idle, so silence for longer than the
                // idle timeout means the peer is gone (NAT timeout, cable, frozen host). With a read
                // timeout of 0 the reader blocked for ever, the entry stayed, messages to it vanished
                // and nothing redialled. The timeout ends this loop; cleanup and mesh redial follow.
                socket.setSoTimeout((int) Math.max(0, Math.min(Integer.MAX_VALUE, readIdleTimeoutMs)));

                if (peerManager.isBanned(socket.getInetAddress().getHostAddress())) {
                    log.warn("[P2P] Rejecting banned peer {}", remotePeerId);
                    socket.close();
                    return;
                }

                // [HC-011] The handshake proves the peer holds the key for remotePeerId; under PBFT
                // only validators may join the validator network. Before, any key holder was admitted
                // (Sybil identities filling the peer table, eclipse).
                if (!isAuthorisedPeer(remotePeerId)) {
                    log.warn("[P2P] Rejecting {}: not in the validator set", remotePeerId);
                    socket.close();
                    remotePeerId = null;   // nothing registered yet; skip cleanup in finally
                    return;
                }

                peerConnections.put(remotePeerId, out);
                outbound.computeIfAbsent(out, Outbound::new);   // [HC-135] the writer (and its PINGs) starts now
                log.info("[P2P] Secure session established with {} ID: {} (Local: {})",
                        socket.getInetAddress(), remotePeerId, localDID);

                peerManager.addPeer(remotePeerId, socket.getInetAddress().getHostAddress(), socket.getPort());

                ObjectMapper mapper = new ObjectMapper();
                while (true) {
                    int payloadLen = in.readInt();
                    if (payloadLen < 0 || payloadLen > 10 * 1024 * 1024)
                        throw new IOException("Payload too large");

                    byte[] jsonBytes = new byte[payloadLen];
                    in.readFully(jsonBytes);

                    P2PMessage msg = mapper.readValue(jsonBytes, P2PMessage.class);
                    if (msg.getType() == P2PMessage.Type.PING) continue;   // [HC-135] keepalive only
                    gossipEngine.onMessageReceived(msg, remotePeerId);
                }
            } catch (Exception e) {
                if (Config.isDebug()) {
                    log.error("[P2P] Connection error from {}: {}", socket.getInetAddress(), e.getMessage());
                }
            } finally {
                if (remotePeerId != null) {
                    // [HC-084] with mesh dialling two nodes can dial each other at once; closing the
                    // extra connection must not drop the one that replaced it in the table
                    if (peerConnections.remove(remotePeerId, out) || !peerConnections.containsKey(remotePeerId)) {
                        peerManager.removePeer(remotePeerId);
                    }
                }
                closeOutbound(out);   // [HC-134]
                String remoteIp = socket.getInetAddress().getHostAddress();
                ipConnectionCounts.computeIfPresent(remoteIp, (ip, c) -> c > 1 ? c - 1 : null);
                try {
                    socket.close();
                } catch (IOException ignored) {}
            }
        });
    }

    // ── [HC-134] per-connection outbound queues ──────────────────────────────
    // sendMessage was synchronized on this PeerNode and wrote to the socket on the caller's thread.
    // A peer that kept its connection open and stopped reading blocked one writer inside it once
    // its TCP buffer was full, and every other send (votes, proposals, relays, sync) waited on the
    // same monitor: one Byzantine validator could stop the network. Now every connection has its
    // own bounded queue and writer thread; a full queue closes that connection (which also
    // unblocks a write stuck on it), and nothing else waits.

    /** Frames queued per connection before a peer that does not read is disconnected. */
    static final int OUTBOUND_QUEUE_CAPACITY = 4096;

    private final Map<DataOutputStream, Outbound> outbound = new ConcurrentHashMap<>();

    // ── [HC-135] keepalive ───────────────────────────────────────────────────
    /** Idle time after which a connection's writer sends a PING. */
    private volatile long keepaliveMs = 15_000;
    /** Silence after which a connection is closed (three missed PINGs). */
    private volatile long readIdleTimeoutMs = 45_000;

    /** Test hook: keepalive timing (pingMs <= 0 sends no PINGs: a peer that went silent). */
    void setKeepalive(long pingMs, long idleTimeoutMs) {
        this.keepaliveMs = pingMs;
        this.readIdleTimeoutMs = idleTimeoutMs;
    }

    private byte[] pingFrame() throws IOException {
        byte[] ts = Long.toString(System.currentTimeMillis()).getBytes(StandardCharsets.UTF_8);
        return new ObjectMapper().writeValueAsBytes(P2PMessage.create(localAddress, privateKey, P2PMessage.Type.PING, ts));
    }

    private final class Outbound implements Runnable {
        final DataOutputStream out;
        final java.util.concurrent.BlockingQueue<byte[]> queue =
                new java.util.concurrent.LinkedBlockingQueue<>(OUTBOUND_QUEUE_CAPACITY);
        volatile boolean closed;

        Outbound(DataOutputStream out) {
            this.out = out;
            Thread t = new Thread(this, "p2p-writer");
            t.setDaemon(true);
            t.start();
        }

        @Override
        public void run() {
            try {
                long lastWrite = System.currentTimeMillis();
                while (!closed) {
                    long ping = keepaliveMs;
                    byte[] frame = queue.poll(ping > 0 ? Math.min(1000, ping) : 1000, java.util.concurrent.TimeUnit.MILLISECONDS);
                    if (frame == null) {
                        if (ping <= 0 || System.currentTimeMillis() - lastWrite < ping) continue;
                        frame = pingFrame();   // [HC-135] idle: tell the peer we are alive
                    }
                    out.writeInt(frame.length);
                    out.write(frame);
                    out.flush();
                    lastWrite = System.currentTimeMillis();
                }
            } catch (Exception e) {
                // the socket closed or failed: handleConnection cleans up the connection
            } finally {
                close();
            }
        }

        private final java.util.concurrent.atomic.AtomicBoolean stopped = new java.util.concurrent.atomic.AtomicBoolean();

        void close() {
            if (!stopped.compareAndSet(false, true)) return;   // idempotent
            closed = true;
            queue.clear();
            outbound.remove(out, this);
            try { out.close(); } catch (IOException ignored) { }   // also unblocks a stuck write
        }
    }

    void sendMessage(DataOutputStream out, P2PMessage msg) {
        if (out == null) return;
        byte[] json;
        try {
            json = new ObjectMapper().writeValueAsBytes(msg);
        } catch (IOException e) {
            log.warn("[P2P] Cannot serialise {} message: {}", msg.getType(), e.getMessage());
            return;
        }
        Outbound ob = outbound.computeIfAbsent(out, Outbound::new);
        if (ob.closed) return;
        if (!ob.queue.offer(json)) {
            log.warn("[P2P] A peer is not reading ({} frames queued): disconnecting it", OUTBOUND_QUEUE_CAPACITY);
            ob.close();
        }
    }

    /** [HC-134] Stops the writer of a connection that ended. */
    private void closeOutbound(DataOutputStream out) {
        Outbound ob = out == null ? null : outbound.remove(out);
        if (ob != null) ob.close();
    }

    private String performInboundHandshake(DataInputStream in, DataOutputStream out, byte[] localNonce) throws Exception {
        if (in.readInt() != MsgType.HELLO.ordinal())
            throw new IOException("Expected HELLO");
        if (in.readInt() != HELLO_LENGTH)
            throw new IOException("Bad HELLO length");
        if (in.readInt() != PROTOCOL_VERSION || in.readInt() != Config.NETWORK_ID)
            throw new IOException("Mismatch");
        checkRuleFlags(in.readInt());
        byte[] remoteNonce = new byte[32];
        in.readFully(remoteNonce);
        checkGenesis(in);   // [HC-154]

        sendHello(out, localNonce);
        sendChallenge(out, localPubKey, Crypto.sign(handshakeDigest(remoteNonce, localAddress, Config.NETWORK_ID), privateKey));

        if (in.readInt() != MsgType.CHALLENGE.ordinal())
            throw new IOException("Expected CHALLENGE");
        int challengeLen = in.readInt();
        // [HC-007] a CHALLENGE is exactly a 33-byte compressed key + a 64-byte signature; reject
        // any other length BEFORE allocating (the peer-chosen length used to size the buffer)
        if (challengeLen != CHALLENGE_LENGTH)
            throw new IOException("Bad CHALLENGE length " + challengeLen);
        byte[] remotePubKey = new byte[33];
        in.readFully(remotePubKey);
        byte[] remoteSig = new byte[challengeLen - 33];
        in.readFully(remoteSig);

        if (!Crypto.verify(handshakeDigest(localNonce, Crypto.deriveAddress(remotePubKey), Config.NETWORK_ID), remoteSig, remotePubKey))
            throw new IOException("Identity verification failed");

        out.writeInt(MsgType.HANDSHAKE_OK.ordinal());
        out.writeInt(0);
        out.flush();
        return Crypto.deriveAddress(remotePubKey);
    }

    private String performOutboundHandshake(DataInputStream in, DataOutputStream out, byte[] localNonce)
            throws Exception {
        sendHello(out, localNonce);

        if (in.readInt() != MsgType.HELLO.ordinal())
            throw new IOException("Expected HELLO");
        if (in.readInt() != HELLO_LENGTH)
            throw new IOException("Bad HELLO length");
        if (in.readInt() != PROTOCOL_VERSION || in.readInt() != Config.NETWORK_ID)
            throw new IOException("Mismatch");
        checkRuleFlags(in.readInt());
        byte[] remoteNonce = new byte[32];
        in.readFully(remoteNonce);
        checkGenesis(in);   // [HC-154]

        if (in.readInt() != MsgType.CHALLENGE.ordinal())
            throw new IOException("Expected CHALLENGE");
        int challengeLen = in.readInt();
        // [HC-007] a CHALLENGE is exactly a 33-byte compressed key + a 64-byte signature; reject
        // any other length BEFORE allocating (the peer-chosen length used to size the buffer)
        if (challengeLen != CHALLENGE_LENGTH)
            throw new IOException("Bad CHALLENGE length " + challengeLen);
        byte[] remotePubKey = new byte[33];
        in.readFully(remotePubKey);
        byte[] remoteSig = new byte[challengeLen - 33];
        in.readFully(remoteSig);

        if (!Crypto.verify(handshakeDigest(localNonce, Crypto.deriveAddress(remotePubKey), Config.NETWORK_ID), remoteSig, remotePubKey))
            throw new IOException("Identity verification failed");

        sendChallenge(out, localPubKey, Crypto.sign(handshakeDigest(remoteNonce, localAddress, Config.NETWORK_ID), privateKey));

        if (in.readInt() != MsgType.HANDSHAKE_OK.ordinal())
            throw new IOException("Peer rejected handshake");
        in.readInt();
        return Crypto.deriveAddress(remotePubKey);
    }

    private void sendHello(DataOutputStream out, byte[] nonce) throws IOException {
        out.writeInt(MsgType.HELLO.ordinal());
        out.writeInt(HELLO_LENGTH);
        out.writeInt(PROTOCOL_VERSION);
        out.writeInt(Config.NETWORK_ID);
        out.writeInt(ruleFlags());   // [HC-008]
        out.write(nonce);
        out.write(localGenesis());   // [HC-154]
        out.flush();
    }

    private void sendChallenge(DataOutputStream out, byte[] pubKey, byte[] sig) throws IOException {
        out.writeInt(MsgType.CHALLENGE.ordinal());
        out.writeInt(pubKey.length + sig.length);
        out.write(pubKey);
        out.write(sig);
        out.flush();
    }

    private void handleConsensusMessage(P2PMessage msg) {
        try {
            if (consensus instanceof PBFTConsensus) {
                PBFTConsensus pbft = (PBFTConsensus) consensus;
                ObjectMapper mapper = new ObjectMapper();
                Map<String, Object> data = mapper.readValue(msg.getPayload(), Map.class);

                String valId = (String) data.get("validatorId");
                String msgSubtype = (String) data.get("subtype");
                long view = pbft.getViewNumber();
                if ("NEW_VIEW".equals(msgSubtype)) {
                    handleNewView(pbft, mapper, data);
                    return;
                }
                byte[] sig = HexUtils.decode((String) data.get("signature"));

                if ("PREPARE".equals(msgSubtype)) {
                    long seq = ((Number) data.get("sequenceNumber")).longValue();
                    String hash = (String) data.get("blockHash");
                    // [HC-131] verified against the view the vote was signed in
                    long voteView = data.get("view") instanceof Number ? ((Number) data.get("view")).longValue() : view;
                    pbft.addPrepareVote(voteView, seq, hash, valId, sig);
                    // commit the hash that reached the quorum, not the hash of this vote
                    String prepared = pbft.getQuorumHash(seq, PBFTConsensus.Phase.PREPARE);
                    if (prepared != null) {
                        sendCommit(pbft, seq, prepared, view);
                    }
                } else if ("COMMIT".equals(msgSubtype)) {
                    long seq = ((Number) data.get("sequenceNumber")).longValue();
                    String hash = (String) data.get("blockHash");
                    long voteView = data.get("view") instanceof Number ? ((Number) data.get("view")).longValue() : view;   // [HC-131]
                    pbft.addCommitVote(voteView, seq, hash, valId, sig);
                    if (pbft.hasQuorum(seq, PBFTConsensus.Phase.COMMIT)) {
                        applyBlockAtSequence(pbft, seq);
                    }
                } else if ("VIEW_CHANGE".equals(msgSubtype)) {
                    if (data.get("viewChangeProof") != null) {
                        // [O-1] VIEW_CHANGE with the sender's prepared proof
                        pbft.addViewChange(mapper.convertValue(data.get("viewChangeProof"),
                                PBFTConsensus.ViewChangeProof.class));
                    } else {
                        long newView = ((Number) data.get("newView")).longValue();
                        long lastSeq = ((Number) data.get("lastSeq")).longValue();
                        pbft.addViewChangeVote(newView, lastSeq, valId, sig);
                    }
                }
            }
        } catch (Exception e) {
            log.error("[P2P] Error processing consensus message: {}", e.getMessage());
        }
    }

    /**
     * [HC-153] The score penalty for a rejected BLOCK: only for what the signer provably got wrong,
     * whatever this node's state (a bad signature, hash or tx root, an unknown proposer). A block
     * for a height this node does not have, on another branch, ahead of its clock or over the size
     * limit costs nothing: those rejections came from the receiver's own state, and penalising them
     * made a lagging node ban every honest leader in turn.
     */
    public static double blockPenalty(Exception e) {
        if (!(e instanceof BlockValidationException) || e.getMessage() == null) return 0;
        String m = e.getMessage();
        if (m.startsWith("Invalid proposer signature") || m.startsWith("Block hash mismatch")
                || m.startsWith("Invalid tx root") || m.startsWith("Unknown validator")
                || m.startsWith("Block has no") || m.startsWith("Block is null")) return -10.0;
        return 0;
    }

    /** A BLOCK message: a proposal to vote on (validators), or a block to apply (others). */
    void onProposal(Block block) throws Exception {
        blockchain.validateBlock(block);

        if (consensus instanceof PBFTConsensus) {
            PBFTConsensus pbft = (PBFTConsensus) consensus;
            if (pbft.isValidator(localAddress)) {
                long seq = block.getIndex();
                String hash = block.getHash();
                long view = pbft.getViewNumber();

                // [HC-087] vote only on the current view's leader, and at most once per (view, height).
                // Before, any validator's block got a PREPARE, and a second proposal at the same
                // height produced two signed PREPAREs: valid equivocation evidence against this node.
                if (!pbft.isFromCurrentLeader(block)) {
                    log.warn("[PBFT] Ignoring proposal {} at seq {} from {}: not the leader of view {}",
                            hash, seq, block.getValidatorId(), view);
                    return;
                }
                // [HC-103] block time had no lower bound: a Byzantine leader could let it drift behind
                // real time (it anchors the ±10 min reading window and expiry checks). A fresh proposal
                // must be timely, mirroring the MAX_TIMESTAMP_DRIFT future bound. Sync and NEW_VIEW
                // re-proposals are exempt: they are legitimately old and carry their own proof.
                if (block.getTimestamp() < System.currentTimeMillis() - Config.MAX_TIMESTAMP_DRIFT) {
                    log.warn("[PBFT] Ignoring proposal {} at seq {}: timestamp {} is more than {} ms behind this node's clock",
                            hash, seq, block.getTimestamp(), Config.MAX_TIMESTAMP_DRIFT);
                    return;
                }
                // [HC-132] commit lock: after this node sent COMMIT for a block at this height, a fresh
                // proposal of another block there gets no PREPARE, in any later view. Only a NEW_VIEW whose
                // prepared proof justifies another block (handleNewView) may move it. Before, the vote lock
                // was per view, so after a view change a Byzantine leader could get honest validators that
                // had COMMITted A to PREPARE B at the same height and finalise both (agreement broken, f = 1).
                String locked = lockedHash(seq);
                if (locked != null && !locked.equals(hash)) {
                    log.warn("[PBFT] Ignoring proposal {} at seq {}: this node COMMITted {} at that height", hash, seq, locked);
                    return;
                }
                // [HC-140] execute before voting: validateBlock above is structural only, so a quorum
                // used to commit blocks no node could apply, which locked the height for ever. Checked
                // before the vote is reserved, so a bad proposal does not use up this view's vote.
                try {
                    blockchain.verifyExecution(block);
                } catch (Exception notApplicable) {
                    log.warn("[PBFT] Ignoring proposal {} at seq {}: {}", hash, seq, notApplicable.getMessage());
                    return;
                }
                // [HC-189] a jailed validator follows the chain (it applies the block once the others
                // commit it) but casts no vote: every peer refuses it, and it logged an ERROR per block
                if (!pbft.canVote(localAddress)) {
                    pbft.setPendingBlock(seq, block);
                    if (pbft.hasQuorum(seq, PBFTConsensus.Phase.COMMIT)) applyBlockAtSequence(pbft, seq);
                    return;
                }
                if (!pbft.reserveOwnVote(PBFTConsensus.Phase.PREPARE, view, seq, hash)) {
                    log.warn("[PBFT] Ignoring proposal {} at seq {}: already PREPAREd another block in view {}",
                            hash, seq, view);
                    return;
                }
                pbft.setPendingBlock(seq, block);

                PBFTConsensus.PBFTMessage prepMsg = new PBFTConsensus.PBFTMessage(
                        PBFTConsensus.Phase.PREPARE, view, seq, hash, localAddress);
                prepMsg.sign(privateKey);
                pbft.addPrepareVote(view, seq, hash, localAddress, prepMsg.signature);   // [HC-131] the signed view
                pbft.getMessenger().broadcastPrepare(view, seq, hash, localAddress, prepMsg.signature);

                String prepared = pbft.getQuorumHash(seq, PBFTConsensus.Phase.PREPARE);
                if (prepared != null) {
                    sendCommit(pbft, seq, prepared, view);
                }
                // [HC-138] the COMMIT quorum may have arrived before the block itself
                if (pbft.hasQuorum(seq, PBFTConsensus.Phase.COMMIT)) applyBlockAtSequence(pbft, seq);
            }
        } else {
            blockchain.applyBlock(block);
        }
    }

    /**
     * [HC-132] The block this node sent COMMIT for at {@code seq}, or null. [HC-133] Falls back to
     * the durable signing record, so the lock survives a restart.
     */
    String lockedHash(long seq) {
        String mark = sentCommits.get(seq);
        if (mark != null) return mark.substring(0, mark.lastIndexOf('@'));
        return consensus instanceof PBFTConsensus ? ((PBFTConsensus) consensus).ownCommitHash(seq) : null;
    }

    private void sendCommit(PBFTConsensus pbft, long seq, String hash, long view) {
        if (!pbft.canVote(localAddress)) return;   // [HC-189]
        // [HC-133] after a restart sentCommits is empty: the signed record still locks the height
        String locked = lockedHash(seq);
        if (locked != null && !locked.equals(hash) && !hash.equals(pbft.getJustifiedHash(seq))) return;
        final String mark = hash + "@" + view;
        final boolean[] send = {false};
        sentCommits.compute(seq, (k, prev) -> {
            if (prev == null) { send[0] = true; return mark; }
            if (prev.equals(mark)) return prev;
            String prevHash = prev.substring(0, prev.lastIndexOf('@'));
            // [O-1] the same block again in a later view, or the block a NEW_VIEW re-proposed
            if (prevHash.equals(hash) || hash.equals(pbft.getJustifiedHash(seq))) { send[0] = true; return mark; }
            return prev;   // never commit two different blocks at one height otherwise
        });
        // [HC-087] one COMMIT per (view, height) as well
        if (send[0] && pbft.reserveOwnVote(PBFTConsensus.Phase.COMMIT, view, seq, hash)) {
            PBFTConsensus.PBFTMessage commitMsg = new PBFTConsensus.PBFTMessage(
                    PBFTConsensus.Phase.COMMIT, view, seq, hash, localAddress);
            commitMsg.sign(privateKey);
            pbft.addCommitVote(view, seq, hash, localAddress, commitMsg.signature);   // [HC-131]
            pbft.getMessenger().broadcastCommit(view, seq, hash, localAddress, commitMsg.signature);
        }
    }

    private void applyBlockAtSequence(PBFTConsensus pbft, long seq) {
        if (appliedSequences.computeIfAbsent(seq, k -> new AtomicBoolean(false)).compareAndSet(false, true)) {
            Block block = pbft.removePendingBlock(seq);
            if (block == null) {
                // [HC-138] the quorum is here but the block is not (yet): leave the height open, so
                // the block's arrival can apply it. The flag used to stay set, and this height could
                // then only arrive by sync (30 s rounds).
                appliedSequences.get(seq).set(false);
                return;
            }
            if (block != null) {
                try {
                    // [S7-01] The commit certificate must be for THIS block. hasQuorum()
                    // tells us *a* quorum exists; it does not tell us it was for the block
                    // sitting in pendingBlocks[seq]. Without this check a node could apply a
                    // block that no quorum ever voted for.
                    String quorumHash = pbft.getQuorumHash(seq, PBFTConsensus.Phase.COMMIT);
                    // [HC-046] no quorum at all is also a rejection (null used to fall through)
                    if (quorumHash == null || !quorumHash.equals(block.getHash()) || block.getIndex() != seq) {
                        log.error("[CONSENSUS] REJECTED block {} at seq {}: commit quorum was for {}",
                                block.getHash(), seq, quorumHash);
                        appliedSequences.get(seq).set(false); // allow the correct block later
                        return;
                    }
                    // [HC-046] the certificate is stored with the block, so peers that sync it
                    // later can verify the quorum themselves; verifyBlock accepts it.
                    // [HC-128] no markCommitted here: Blockchain marks the block once it is applied
                    // (it used to be marked first, so a failed apply left a phantom commit)
                    block.setCommitCertificate(pbft.buildCommitCertificate(seq, block.getHash()));
                    blockchain.applyBlock(block);
                    log.info("[CONSENSUS] Applied block {} hash: {}", seq, block.getHash());
                    // Bug 7 fix: prune old entries to prevent unbounded memory growth
                    long cutoff = seq - 100;
                    if (cutoff > 0) {
                        appliedSequences.entrySet().removeIf(e -> e.getKey() < cutoff);
                        sentCommits.entrySet().removeIf(e -> e.getKey() < cutoff);
                    }
                } catch (Exception e) {
                    log.error("[CONSENSUS] Failed to apply block {}: {}", seq, e.getMessage());
                    // [HC-138] a failed apply leaves the height open for another delivery or for sync
                    if (blockchain.getHeight() < seq) appliedSequences.get(seq).set(false);
                }
            }
        }
    }

    private void broadcastPBFT(String subtype, Map<String, Object> data) {
        try {
            data.put("subtype", subtype);
            byte[] payload = new ObjectMapper().writeValueAsBytes(data);
            P2PMessage msg = P2PMessage.create(localAddress, privateKey, P2PMessage.Type.CONSENSUS, payload);
            gossipEngine.originate(msg);   // [HC-188] own message: re-sent copies go out again
        } catch (Exception e) {
            log.error("Error broadcasting PBFT message: {}", e.getMessage());
        }
    }

    @Override
    public void broadcastPrepare(long seq, String hash, String valId, byte[] sig) {
        PBFTConsensus pbft = consensus instanceof PBFTConsensus ? (PBFTConsensus) consensus : null;
        broadcastPrepare(pbft == null ? 0 : pbft.getViewNumber(), seq, hash, valId, sig);
    }

    /** [HC-131] the view travels with the vote, so receivers verify it against that view */
    @Override
    public void broadcastPrepare(long view, long seq, String hash, String valId, byte[] sig) {
        Map<String, Object> data = new HashMap<>();
        data.put("view", view);
        data.put("sequenceNumber", seq);
        data.put("blockHash", hash);
        data.put("validatorId", valId);
        data.put("signature", HexUtils.encode(sig));
        broadcastPBFT("PREPARE", data);
    }

    @Override
    public void broadcastCommit(long seq, String hash, String valId, byte[] sig) {
        PBFTConsensus pbft = consensus instanceof PBFTConsensus ? (PBFTConsensus) consensus : null;
        broadcastCommit(pbft == null ? 0 : pbft.getViewNumber(), seq, hash, valId, sig);
    }

    /** [HC-131] */
    @Override
    public void broadcastCommit(long view, long seq, String hash, String valId, byte[] sig) {
        Map<String, Object> data = new HashMap<>();
        data.put("view", view);
        data.put("sequenceNumber", seq);
        data.put("blockHash", hash);
        data.put("validatorId", valId);
        data.put("signature", HexUtils.encode(sig));
        broadcastPBFT("COMMIT", data);
    }

    @Override
    public void broadcastViewChange(long newView, long lastSeq, String valId, byte[] sig) {
        Map<String, Object> data = new HashMap<>();
        data.put("newView", newView);
        data.put("lastSeq", lastSeq);
        data.put("validatorId", valId);
        data.put("signature", HexUtils.encode(sig));
        broadcastPBFT("VIEW_CHANGE", data);
    }

    /** [O-1] VIEW_CHANGE with the prepared proof; the flat fields stay for older receivers. */
    @Override
    public void broadcastViewChangeProof(PBFTConsensus.ViewChangeProof vc) {
        Map<String, Object> data = new HashMap<>();
        data.put("newView", vc.newView);
        data.put("lastSeq", vc.lastSeq);
        data.put("validatorId", vc.validatorId);
        data.put("signature", vc.signature);
        data.put("viewChangeProof", vc);
        broadcastPBFT("VIEW_CHANGE", data);
    }

    /** [O-1] NEW_VIEW from the leader of the new view. */
    @Override
    public void broadcastNewViewProof(PBFTConsensus.NewViewProof nv) {
        Map<String, Object> data = new HashMap<>();
        data.put("validatorId", nv.leaderId);
        data.put("newViewProof", nv);
        broadcastPBFT("NEW_VIEW", data);
    }

    /**
     * [O-1] Verifies a NEW_VIEW and, when it re-proposes a prepared block, PREPAREs that block in
     * the new view. A NEW_VIEW that re-proposes nothing leaves the new leader free to propose.
     */
    private void handleNewView(PBFTConsensus pbft, ObjectMapper mapper, Map<String, Object> data) throws Exception {
        PBFTConsensus.NewViewProof nv = mapper.convertValue(data.get("newViewProof"), PBFTConsensus.NewViewProof.class);
        Block block = pbft.acceptNewView(nv);
        if (block == null || !pbft.isValidator(localAddress)) return;
        long seq = block.getIndex();
        if (seq != blockchain.getHeight() + 1) return;   // already applied, or we are behind: sync handles it
        blockchain.validateBlock(block);
        blockchain.verifyExecution(block);   // [HC-140] a re-proposed block is executed before the vote too
        // [HC-132] a NEW_VIEW may re-propose another block than the one this node COMMITted only if its
        // prepared proof justifies exactly that block (acceptNewView verified the proof)
        String locked = lockedHash(seq);
        if (locked != null && !locked.equals(block.getHash()) && !block.getHash().equals(pbft.getJustifiedHash(seq))) {
            log.warn("[PBFT] NEW_VIEW re-proposes {} at seq {}, but this node COMMITted {} and no prepared proof moves it",
                    block.getHash(), seq, locked);
            return;
        }
        long view = pbft.getViewNumber();
        // [HC-087] the re-proposed block keeps its original proposer (acceptNewView checked the new
        // leader's NEW_VIEW); still at most one PREPARE per (view, height)
        if (!pbft.canVote(localAddress)) {   // [HC-189] jailed: keep the block, cast no vote
            pbft.setPendingBlock(seq, block);
            if (pbft.hasQuorum(seq, PBFTConsensus.Phase.COMMIT)) applyBlockAtSequence(pbft, seq);
            return;
        }
        if (!pbft.reserveOwnVote(PBFTConsensus.Phase.PREPARE, view, seq, block.getHash())) return;
        pbft.setPendingBlock(seq, block);
        PBFTConsensus.PBFTMessage prep = new PBFTConsensus.PBFTMessage(
                PBFTConsensus.Phase.PREPARE, view, seq, block.getHash(), localAddress);
        prep.sign(privateKey);
        pbft.addPrepareVote(view, seq, block.getHash(), localAddress, prep.signature);   // [HC-131]
        pbft.getMessenger().broadcastPrepare(view, seq, block.getHash(), localAddress, prep.signature);
        String prepared = pbft.getQuorumHash(seq, PBFTConsensus.Phase.PREPARE);
        if (prepared != null) sendCommit(pbft, seq, prepared, view);
        if (pbft.hasQuorum(seq, PBFTConsensus.Phase.COMMIT)) applyBlockAtSequence(pbft, seq);   // [HC-138]
    }

    @Override
    public void broadcastNewView(long newView, List<PBFTConsensus.PBFTMessage> proofs, List<Block> recoveredBlocks, String valId) {
        Map<String, Object> data = new HashMap<>();
        data.put("newView", newView);
        data.put("validatorId", valId);
        // In a production system, we'd serialize the proofs and blocks
        data.put("proofCount", proofs.size());
        broadcastPBFT("NEW_VIEW", data);
    }

    public void broadcastTransaction(Transaction tx) {
        byte[] payload = blockchain.serializeTransaction(tx);
        P2PMessage msg = P2PMessage.create(localAddress, privateKey, P2PMessage.Type.TRANSACTION, payload);
        gossipEngine.originate(msg);   // [HC-188] own message: re-sent copies go out again
    }

    public void broadcastFLModel(int round, String modelHash, double[] weights) {
        if (weights == null || weights.length == 0 || modelHash == null || modelHash.isBlank()) {
            return;
        }

        try {
            byte[] payloadBytes = weightsToBytes(weights);
            String encodedWeights = Base64.getEncoder().encodeToString(payloadBytes);
            String payload = round + ":" + modelHash + ":" + encodedWeights;
            P2PMessage msg = P2PMessage.create(localAddress, privateKey,
                    P2PMessage.Type.FL_MODEL_BROADCAST,
                    payload.getBytes(StandardCharsets.UTF_8));
            gossipEngine.originate(msg);   // [HC-188] own message: re-sent copies go out again
            log.info("[FL] Broadcast model round={} hash={}", round,
                    modelHash.length() > 12 ? modelHash.substring(0, 12) : modelHash);
        } catch (Exception e) {
            log.warn("[FL] Failed to broadcast model: {}", e.getMessage());
        }
    }

    private static byte[] weightsToBytes(double[] weights) {
        ByteBuffer buffer = ByteBuffer.allocate(weights.length * Double.BYTES);
        for (double weight : weights) {
            buffer.putDouble(weight);
        }
        return buffer.array();
    }

    private static double[] bytesToWeights(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        double[] weights = new double[bytes.length / Double.BYTES];
        for (int i = 0; i < weights.length; i++) {
            weights[i] = buffer.getDouble();
        }
        return weights;
    }

    /**
     * Broadcast a block to all connected peers via gossip.
     *
     * @param block the block to broadcast
     */
    public void broadcastBlock(Block block) {
        byte[] payload = blockchain.serializeBlock(block);
        P2PMessage msg = P2PMessage.create(localAddress, privateKey, P2PMessage.Type.BLOCK, payload);
        gossipEngine.originate(msg);   // [HC-188] own message: re-sent copies go out again
    }

    public void broadcastCheckpointRequest(Checkpoint cp) {
        try {
            pendingCheckpoints.put(cp.getBlockHeight(), cp);
            // [HC-043] count our own signature (the local "response" had no connection to go to)
            if (consensus instanceof PBFTConsensus && consensus.isValidator(localAddress) && matchesLocalChain(cp)) {
                cp.getValidatorSignatures().put(localAddress,
                        HexUtils.encode(Crypto.sign(HexUtils.decode(cp.computeCheckpointHash()), privateKey)));
            }
            // the REQUEST carries no signatures (an empty map is what marks it as a request)
            Checkpoint request = new Checkpoint(cp.getBlockHeight(), cp.getBlockHash(), cp.getStateRoot(),
                    cp.getUtxoRoot(), cp.getTimestamp(), new HashMap<>());
            byte[] payload = new ObjectMapper().writeValueAsBytes(request);
            P2PMessage msg = P2PMessage.create(localAddress, privateKey, P2PMessage.Type.CHECKPOINT, payload);
            gossipEngine.originate(msg);   // [HC-188] own message: re-sent copies go out again
        } catch (Exception e) {
            log.error("[P2P] Failed to broadcast checkpoint request", e);
        }
    }

    /**
     * Disconnect a specific peer by ID.
     * Used for administrative peer management.
     *
     * @param peerId the ID of the peer to disconnect
     */
    public void disconnectPeer(String peerId) {
        DataOutputStream out = peerConnections.remove(peerId);
        if (out != null) {
            closeOutbound(out);   // [HC-134]
            try {
                out.close();
                log.info("[P2P] Disconnected peer: {}", peerId);
            } catch (IOException e) {
                log.warn("[P2P] Error closing connection to peer {}: {}", peerId, e.getMessage());
            }
        }
        peerManager.removePeer(peerId);
    }

    /**
     * Gracefully stop the P2P node, closing all peer connections and shutting down the executor.
     *
     * @throws IOException if an I/O error occurs
     */
    public void stop() throws IOException {
        log.info("[P2P] Stopping peer node...");

        // Close server socket to stop accepting new connections
        if (serverSocket != null && !serverSocket.isClosed()) {
            serverSocket.close();
            log.debug("[P2P] Server socket closed");
        }

        // Close all peer connections
        for (DataOutputStream out : peerConnections.values()) {
            try {
                out.close();
            } catch (IOException ignored) {}
        }
        peerConnections.clear();
        log.debug("[P2P] All peer connections closed");

        // Shut down executor
        if (peerSyncTask != null) {
            peerSyncTask.cancel(true);
        }
        peerSyncScheduler.shutdownNow();
        executor.shutdownNow();
        if (consensus != null) {
            consensus.shutdown();
        }
        log.debug("[P2P] Executor and consensus shut down");
    }

    /**
     * Shutdown method for backward compatibility. Delegates to stop().
     *
     * @throws IOException if an I/O error occurs
     */
    public void shutdown() throws IOException {
        stop();
        blockchain.shutdown();
    }

    /**
     * Connect to a peer via mTLS and initiate a peer connection.
     *
     * @param host the peer's hostname or IP address
     * @param port the peer's P2P port
     */
    public void connectToPeer(String host, int port) {
        if (peerConnections.size() >= Config.MAX_PEERS) {
            log.debug("[P2P] Skip connecting to {}:{}: MAX_PEERS reached.", host, port);
            return;
        }
        executor.submit(() -> {
            try {
                SSLSocketFactory sf = sslContext.getSocketFactory();
                SSLSocket socket = (SSLSocket) sf.createSocket(host, port);
                socket.startHandshake();

                handleConnection(socket, false);
                log.info("[P2P] Connected to peer via mTLS: {}:{}", host, port);
            } catch (IOException e) {
                log.warn("[P2P] mTLS connection failed to {}:{} - {}", host, port, e.getMessage());
            }
        });
    }

    /**
     * [HC-080] Keeps a connection to the seed: whenever this node has no connected peer, it dials
     * the seed again every {@code periodMs}. Before, the seed was dialled exactly once at start-up;
     * a node that started before its seed got "connection refused", never retried, had no peers,
     * and could never sync (found by the first live Docker run of the fault-injection harness).
     */
    public void maintainSeedConnection(String host, int port, long periodMs) {
        peerSyncScheduler.scheduleWithFixedDelay(() -> {
            try {
                if (peerConnections.isEmpty()) {
                    log.info("[P2P] No connected peers; dialling seed {}:{}", host, port);
                    connectToPeer(host, port);
                }
            } catch (Throwable t) {   // keep the periodic task alive
                log.warn("[P2P] Seed reconnect attempt failed: {}", t.getMessage());
            }
        }, 0, periodMs, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /**
     * [HC-084] Dials discovered peers this node is not connected to (at most 8 per round), so the
     * network becomes a mesh instead of a star around the seed. Discovered peers used to be
     * recorded and never dialled: in the live leader-crash run the seed was the leader, and when it
     * was killed the three survivors had no connection to each other and could never form a
     * quorum. The handshake still decides who is admitted.
     */
    public void maintainMesh(long periodMs) {
        if (advertisedHost == null || advertisedHost.isBlank()) {
            // [HC-139] peers relay only self-signed addresses: without one, only nodes that connect
            // to this node directly can learn where it is
            log.warn("[P2P] P2P_ADVERTISED_HOST is not set: other nodes can reach this node only after it dials them");
        }
        peerSyncScheduler.scheduleWithFixedDelay(() -> {
            try {
                int dialled = 0;
                for (Map.Entry<String, String> c : getDiscoveredPeers().entrySet()) {
                    if (dialled >= 8) break;
                    String id = c.getKey();
                    if (id.equals(localAddress) || peerConnections.containsKey(id)) continue;
                    int colon = c.getValue().lastIndexOf(':');
                    if (colon <= 0) continue;
                    connectToPeer(c.getValue().substring(0, colon), Integer.parseInt(c.getValue().substring(colon + 1)));
                    dialled++;
                }
            } catch (Throwable t) {   // keep the periodic task alive
                log.warn("[P2P] Mesh maintenance failed: {}", t.getMessage());
            }
        }, periodMs, periodMs, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    public Collection<PeerManager.PeerInfo> getPeers() {
        return peerManager.getAllPeers();
    }

    public String getLocalAddress() {
        return localAddress;
    }

    public Blockchain getBlockchain() {
        return blockchain;
    }

    public PeerManager getPeerManager() {
        return peerManager;
    }

    public GossipEngine getGossipEngine() {
        return gossipEngine;
    }
}
