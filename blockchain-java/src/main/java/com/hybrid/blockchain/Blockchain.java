package com.hybrid.blockchain;

import java.io.IOException;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hybrid.blockchain.lifecycle.DeviceLifecycleManager;
import com.hybrid.blockchain.security.RateLimiter;
import com.hybrid.blockchain.consensus.PBFTConsensus;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.ReadWriteLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Core Blockchain implementation for HybridChain.
 * Manages the chain state, transaction processing, and consensus integration.
 */
public class Blockchain {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Logger log = LoggerFactory.getLogger(Blockchain.class);
    /** [HC-022] keys under which a block snapshot records chain-level counters. */
    static final String SNAP_TOTAL_MINTED = "_totalMinted";
    static final String SNAP_BASE_FEE = "_baseFee";

    protected List<Block> chain;
    private Mempool mempool;
    protected UTXOSet utxo;
    protected AccountState state;
    protected Storage storage;
    private final FeeMarket feeMarket;
    private int difficulty;
    protected Consensus consensus;
    private final HardwareManager hardwareManager;
    private final RateLimiter transactionRateLimiter;
    private volatile boolean paused = false;   // [HC-034] written by REST, read by the proposer thread
    private final ReadWriteLock lock = new ReentrantReadWriteLock();

    /** [HC-164] The chain lock, so REST reads of live state exclude block apply. */
    public ReadWriteLock getChainLock() { return lock; }
    private TokenRegistry tokenRegistry;
    private com.hybrid.blockchain.api.EventBus eventBus;
    private PeerNode peerNode;
    private volatile java.util.function.Consumer<Transaction> txBroadcaster;
    private java.util.Map<String, byte[]> genesisManufacturers = new java.util.TreeMap<>();
    private long totalMinted = 0;
    /**
     * [HC-024] Storage side effects of the block being applied (receipts, indexes, telemetry,
     * FL model). Flushed only after the block passes the state-root check; discarded if it fails.
     */
    private final List<Runnable> pendingWrites = new ArrayList<>();
    /**
     * [HC-013] Time used by time-dependent validation rules: the block timestamp while a block is
     * applied or built (consensus-agreed), 0 = "now" at mempool admission. Guarded by {@link #lock}.
     */
    private long validationTimestamp = 0;

    private long validationTime() {
        return validationTimestamp != 0 ? validationTimestamp : System.currentTimeMillis();
    }
    private com.hybrid.blockchain.monitoring.BlockchainMonitor monitor;
    private com.hybrid.blockchain.audit.AuditLogger auditLogger;

    public Blockchain(Storage storage, Mempool mempool, Consensus consensus) throws Exception {
        this.storage = storage != null ? storage : new Storage("data", Config.STORAGE_AES_KEY);
        this.mempool = mempool != null ? mempool : new Mempool();
        this.chain = new ArrayList<>();
        this.utxo = new UTXOSet();
        this.state = new AccountState();
        // FIX 4: Inject storage into AccountState so the lifecycle manager can persist
        // reputation scores across restarts via ReputationEngine.updateScore().
        this.state.setStorage(this.storage);
        this.feeMarket = new FeeMarket();
        this.difficulty = Config.INITIAL_DIFFICULTY;
        this.consensus = consensus;
        this.hardwareManager = new HardwareManager();
        this.transactionRateLimiter = RateLimiter.Presets.transactionLimiter();
        this.tokenRegistry = new TokenRegistry();
        this.tokenRegistry.bind(() -> this.state);   // [HC-175] reads see the committed state
        this.monitor = com.hybrid.blockchain.monitoring.BlockchainMonitor.getInstance();
        // AUDIT-FIX: FIX-8 — wire live state into mempool for nonce-gap Sybil protection
        // [HC-027] a supplier, not a reference: init/rollback/revertTip replace this.state
        this.mempool.setStateSupplier(() -> this.state);
    }

    public void setTokenRegistry(TokenRegistry registry) {
        this.tokenRegistry = registry;
        if (registry != null) registry.bind(() -> this.state);   // [HC-175]
    }
    public TokenRegistry getTokenRegistry() { return tokenRegistry; }
    public FeeMarket getFeeMarket() { return feeMarket; }
    public com.hybrid.blockchain.api.EventBus getEventBus() { return eventBus; }
    public void setEventBus(com.hybrid.blockchain.api.EventBus eventBus) { this.eventBus = eventBus; }
    public void setPeerNode(PeerNode peerNode) { this.peerNode = peerNode; }
    /**
     * [HC-107] Manufacturers the genesis state trusts (id -> compressed public key). Applied only
     * when {@link #init} creates genesis; a chain that already exists keeps the list it has.
     */
    public void setGenesisManufacturers(java.util.Map<String, byte[]> manufacturers) {
        this.genesisManufacturers = new java.util.TreeMap<>(manufacturers);
    }
    /** [HC-104] how {@link #submitTransaction} gossips a client transaction (the node's PeerNode). */
    public void setTransactionBroadcaster(java.util.function.Consumer<Transaction> broadcaster) { this.txBroadcaster = broadcaster; }
    public DeviceLifecycleManager getDeviceLifecycleManager() { return state.getDeviceLifecycleManager(); }
    public void setMonitor(com.hybrid.blockchain.monitoring.BlockchainMonitor monitor) { this.monitor = monitor; }
    public com.hybrid.blockchain.monitoring.BlockchainMonitor getMonitor() { return monitor; }
    public com.hybrid.blockchain.ai.TelemetryAnomalyDetector getAnomalyDetector() { return com.hybrid.blockchain.ai.TelemetryAnomalyDetector.getInstance(); }
    public com.hybrid.blockchain.ai.FederatedLearningManager getFederatedLearningManager() { return com.hybrid.blockchain.ai.FederatedLearningManager.getInstance(); }
    public void setAuditLogger(com.hybrid.blockchain.audit.AuditLogger auditLogger) { this.auditLogger = auditLogger; }
    public com.hybrid.blockchain.audit.AuditLogger getAuditLogger() { return auditLogger; }
    public void setConsensus(Consensus consensus) { this.consensus = consensus; }
    public long getNonce(String address) { return state.getNonce(address); }

    public void init() throws Exception {
        initChain();
        // [HC-154] a node whose configuration disagrees with the genesis of its store refuses to start
        // (a different or partial validator list used to compute another leader schedule and quorum
        // and refuse valid certificates, with no error at start-up or at connection time)
        Object stored = storage.getMeta("genesisParams");
        String expected = consensusParamsDigest();
        if (stored instanceof String && !expected.equals(stored)) {
            throw new IllegalStateException("[HC-154] this node's consensus configuration (validators, network id, "
                    + "trusted manufacturers or activation heights) differs from the genesis of its store: "
                    + "configured " + expected + ", genesis " + stored);
        }
        if (stored == null)
            log.warn("[INIT] store predates HC-154: its genesis does not record the consensus parameters");
        // [HC-127] consensus learns the height this node starts at (its watermarks follow it)
        if (consensus instanceof com.hybrid.blockchain.consensus.PBFTConsensus && !chain.isEmpty())
            ((com.hybrid.blockchain.consensus.PBFTConsensus) consensus).recordCommittedHeight(getLatestBlock().getIndex());
    }

    private void initChain() throws Exception {
        lock.writeLock().lock();
        try {
            Object snapHeightObj = storage.getMeta("lastSnapshotHeight");
            Integer snapHeight = null;
            if (snapHeightObj instanceof Number) snapHeight = ((Number) snapHeightObj).intValue();

            if (snapHeight != null) {
                @SuppressWarnings("unchecked")
                Map<String, Object> snap = storage.get("snapshot:" + snapHeight, Map.class);
                if (snap != null) {
                    log.info("[INIT] Loaded snapshot at height {}", snapHeight);
                    @SuppressWarnings("unchecked")
                    Map<String, Object> rawState = (Map<String, Object>) snap.get("state");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> rawUTXO = (Map<String, Object>) snap.get("utxo");
                    state = AccountState.fromMap(rawState);
                    utxo = UTXOSet.fromMap(rawUTXO);
                    // [HC-023] restore the supply counter on this path too (it was only read on
                    // the tip-hash path, so every restart reset totalMinted to 0)
                    Object snapMinted = rawState == null ? null : rawState.get(SNAP_TOTAL_MINTED);
                    if (snapMinted == null) snapMinted = storage.getMeta("totalMinted");
                    if (snapMinted instanceof Number) totalMinted = ((Number) snapMinted).longValue();
                    Block tip = storage.loadBlockByHeight(snapHeight);
                    if (tip != null) {
                        requireStateMatches(tip, "snapshot");   // [HC-089]
                        chain.add(tip);
                        Object diffObj = storage.getMeta("difficulty");
                        if (diffObj instanceof Number)
                            difficulty = ((Number) diffObj).intValue();
                        return;
                    } else {
                        log.info("[INIT] Snapshot block at height {} was pruned; falling back to tip-hash", snapHeight);
                    }
                }
            }
            String tipHash = storage.loadTipHash();
            if (tipHash != null) {
                Block tip = storage.loadBlockByHash(tipHash);
                if (tip == null) throw new IOException("Failed to load tip block");
                chain.add(tip);
                Map<String, Object> rawUTXO = storage.loadUTXO();
                utxo = UTXOSet.fromMap(rawUTXO != null ? rawUTXO : new HashMap<>());
                state = storage.loadState();
                if (state == null) state = new AccountState();
                requireStateMatches(tip, "tip");   // [HC-089]
                Object diffObj = storage.getMeta("difficulty");
                if (diffObj instanceof Number) difficulty = ((Number) diffObj).intValue();

                Object mintedObj = storage.getMeta("totalMinted");
                if (mintedObj instanceof Number) totalMinted = ((Number) mintedObj).longValue();

                log.info("[INIT] Resumed from height {} (totalMinted: {})", tip.getIndex(), totalMinted);
                return;
            }

            // Fast Sync: Check for latest checkpoint if no tip is found
            com.hybrid.blockchain.Checkpoint latestCp = storage.loadLatestCheckpoint();
            if (latestCp != null) {
                log.info("[INIT] Fast sync from checkpoint at height {}", latestCp.getBlockHeight());

                int n = consensus.getValidators().size();
                int f = (n - 1) / 3;
                int requiredSignatures = com.hybrid.blockchain.consensus.PBFTConsensus.quorumSize(n);   // [HC-002]

                int validSignatureCount = 0;
                String cpHashHex = latestCp.computeCheckpointHash();
                byte[] messageBytes = Crypto.hexToBytes(cpHashHex);

                for (Map.Entry<String, String> entry : latestCp.getValidatorSignatures().entrySet()) {
                    String valId = entry.getKey();
                    String hexSig = entry.getValue();

                    Validator validator = null;
                    for (Validator v : consensus.getValidators()) {
                        if (v.getId().equals(valId)) {
                            validator = v;
                            break;
                        }
                    }
                    if (validator != null) {
                        try {
                            byte[] sigBytes = Crypto.hexToBytes(hexSig);
                            byte[] pubKey = validator.getPublicKey();
                            if (Crypto.verify(messageBytes, sigBytes, pubKey)) {
                                validSignatureCount++;
                            }
                        } catch (Exception e) {
                            log.warn("[INIT] Failed to verify signature for validator {}", valId, e);
                        }
                    }
                }

                if (validSignatureCount >= requiredSignatures) {
                    Block cpBlock = storage.loadBlockByHash(latestCp.getBlockHash());
                    // [HC-070] the stored block must be the one the checkpoint names
                    if (cpBlock != null && (cpBlock.getIndex() != latestCp.getBlockHeight()
                            || !latestCp.getBlockHash().equals(cpBlock.calculateHash())
                            || !latestCp.getStateRoot().equals(cpBlock.getStateRoot()))) {
                        log.warn("[INIT] Checkpoint block does not match the checkpoint; ignoring it");
                        cpBlock = null;
                    }
                    if (cpBlock != null) {
                        // Load snapshot instead of tip state if tip state is missing or outdated
                        // [HC-032] Build the candidate state in LOCALS and commit only if it matches
                        // the checkpoint. Before, state/utxo were replaced and cpBlock appended first,
                        // so a mismatch fell through to genesis with an unverified state and a chain
                        // of [cpBlock, genesis].
                        Map<String, Object> snap = storage.get("snapshot:" + latestCp.getBlockHeight(), Map.class);
                        AccountState candidateState;
                        UTXOSet candidateUtxo;
                        // [HC-147] the chain counters (supply -> next reward, base fee -> fee floor)
                        // come from the same source as the state; totalMinted used to stay 0 here
                        Object cpMinted;
                        Object cpBaseFee;
                        if (snap != null) {
                            Map<String, Object> rawSnap = (Map<String, Object>) snap.get("state");
                            candidateState = AccountState.fromMap(rawSnap);
                            candidateUtxo = UTXOSet.fromMap((Map<String, Object>) snap.get("utxo"));
                            cpMinted = rawSnap == null ? null : rawSnap.get(SNAP_TOTAL_MINTED);
                            cpBaseFee = rawSnap == null ? null : rawSnap.get(SNAP_BASE_FEE);
                        } else {
                            candidateState = storage.loadState();
                            candidateUtxo = UTXOSet.fromMap(storage.loadUTXO());
                            cpMinted = storage.getMeta("totalMinted");
                            cpBaseFee = storage.getMeta("baseFee");
                        }
                        if (candidateState == null) candidateState = new AccountState();
                        boolean countersOk = cpMinted instanceof Number && cpBaseFee instanceof Number;
                        if (!countersOk)
                            log.warn("[INIT] Checkpoint {} has no chain counters (totalMinted/baseFee); not starting from it",
                                    latestCp.getBlockHeight());

                        // [HC-070] the UTXO set is part of the checkpoint too; it used to be loaded unchecked
                        boolean utxoOk = candidateUtxo != null && latestCp.getUtxoRoot() != null
                                && latestCp.getUtxoRoot().equals(Crypto.bytesToHex(candidateUtxo.canonicalHash()));
                        if (countersOk && utxoOk && stateRoot(candidateState, candidateUtxo).equals(latestCp.getStateRoot())) {
                            state = candidateState;
                            utxo = candidateUtxo;
                            totalMinted = ((Number) cpMinted).longValue();
                            storage.putMeta("totalMinted", totalMinted);
                            feeMarket.saveBaseFee(storage, ((Number) cpBaseFee).longValue());
                            chain.add(cpBlock);
                            log.info("[INIT] Fast sync successful at height {}", latestCp.getBlockHeight());
                            return;
                        } else {
                            log.warn("[INIT] Checkpoint state root mismatch! Falling back to genesis (state untouched).");
                        }
                    }
                } else {
                    log.warn("[INIT] Checkpoint has insufficient valid signatures: got {}, expected {}", validSignatureCount, requiredSignatures);
                }
            }

            log.info("[INIT] Creating genesis block");
            for (java.util.Map.Entry<String, byte[]> mf : genesisManufacturers.entrySet()) {   // [HC-107]
                state.getLifecycleManager().registerManufacturer(mf.getKey(), mf.getValue());
            }
            // [HC-020] deterministic genesis: fixed timestamp and protocol-constant difficulty, so
            // every node started from empty storage computes the same genesis hash
            // [HC-154] the genesis block commits to the consensus parameters (its parent hash is their
            // digest), so a node configured with another validator set, network id, trusted
            // manufacturers or activation heights has another genesis and cannot join silently
            String params = consensusParamsDigest();
            Block genesis = new Block(0, Config.GENESIS_TIMESTAMP, new ArrayList<>(), params, Config.INITIAL_DIFFICULTY, state.calculateStateRoot());
            genesis.setHash(genesis.calculateHash());
            chain.add(genesis);
            storage.saveBlock(genesis.getHash(), genesis);
            storage.putMeta("genesisParams", params);
            storage.putMeta("genesisHash", genesis.getHash());
            storage.saveUTXO(utxo.toJSON());
            storage.saveState(state);
            storage.putMeta("difficulty", difficulty);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * [HC-089] The state loaded at start-up must be the state the tip block committed to. A store
     * left inconsistent (by a crash under the old non-atomic writes, a damaged disk or a manual
     * edit) is refused instead of running on silently wrong state: resync from empty storage.
     */
    private void requireStateMatches(Block tip, String source) {
        String root = stateRoot(state, utxo);
        if (tip.getStateRoot() != null && !tip.getStateRoot().equals(root)) {
            throw new IllegalStateException("[HC-089] stored state (" + source + ") does not match block "
                    + tip.getIndex() + ": state root " + root + " != " + tip.getStateRoot()
                    + ". The store is inconsistent; start this node from empty storage to resync.");
        }
    }

    public Block getLatestBlock() {
        lock.readLock().lock();
        try {
            if (chain.isEmpty())
                throw new IllegalStateException("Chain is empty");
            return chain.get(chain.size() - 1);
        } finally {
            lock.readLock().unlock();
        }
    }

    public long getTotalMinted() { return totalMinted; }

    public boolean isPaused() { return paused; }
    public void setPaused(boolean paused) { this.paused = paused; }
    private volatile boolean skipRateLimit = false;   // [HC-034]
    public void setSkipRateLimit(boolean skipRateLimit) { this.skipRateLimit = skipRateLimit; }
    public UTXOSet getUtxoSet() { return this.utxo; }


    // Validate a transaction according to type
    /**
     * The nonce a NEW transaction of {@code address} must carry: one past its committed nonce and
     * past its pending transactions in the mempool.
     */
    public long nextNonce(String address) {
        long next = state.getNonce(address) + 1;
        if (mempool != null) {
            for (Transaction ptx : mempool.pendingFrom(address)) {   // [HC-162] per-sender index
                next = Math.max(next, ptx.getNonce() + 1);
            }
        }
        return next;
    }

    private final Object ownTxLock = new Object();

    /**
     * [HC-120] Submits a transaction this NODE signs itself (gateway-relayed readings, equivocation
     * evidence): allocates the sender's next nonce, builds and submits it as one step. Each ingress
     * adapter used to serialize only its own submissions, so MQTT and CoAP relaying at the same
     * moment took the same nonce and one reading was refused (lost silently on MQTT; found by the
     * IoT lab run of 2026-10-25).
     *
     * @param build builds and signs the transaction for the given nonce
     */
    public Transaction submitOwnTransaction(String sender, java.util.function.LongFunction<Transaction> build) throws Exception {
        synchronized (ownTxLock) {
            Transaction tx = build.apply(nextNonce(sender));
            submitTransaction(tx);
            return tx;
        }
    }

    /**
     * [HC-110] Mempool admission: the nonce must follow the sender's committed nonce AND its pending
     * transactions. Only ACCOUNT did this; every other type (TELEMETRY, IOT_MANAGEMENT, CONTRACT,
     * tokens, ...) demanded committed + 1, so a sender got one transaction per block (a gateway: one
     * reading per 60 s) and a second one was either refused or admitted with a duplicate nonce and
     * never included. Admission only: block validity checks nonces separately (validateBlock).
     */
    private long expectedAdmissionNonce(Transaction tx) {
        long committed = state.getNonce(tx.getFrom());
        java.util.Set<Long> taken = new java.util.HashSet<>();
        long expected = committed + 1;
        if (mempool != null) {
            for (Transaction ptx : mempool.pendingFrom(tx.getFrom())) {   // [HC-162] per-sender index
                // [HC-025] a pending tx must not count itself; [HC-161] nor a nonce already committed
                if (!ptx.getId().equals(tx.getId()) && ptx.getNonce() > committed) {
                    taken.add(ptx.getNonce());
                    expected = Math.max(expected, ptx.getNonce() + 1);
                }
            }
        }
        // [HC-121] gossip gives no order: a nonce ahead of a gap is admitted (it waits in the mempool;
        // blocks take each sender's contiguous prefix only). Bounded by MAX_NONCE_GAP; a nonce already
        // committed or taken by another pending tx is still refused (the caller compares with this value).
        long n = tx.getNonce();
        if (n > committed && n <= committed + Config.MAX_NONCE_GAP && !taken.contains(n)) return n;
        return expected;
    }

    public void validateTransaction(Transaction tx) throws Exception { validateTransaction(tx, false); }
    public void validateTransaction(Transaction tx, boolean skipNonce) throws Exception {
        if (tx.getType() == Transaction.Type.MINT && tx.getFrom() != null)
            throw new Exception("MINT must be system-initiated");
        // [HC-141] these five types used to accept a missing sender (an ACCOUNT one credited any
        // amount from nothing); every other type already refuses it with its own message
        if (tx.getFrom() == null && getHeight() + 1 >= Config.SENDERLESS_MINT_ONLY_ACTIVATION_HEIGHT
                && (tx.getType() == Transaction.Type.ACCOUNT || tx.getType() == Transaction.Type.CONTRACT
                    || tx.getType() == Transaction.Type.IOT_MANAGEMENT || tx.getType() == Transaction.Type.FEDERATED_UPDATE
                    || tx.getType() == Transaction.Type.FEDERATED_COMMIT))
            throw new Exception("[HC-141] Only a MINT may have no sender: " + tx.getType());
        if (Crypto.isHybridAddress(tx.getFrom()) && getHeight() + 1 < Config.HYBRID_ADDRESS_ACTIVATION_HEIGHT)
            throw new Exception("Hybrid (hq) addresses are not active before height " + Config.HYBRID_ADDRESS_ACTIVATION_HEIGHT);
        if (tx.getFrom() != null && !tx.verify())
            throw new Exception("Invalid signature");
        if (tx.getNetworkId() != Config.NETWORK_ID)
            throw new Exception("Wrong networkId");

        // Ensure destination is present unless it's a contract creation, burn, telemetry, IoT management, or federated
        if (tx.getTo() == null &&
            tx.getType() != Transaction.Type.CONTRACT &&
            tx.getType() != Transaction.Type.BURN &&
            tx.getType() != Transaction.Type.TOKEN_BURN &&
            tx.getType() != Transaction.Type.TOKEN_REGISTER &&
            tx.getType() != Transaction.Type.TELEMETRY &&
            tx.getType() != Transaction.Type.FEDERATED_UPDATE &&
            tx.getType() != Transaction.Type.FEDERATED_COMMIT &&
            tx.getType() != Transaction.Type.IOT_MANAGEMENT &&
            tx.getType() != Transaction.Type.UTXO &&
            tx.getType() != Transaction.Type.UTXO_DEPOSIT &&
            tx.getType() != Transaction.Type.PRIVATE_TRANSFER &&
            tx.getType() != Transaction.Type.TELEMETRY_BATCH &&
            tx.getType() != Transaction.Type.EQUIVOCATION_EVIDENCE &&
            tx.getType() != Transaction.Type.MINT) {
            throw new Exception("Missing destination");
        }

        if (tx.getAmount() < 0 || tx.getFee() < 0)
            throw new Exception("Negative amount or fee");
        if (tx.getValidUntilBlock() > 0 && getHeight() > tx.getValidUntilBlock())
            throw new Exception("Transaction expired");

        switch (tx.getType()) {
            case UTXO: {
                // [HC-018] A UTXO spend must be signed, every input must belong to the signer and
                // appear once, and every output must be positive. Before, an unsigned tx with no
                // inputs and outputs [-X, +X] passed "0 >= 0" and created X from nothing.
                if (tx.getFrom() == null || !tx.verify())
                    throw new Exception("UTXO transaction must be signed by the owner of its inputs");
                // [HC-176] from the activation height a spend may withdraw (to + amount) into an
                // account, so it may have no outputs, and it must spend its inputs exactly
                boolean utxoLedger = utxoLedgerActive();
                long withdrawal = utxoLedger ? tx.getAmount() : 0;
                if (withdrawal > 0 && (tx.getTo() == null || tx.getTo().isBlank()))
                    throw new Exception("UTXO withdrawal needs a destination account");
                if (tx.getInputs() == null || tx.getInputs().isEmpty()
                        || ((tx.getOutputs() == null || tx.getOutputs().isEmpty()) && withdrawal <= 0))
                    throw new Exception("UTXO transaction missing inputs/outputs");
                java.util.Set<String> seenInputs = new java.util.HashSet<>();
                long totalInput = 0;
                for (UTXOInput inp : tx.getInputs()) {
                    String key = inp.getTxid() + ":" + inp.getIndex();
                    if (!seenInputs.add(key))
                        throw new Exception("Duplicate UTXO input " + key);
                    if (!utxo.isUnspent(inp.getTxid(), inp.getIndex()))
                        throw new Exception("UTXO input not available");
                    if (!tx.getFrom().equals(utxo.getOwner(inp.getTxid(), inp.getIndex())))
                        throw new Exception("UTXO input " + key + " is not owned by the signer");
                    totalInput = Math.addExact(totalInput, utxo.getAmount(inp.getTxid(), inp.getIndex()));
                }
                long totalOutput = withdrawal;
                if (tx.getOutputs() != null) for (UTXOOutput out : tx.getOutputs()) {
                    if (out.getAmount() <= 0 || out.getAddress() == null || out.getAddress().isBlank())
                        throw new Exception("UTXO outputs must be positive and addressed");
                    totalOutput = Math.addExact(totalOutput, out.getAmount());
                }
                if (totalInput < Math.addExact(totalOutput, tx.getFee()))
                    throw new Exception("Insufficient UTXO input sum");
                // [HC-176] an input surplus beyond outputs + fee used to vanish (supply shrank)
                if (utxoLedger && totalInput != Math.addExact(totalOutput, tx.getFee()))
                    throw new Exception("UTXO inputs " + totalInput + " must equal outputs + withdrawal + fee " + Math.addExact(totalOutput, tx.getFee()));
                break;
            }

            case UTXO_DEPOSIT: {
                // [HC-176] the way into the UTXO ledger: native balance -> outputs, nonce and fee as
                // for an account transfer
                if (!utxoLedgerActive()) throw new Exception("UTXO_DEPOSIT is not active yet");
                if (tx.getFrom() == null) throw new Exception("UTXO_DEPOSIT needs a sender");
                if (tx.getInputs() != null && !tx.getInputs().isEmpty()) throw new Exception("UTXO_DEPOSIT has no inputs");
                if (tx.getOutputs() == null || tx.getOutputs().isEmpty()) throw new Exception("UTXO_DEPOSIT has no outputs");
                long outSum = 0;
                for (UTXOOutput out : tx.getOutputs()) {
                    if (out.getAmount() <= 0 || out.getAddress() == null || out.getAddress().isBlank())
                        throw new Exception("UTXO outputs must be positive and addressed");
                    outSum = Math.addExact(outSum, out.getAmount());
                }
                if (outSum != tx.getAmount())
                    throw new Exception("UTXO_DEPOSIT amount " + tx.getAmount() + " must equal its outputs " + outSum);
                if (state.getBalance(tx.getFrom()) < Math.addExact(tx.getAmount(), tx.getFee()))
                    throw new Exception("Insufficient funds");
                if (!skipNonce) {
                    long expectedNonce = expectedAdmissionNonce(tx);
                    if (tx.getNonce() != expectedNonce) throw new IllegalArgumentException("Invalid nonce: expected " + expectedNonce + " got " + tx.getNonce());
                }
                break;
            }

            case ACCOUNT:
                if (tx.getFrom() == null)
                    break; // coinbase reward tx
                long balance = state.getBalance(tx.getFrom());
                long accountTotal;
                try {
                    accountTotal = Math.addExact(tx.getAmount(), tx.getFee());
                } catch (ArithmeticException e) {
                    throw new Exception("Invalid amount overflow", e);
                }

                if (balance < accountTotal)
                    throw new Exception("Insufficient funds");

                if (!skipNonce) {
                    long currentNonce = state.getNonce(tx.getFrom());
                    // [PHASE-0] FIX-8: Mempool Sybil gap check
                    if (tx.getNonce() > currentNonce + Config.MAX_NONCE_GAP) {
                        throw new IllegalArgumentException("Nonce too far in future: gap exceeds " + Config.MAX_NONCE_GAP);
                    }

                    long expectedNonce = expectedAdmissionNonce(tx);
                    if (tx.getNonce() != expectedNonce) throw new IllegalArgumentException("Invalid nonce: expected " + expectedNonce + " got " + tx.getNonce());
                }
                long baseFeeAcc = feeMarket.getCurrentBaseFee(storage);
                if (tx.getFee() < baseFeeAcc)
                    throw new Exception("Fee " + tx.getFee() + " below baseFee " + baseFeeAcc);
                break;

                case CONTRACT:
                    if (!Config.ENABLE_SMART_CONTRACTS)
                        throw new Exception("Contracts disabled");

                    // [HC-098] deterministic WASM only; NOT subject to the (test-only) audit bypass
                    if (tx.getTo() == null && tx.getData() != null && isWasm(tx.getData())
                            && state.getBlockHeight() >= Config.WASM_FLOAT_BAN_ACTIVATION_HEIGHT) {
                        java.util.List<String> nonDet = WasmDeterminism.nonDeterministicFeatures(tx.getData());
                        if (!nonDet.isEmpty()) {
                            throw new Exception("[HC-098] WASM contract uses non-deterministic features (float/SIMD): "
                                    + String.join(", ", nonDet.subList(0, Math.min(5, nonDet.size()))));
                        }
                    }

                    // [HC-171, HC-172] precise deployment rules per code format; the heuristic audit
                    // only advises (it refused every WASM module and every honest loop, and a
                    // computed jump target bypassed it)
                    if (tx.getTo() == null && getHeight() + 1 >= Config.CONTRACT_RULES_V2_ACTIVATION_HEIGHT) {
                        java.util.List<String> bad = ContractCodeRules.violations(tx.getData());
                        if (!bad.isEmpty())
                            throw new Exception("Contract code rejected: " + String.join("; ", bad.subList(0, Math.min(5, bad.size()))));
                        if (!ContractCodeRules.isWasm(tx.getData())) {
                            com.hybrid.blockchain.ai.SmartContractAuditor.AuditResult advice =
                                    com.hybrid.blockchain.ai.SmartContractAuditor.audit(tx.getData());
                            if (!advice.getFindings().isEmpty())
                                log.info("[CONTRACT] advisory audit findings (not a validity rule): {}", advice.getFindings());
                        }
                    }
                    // [SECURITY] Audit check for contract creation (rule before the activation height)
                    else if (tx.getTo() == null && tx.getData() != null && tx.getData().length > 0) {
                        if (!Config.BYPASS_CONTRACT_AUDIT) {
                            com.hybrid.blockchain.ai.SmartContractAuditor.AuditResult audit =
                                com.hybrid.blockchain.ai.SmartContractAuditor.audit(tx.getData());
                            if (audit.isRejected()) {
                                throw new Exception("Contract rejected by AI Audit: " + String.join(", ", audit.getFindings()));
                            }
                        }
                    }

                    // [HC-142] a call must target deployed code; the data is never code at an ordinary account
                    if (tx.getTo() != null && getHeight() + 1 >= Config.CONTRACT_CALL_RULES_ACTIVATION_HEIGHT) {
                        AccountState.Account target = state.getAccount(tx.getTo());
                        if (target == null || target.getCode() == null || target.getCode().length == 0)
                            throw new Exception("[HC-142] CONTRACT call to an address without code: " + tx.getTo());
                    }

                    if (tx.getFrom() != null) {
                    long contractBalance = state.getBalance(tx.getFrom());
                    if (!skipNonce) {
                        long expectedContractNonce = expectedAdmissionNonce(tx);   // [HC-110]
                        if (tx.getNonce() != expectedContractNonce) throw new IllegalArgumentException("Invalid nonce: expected " + expectedContractNonce + " got " + tx.getNonce());
                    }
                    long contractTotal;
                    try {
                        contractTotal = Math.addExact(tx.getAmount(), tx.getFee());
                    } catch (ArithmeticException e) {
                        throw new Exception("Invalid amount overflow", e);
                    }
                    if (contractBalance < contractTotal)
                        throw new Exception("Insufficient funds for contract tx: balance=" + contractBalance + ", amount=" + tx.getAmount() + ", fee=" + tx.getFee());
                }
                break;
            case IOT_MANAGEMENT:
            case FEDERATED_UPDATE:
            case FEDERATED_COMMIT:
                if (tx.getFrom() != null) {
                    long iotBalance = state.getBalance(tx.getFrom());
                    if (!skipNonce) {
                        long expectedIotNonce = expectedAdmissionNonce(tx);   // [HC-110]
                        if (tx.getNonce() != expectedIotNonce) throw new IllegalArgumentException("Invalid nonce: expected " + expectedIotNonce + " got " + tx.getNonce());
                    }
                    if (iotBalance < tx.getFee())
                        throw new Exception("Insufficient funds for iot tx fee");
                }
                // [HC-168] admission only (blocks keep their rule: an unknown action is a no-op):
                // an unknown or misspelt action used to be accepted, do nothing and still cost the fee
                if (!skipNonce && tx.getType() == Transaction.Type.IOT_MANAGEMENT) {
                    Object action = tx.getData() == null ? null : MAPPER.readValue(tx.getData(), Map.class).get("action");
                    if (!(action instanceof String) || !IOT_ACTIONS.contains(action))
                        throw new Exception("Unknown IoT action " + action + "; expected one of " + IOT_ACTIONS);
                }
                break;
            case MINT:
                if (tx.getFrom() != null)
                    throw new Exception("MINT must be system-initiated (from address must be null)");
                // Enforce scheduled reward amount against tokenomics (exact amount required)
                {
                    long expectedReward = Tokenomics.getCurrentReward(getHeight() + 1, Tokenomics.getTotalMinted(this));
                    if (expectedReward == 0)
                        throw new Exception("MINT rejected: supply cap reached");
                    if (tx.getAmount() != expectedReward)
                        throw new Exception("MINT amount " + tx.getAmount() + " does not match scheduled reward " + expectedReward);
                }
                break;
            case BURN:
                if (tx.getFrom() == null)
                    throw new Exception("BURN must have a from address");
                long burnBalance = state.getBalance(tx.getFrom());
                    if (!skipNonce) {
                        long expectedBurnNonce = expectedAdmissionNonce(tx);   // [HC-110]
                        if (tx.getNonce() != expectedBurnNonce) throw new IllegalArgumentException("Invalid nonce: expected " + expectedBurnNonce + " got " + tx.getNonce());
                    }
                long burnTotal;
                try {
                    burnTotal = Math.addExact(tx.getAmount(), tx.getFee());
                } catch (ArithmeticException e) {
                    throw new Exception("Invalid amount overflow", e);
                }
                long baseFeeBurn = feeMarket.getCurrentBaseFee(storage);
                if (tx.getFee() < baseFeeBurn)
                    throw new Exception("Fee " + tx.getFee() + " below baseFee " + baseFeeBurn);
                if (burnBalance < burnTotal)
                    throw new Exception("Insufficient funds for burn");
                break;

            case PRIVATE_TRANSFER:
                // [O-6] disabled: the type accepted a proof and a fee but moved no value, so users
                // could believe a payment happened. Rejected until a real shielded design exists.
                if (Config.PRIVATE_TRANSFER_DISABLED)
                    throw new Exception("PRIVATE_TRANSFER is disabled: it does not transfer any value (O-6)");
                // [PHASE-0] FIX-6: ZKP Private Transfer validation
                if (tx.getFrom() == null) throw new Exception("PRIVATE_TRANSFER must have a from address");
                try {
                    com.hybrid.blockchain.privacy.ZKProofSystem.OwnershipProof proof =
                        MAPPER.readValue(tx.getData(), com.hybrid.blockchain.privacy.ZKProofSystem.OwnershipProof.class);
                    if (!com.hybrid.blockchain.privacy.ZKProofSystem.verifyOwnership(state.getCommitment(tx.getFrom()), proof)) {
                        throw new Exception("ZKP Ownership validation failed");
                    }
                    // [HC-072] the proof must be for THIS (sender, nonce) and its nullifier must be
                    // derived from it - a free-form nullifier made the double-spend check meaningless
                    if (!java.util.Arrays.equals(proof.getChallenge(),
                            com.hybrid.blockchain.privacy.ZKProofSystem.privateTransferChallenge(tx.getFrom(), tx.getNonce()))
                            || proof.getProof() == null
                            || !com.hybrid.blockchain.privacy.ZKProofSystem.proofNullifier(proof.getProof()).equals(proof.getNullifier())) {
                        throw new Exception("ZKP proof not bound to this transaction");
                    }
                    if (state.isNullifierSpent(proof.getNullifier())) {
                        throw new Exception("ZKP Nullifier already spent");
                    }
                } catch (Exception e) {
                    throw new Exception("Private transfer validation failed: " + e.getMessage());
                }

                if (!skipNonce) {
                    long expectedPriNonce = expectedAdmissionNonce(tx);   // [HC-110]
                    if (tx.getNonce() != expectedPriNonce) throw new IllegalArgumentException("Invalid nonce: expected " + expectedPriNonce + " got " + tx.getNonce());
                }
                if (state.getBalance(tx.getFrom()) < tx.getFee())
                    throw new Exception("Insufficient funds for private transfer fee");
                break;

            case TELEMETRY_BATCH:
                // PAPER-IMPL: P1-B — Maftei et al. Sensors 2025, DOI:10.3390/s25092886
                // Gateway-aggregated batch of N device telemetry readings in one tx
                if (tx.getFrom() == null) throw new Exception("TELEMETRY_BATCH must have a gateway from address");
                if (tx.getData() == null || tx.getData().length == 0)
                    throw new Exception("TELEMETRY_BATCH data is empty");
                if (state.getBalance(tx.getFrom()) < tx.getFee())
                    throw new Exception("Insufficient fee for TELEMETRY_BATCH");
                break;

            case TOKEN_TRANSFER:
                if (tx.getFrom() == null)
                    throw new Exception("TOKEN_TRANSFER must have a from address");
                if (tx.getTo() == null)
                    throw new Exception("TOKEN_TRANSFER must have a to address");
                if (tx.getData() == null || tx.getData().length == 0)
                    throw new Exception("TOKEN_TRANSFER missing tokenId in data");
                {
                    String tokenId = new String(tx.getData(), java.nio.charset.StandardCharsets.UTF_8).trim();
                    if (tokenRegistry == null || !tokenRegistry.tokenExists(state, tokenId))   // [HC-175] committed state
                        throw new Exception("Insufficient " + tokenId + " balance");
                    long tokenBal = state.getTokenBalance(tx.getFrom(), tokenId);
                    if (tokenBal < tx.getAmount())
                        throw new Exception("Insufficient " + tokenId + " balance");
                    // Native fee check
                    long baseFee = feeMarket.getCurrentBaseFee(storage);
                    if (tx.getFee() < baseFee)
                        throw new Exception("Fee " + tx.getFee() + " below baseFee " + baseFee);
                    long nativeBal = state.getBalance(tx.getFrom());
                    if (nativeBal < tx.getFee())
                        throw new Exception("Insufficient native balance for fee");
                    if (!skipNonce) {
                        long ttExpected = expectedAdmissionNonce(tx);   // [HC-110]
                        if (tx.getNonce() != ttExpected) throw new IllegalArgumentException("Invalid nonce: expected " + ttExpected + " got " + tx.getNonce());
                    }
                }
                break;

            case TELEMETRY:
                if (tx.getFrom() == null)
                    throw new Exception("TELEMETRY must have a from address (device)");
                if (tx.getData() == null || tx.getData().length == 0)
                    throw new Exception("TELEMETRY tx has no data payload");
                {
                    com.hybrid.blockchain.lifecycle.DeviceLifecycleManager lcm = state.getLifecycleManager();
                    com.hybrid.blockchain.identity.SSIManager ssi = state.getSSIManager();
                    String deviceId = tx.getTo();
                    boolean isOperational = false;

                     boolean hasRecord = false;
                     try {
                         if (deviceId != null) {
                             lcm.getDeviceRecord(deviceId);
                             hasRecord = true;
                         }
                     } catch (Exception e) {}

                     if (hasRecord) {
                         isOperational = lcm.isDeviceOperational(deviceId);
                        if (isOperational) {
                            com.hybrid.blockchain.lifecycle.DeviceLifecycleManager.DeviceRecord record = lcm.getDeviceRecord(deviceId);
                             String did = record.getDid();
                            boolean authorized = false;

                            // Check if sender is owner
                            if (record.getOwner() != null && record.getOwner().equals(tx.getFrom())) {
                                authorized = true;
                            } else {
                                // [HC-111] a device-signed envelope is checked by the relay rule below,
                                // whatever the device's PUF setting
                                final boolean relayedEnvelope = state.getBlockHeight() >= Config.PUF_RELAY_ACTIVATION_HEIGHT
                                        && com.hybrid.blockchain.lifecycle.DeviceReading.parse(tx.getData()) != null;
                                // Check if sender is the device itself (from its DID public key)
                                try {
                                    com.hybrid.blockchain.identity.DecentralizedIdentifier didDoc = ssi.resolveDID(did);
                                    if (didDoc != null && !didDoc.getVerificationMethods().isEmpty()) {
                                        String pkHex = didDoc.getVerificationMethods().get(0).getPublicKeyHex();
                                        byte[] pkBytes = com.hybrid.blockchain.HexUtils.decode(pkHex);

                                        // [PHASE-1] P1-C: PUF-ZKP verification
                                        if (record.getPufNullifier() != null && !relayedEnvelope) {
                                            com.hybrid.blockchain.privacy.ZKProofSystem.OwnershipProof proof =
                                                MAPPER.readValue(tx.getData(), com.hybrid.blockchain.privacy.ZKProofSystem.OwnershipProof.class);

                                            if (!com.hybrid.blockchain.privacy.ZKProofSystem.verifyOwnership(pkBytes, proof)) {
                                                throw new Exception("PUF-ZKP ownership verification failed");
                                            }
                                            // [HC-071] proof must be bound to this tx and this payload
                                            if (proof.getPayload() == null || !java.util.Arrays.equals(proof.getChallenge(),
                                                    com.hybrid.blockchain.privacy.ZKProofSystem.telemetryChallenge(
                                                            deviceId, tx.getFrom(), tx.getNonce(), proof.getPayload()))) {
                                                throw new Exception("PUF-ZKP proof not bound to this transaction/payload");
                                            }
                                            if (!record.getPufNullifier().equals(proof.getNullifier())) {
                                                throw new Exception("PUF-ZKP nullifier mismatch");
                                            }
                                            // If we reached here, ZKP is valid
                                            authorized = true;
                                        } else {
                                            // the device itself is the sender (non-PUF, or a relayed envelope, checked below)
                                            String deviceAddr = com.hybrid.blockchain.Crypto.deriveAddress(pkBytes);
                                            if (deviceAddr.equals(tx.getFrom())) {
                                                authorized = true;
                                            }
                                        }
                                    }
                                } catch (Exception e) {
                                    if (record.getPufNullifier() != null && !relayedEnvelope) {
                                        // Rethrow specific ZKP failures for PUF devices
                                        throw new Exception("TELEMETRY rejected: " + e.getMessage());
                                    }
                                    // Fallback for missing/corrupt DID docs on non-PUF devices
                                }
                            }

                            // [HC-013] A gateway may relay a reading the DEVICE itself signed with
                            // its registered key (end-to-end authenticity; the relaying sender only
                            // pays the fee). The timestamp window bounds replay of old readings.
                            if (!authorized) {
                                com.hybrid.blockchain.lifecycle.DeviceReading reading =
                                        com.hybrid.blockchain.lifecycle.DeviceReading.parse(tx.getData());
                                if (reading != null && reading.verify(state, deviceId, validationTime())) {
                                    authorized = true;
                                }
                            }

                            if (!authorized) {
                                throw new Exception("TELEMETRY rejected: sender " + tx.getFrom() + " not authorized for device " + deviceId);
                            }
                        }
                    } else {
                        // Fallback: Check if the address is an owner or device ID directly (legacy/simplified)
                        isOperational = lcm.isDeviceOperational(tx.getFrom());
                        if (!isOperational) {
                            List<com.hybrid.blockchain.lifecycle.DeviceLifecycleManager.DeviceRecord> owned = lcm.getDevicesOwnedBy(tx.getFrom());
                            isOperational = owned.stream().anyMatch(d -> d.getStatus() == com.hybrid.blockchain.lifecycle.DeviceLifecycleManager.DeviceStatus.ACTIVE);
                        }
                    }

                    if (!isOperational)
                        throw new Exception("TELEMETRY rejected: device/owner not in ACTIVE state");
                    long baseFee = feeMarket.getCurrentBaseFee(storage);
                    if (tx.getFee() < baseFee)
                        throw new Exception("Fee " + tx.getFee() + " below baseFee " + baseFee);
                    long telemBal = state.getBalance(tx.getFrom());
                    if (telemBal < tx.getFee())
                        throw new Exception("Insufficient funds for telemetry fee: balance=" + telemBal + ", fee=" + tx.getFee());
                    if (!skipNonce) {
                        long telemExpectedNonce = expectedAdmissionNonce(tx);   // [HC-110]
                        if (tx.getNonce() != telemExpectedNonce) throw new IllegalArgumentException("Invalid nonce: expected " + telemExpectedNonce + " got " + tx.getNonce());
                    }
                }
                break;

            case TOKEN_REGISTER:
                if (tx.getFrom() == null)
                    throw new Exception("TOKEN_REGISTER must have a from address (owner)");
                if (tx.getData() == null || tx.getData().length == 0)
                    throw new Exception("TOKEN_REGISTER missing token metadata in data");
                {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> metadata = new ObjectMapper().readValue(tx.getData(), Map.class);
                    String tokenId = (String) metadata.get("tokenId");
                    if (tokenId == null || tokenId.trim().isEmpty())
                        throw new Exception("TOKEN_REGISTER missing tokenId");
                    if (!skipNonce) {
                        long trExpected = expectedAdmissionNonce(tx);   // [HC-110]
                        if (tx.getNonce() != trExpected) throw new IllegalArgumentException("Invalid nonce: expected " + trExpected + " got " + tx.getNonce());
                    }
                }
                break;

            case TOKEN_MINT:
                if (tx.getFrom() == null)
                    throw new Exception("TOKEN_MINT must have a from address (owner)");
                if (tx.getTo() == null)
                    throw new Exception("TOKEN_MINT must have a to address (recipient)");
                if (tx.getData() == null || tx.getData().length == 0)
                    throw new Exception("TOKEN_MINT missing tokenId in data");
                {
                    String tokenId = new String(tx.getData(), java.nio.charset.StandardCharsets.UTF_8).trim();
                    if (tokenRegistry == null) throw new Exception("TokenRegistry not configured");
                    TokenRegistry.TokenInfo info = tokenRegistry.getTokenInfo(state, tokenId);   // [HC-175]
                    if (info == null) throw new Exception("Unknown token: " + tokenId);
                    if (!info.owner.equals(tx.getFrom()))
                        throw new Exception("Only token owner can mint: " + info.owner);
                    if (info.maxSupply > 0 && info.totalMinted + tx.getAmount() > info.maxSupply)
                        throw new Exception("Minting would exceed max supply for " + tokenId);
                    if (!skipNonce) {
                        long tmExpected = expectedAdmissionNonce(tx);   // [HC-110]
                        if (tx.getNonce() != tmExpected) throw new IllegalArgumentException("Invalid nonce: expected " + tmExpected + " got " + tx.getNonce());
                    }
                }
                break;

            case TOKEN_BURN:
                if (tx.getFrom() == null)
                    throw new Exception("TOKEN_BURN must have a from address");
                if (tx.getData() == null || tx.getData().length == 0)
                    throw new Exception("TOKEN_BURN missing tokenId in data");
                {
                    String tokenId = new String(tx.getData(), java.nio.charset.StandardCharsets.UTF_8).trim();
                    long tokenBal = state.getTokenBalance(tx.getFrom(), tokenId);
                    if (tokenBal < tx.getAmount())
                        throw new Exception("Insufficient " + tokenId + " balance for burn");
                    if (!skipNonce) {
                        long tbExpected = expectedAdmissionNonce(tx);   // [HC-110]
                        if (tx.getNonce() != tbExpected) throw new IllegalArgumentException("Invalid nonce: expected " + tbExpected + " got " + tx.getNonce());
                    }
                }
                break;

            case EQUIVOCATION_EVIDENCE: {
                // [O-5] anyone may report; the evidence itself is the proof
                if (tx.getFrom() == null) throw new Exception("EQUIVOCATION_EVIDENCE must have a reporter");
                if (!(consensus instanceof com.hybrid.blockchain.consensus.PBFTConsensus))
                    throw new Exception("Equivocation evidence requires PBFT");
                com.hybrid.blockchain.consensus.PBFTConsensus.EquivocationEvidence ev = MAPPER.readValue(tx.getData(),
                        com.hybrid.blockchain.consensus.PBFTConsensus.EquivocationEvidence.class);
                if (!((com.hybrid.blockchain.consensus.PBFTConsensus) consensus).verifyEvidence(ev))
                    throw new Exception("Invalid equivocation evidence");
                if (state.isJailed(ev.validatorId))
                    throw new Exception("Validator already jailed: " + ev.validatorId);
                if (!skipNonce) {
                    long expected = expectedAdmissionNonce(tx);   // [HC-110]
                    if (tx.getNonce() != expected) throw new IllegalArgumentException("Invalid nonce: expected " + expected + " got " + tx.getNonce());
                }
                if (state.getBalance(tx.getFrom()) < tx.getFee())
                    throw new Exception("Insufficient fee for EQUIVOCATION_EVIDENCE");
                break;
            }

            default:
                throw new Exception("Unknown transaction type: " + tx.getType());
        }

        // [HC-033] Uniform fee rule for every signed transaction. Eight types (CONTRACT,
        // IOT_MANAGEMENT, FEDERATED_*, TOKEN_REGISTER/MINT/BURN, PRIVATE_TRANSFER, TELEMETRY_BATCH)
        // never checked fee >= baseFee, and the token types never checked the sender can pay it.
        if (tx.getFrom() != null && tx.getType() != Transaction.Type.UTXO) {
            long baseFee = feeMarket.getCurrentBaseFee(storage);
            if (tx.getFee() < baseFee)
                throw new Exception("Fee " + tx.getFee() + " below baseFee " + baseFee);
            // [HC-145] the fee grows with the data carried
            int dataBytes = tx.getData() == null ? 0 : tx.getData().length;
            long minFee = minimumFee(baseFee, dataBytes);
            long nextHeight = chain.isEmpty() ? 0 : getHeight() + 1;
            if (nextHeight >= Config.SIZE_FEE_ACTIVATION_HEIGHT && tx.getFee() < minFee)
                throw new Exception("Fee " + tx.getFee() + " below " + minFee + " for its size (" + dataBytes + " bytes of data)");
            if (state.getBalance(tx.getFrom()) < tx.getFee())
                throw new Exception("Insufficient native balance for fee");
        }
    }

    // Apply block to chain, update UTXO and account state
    public void applyBlock(Block block) throws Exception {
        lock.writeLock().lock();
        try {
            Block latest = getLatestBlock();
            if (block.getIndex() == latest.getIndex() + 1) {
                applyBlockInternal(block, latest);
            } else if (block.getIndex() == latest.getIndex()) {
                handleFork(block);
            } else {
                log.warn("[BLOCKCHAIN] Ignored block {} at height {} (current tip: {})", block.getHash(), block.getIndex(), latest.getIndex());
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void handleFork(Block block) throws Exception {
        Block tip = getLatestBlock();
        if (block.getHash().equals(tip.getHash())) return;

        // [HC-144] Under a final consensus (PBFT) the tip carries a commit certificate: a second
        // block at its height is never adopted. Replacing it reorganised final blocks (a safety
        // failure became a silent reorg) and revertTip is partial (token registry, receipts and
        // transaction indexes are not reverted). Report it and keep the tip.
        if (consensus.hasFinality()) {
            checkForkCandidate(block, tip);   // an unauthenticated block is an ordinary rejection
            log.error("[SAFETY] Conflicting block {} at final height {} (tip {}, proposer {}): refused; "
                    + "two blocks at one height means more than f validators equivocated",
                    block.getHash(), block.getIndex(), tip.getHash(), block.getValidatorId());
            throw new BlockValidationException("Conflicting block at a final height", block.getHash(), block.getIndex());
        }

        // FIX 7: Use lexicographic comparison of block hashes for deterministic fork resolution.
        // Block-hash comparison is stake-neutral and manipulation-resistant: a validator cannot
        // predict or control its block hash without changing block content (txMerkleRoot,
        // stateRoot, timestamp), all of which are committed in the hash. Validator-ID hashing
        // (the previous approach) was biased toward specific validator identities.
        if (block.getHash().compareTo(tip.getHash()) > 0) {
            checkForkCandidate(block, tip);

            log.info("[FORK] Block {} wins fork at height {} (lexicographically higher hash)", block.getHash(), block.getIndex());
            // Capture losing tip transactions BEFORE reverting, so we can return them to mempool
            List<Transaction> evictedTxs = new ArrayList<>(tip.getTransactions());
            revertTip();
            try {
                applyBlockInternal(block, getLatestBlock());
            } catch (Exception e) {
                // [HC-021] the competitor failed full validation: put the previous tip back
                log.warn("[FORK] Candidate {} rejected after revert ({}); restoring tip {}", block.getHash(), e.getMessage(), tip.getHash());
                applyBlockInternal(tip, getLatestBlock());
                throw e;
            }
            // Return all non-MINT losing transactions to the mempool
            for (Transaction evicted : evictedTxs) {
                if (evicted.getType() != Transaction.Type.MINT) {
                    try { mempool.add(evicted); } catch (Exception ignored) {}
                }
            }
        } else {
            log.debug("[FORK] Ignored competing block {} (lower hash than current tip)", block.getHash());
        }
    }

    /**
     * [HC-021] Checks a same-height competitor BEFORE the tip is touched. Previously the tip was
     * reverted first and the competitor validated afterwards, so any block carrying a large hash
     * string (even unsigned, from an unknown validator) undid the committed tip.
     */
    private void checkForkCandidate(Block block, Block tip) throws Exception {
        if (!block.getHash().equals(block.calculateHash()))
            throw new BlockValidationException("Fork candidate hash mismatch", block.getHash(), block.getIndex());
        if (!tip.getPrevHash().equals(block.getPrevHash()))
            throw new BlockValidationException("Fork candidate does not share the tip's parent", block.getHash(), block.getIndex());
        if (block.getValidatorId() == null || !consensus.isValidator(block.getValidatorId()))
            throw new BlockValidationException("Fork candidate from unknown validator", block.getHash(), block.getIndex());
        Validator proposer = consensus.getValidators().stream()
                .filter(v -> v.getId().equals(block.getValidatorId())).findFirst()
                .orElseThrow(() -> new BlockValidationException("Fork candidate validator not found", block.getHash(), block.getIndex()));
        if (block.getSignature() == null || !consensus.verifyBlock(block, proposer))
            throw new BlockValidationException("Fork candidate signature invalid", block.getHash(), block.getIndex());
    }

    private void revertTip() throws Exception {
        // [PHASE-0] FIX-1: pre-construct objects before acquiring the write lock; swap them atomically.
        Block newTip;
        lock.readLock().lock();
        try {
            if (chain.size() <= 1) return;
            newTip = chain.get(chain.size() - 2);
        } finally {
            lock.readLock().unlock();
        }

        // Load snapshot and pre-construct state/utxo OUTSIDE the write lock
        Map<String, Object> snapshot = (Map<String, Object>) storage.get("snapshot:" + newTip.getIndex(), Map.class);
        if (snapshot == null) {
            throw new Exception("Critical: Cannot revert tip, no snapshot found for height " + newTip.getIndex());
        }
        Map<String, Object> rawSnapState = (Map<String, Object>) snapshot.get("state");
        AccountState preConstructedState = AccountState.fromMap(rawSnapState);
        UTXOSet preConstructedUTXO = UTXOSet.fromMap((Map<String, Object>) snapshot.get("utxo"));
        // [HC-022] chain-level counters at the new tip. Older snapshots lack them; then the
        // counters are left unchanged and the condition is logged (cannot be repaired here).
        Object snapMinted = rawSnapState == null ? null : rawSnapState.get(SNAP_TOTAL_MINTED);
        Object snapBaseFee = rawSnapState == null ? null : rawSnapState.get(SNAP_BASE_FEE);

        lock.writeLock().lock();
        try {
            chain.remove(chain.size() - 1);
            // AUDIT-FIX: pre-construct then atomic-swap.
            this.state = preConstructedState;
            this.utxo = preConstructedUTXO;
            if (snapMinted instanceof Number && snapBaseFee instanceof Number) {
                this.totalMinted = ((Number) snapMinted).longValue();
                storage.putMeta("totalMinted", this.totalMinted);
                feeMarket.saveBaseFee(storage, ((Number) snapBaseFee).longValue());
            } else {
                log.warn("[FORK] snapshot {} has no chain counters; totalMinted/baseFee not restored", newTip.getIndex());
            }

            storage.saveState(this.state);
            storage.saveUTXO(this.utxo.toJSON());
            storage.put("chain:tip", newTip.getHash());
        } finally {
            lock.writeLock().unlock();
        }
    }

    public void revertTipForTest() throws Exception {
        lock.writeLock().lock();
        try {
            revertTip();
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * The transaction rules of a block, before execution: the supply rule (HC-016), the per-sender
     * nonce sequence and every transaction's own rules at the block's time. Returns the
     * transactions in execution order. Shared by {@link #applyBlockInternal} and
     * {@link #verifyExecution} (HC-140), so the pre-vote check and apply cannot drift apart.
     */
    /**
     * The order in which every node executes a block's transactions: MINT first, then by sender and
     * nonce. [HC-190] createBlock simulates in this order too; it used to simulate in mempool (fee)
     * order, so order-dependent transactions of two senders produced a state root no validator
     * could reproduce.
     */
    static final java.util.Comparator<Transaction> APPLY_ORDER = java.util.Comparator
            .comparingInt((Transaction tx) -> tx.getType() == Transaction.Type.MINT ? 0 : 1)
            .thenComparing(tx -> tx.getFrom() == null ? "" : tx.getFrom())
            .thenComparingLong(Transaction::getNonce);

    private java.util.List<Transaction> checkedSortedTransactions(Block block) throws Exception {
        // [HC-016] Supply rule: at most one MINT per block, paid to the block's proposer.
        int mintCount = 0;
        for (Transaction tx : block.getTransactions()) {
            if (tx.getType() == Transaction.Type.MINT) {
                mintCount++;
                if (!block.getValidatorId().equals(tx.getTo()))
                    throw new Exception("MINT must pay the block proposer " + block.getValidatorId());
            }
        }
        if (mintCount > 1)
            throw new Exception("At most one MINT per block, got " + mintCount);

        java.util.List<Transaction> sortedTxs = new java.util.ArrayList<>(block.getTransactions());
        sortedTxs.sort(APPLY_ORDER);

        java.util.Map<String, Long> expectedNonces = new java.util.LinkedHashMap<>();
        for (Transaction tx : sortedTxs) {
            if (tx.getType() == Transaction.Type.UTXO) continue;
            if (tx.getFrom() != null) {
                long base = expectedNonces.computeIfAbsent(tx.getFrom(),
                        addr -> state.getNonce(addr) + 1);
                if (tx.getNonce() != base) {
                    throw new IllegalArgumentException("Invalid nonce for " + tx.getFrom() + ": expected " + base + " got " + tx.getNonce());
                }
                expectedNonces.put(tx.getFrom(), base + 1);
            }
        }
        validationTimestamp = block.getTimestamp();   // [HC-013] consensus time for validation
        try {
            for (Transaction tx : sortedTxs) {
                validateTransaction(tx, true);
            }
        } finally {
            validationTimestamp = 0;
        }
        return sortedTxs;
    }

    /**
     * [HC-140] Executes {@code block} on copies of the state and checks it would be applied:
     * every transaction applicable, and the post-state root equal to the block's. Validators call
     * this BEFORE they PREPARE. Before, the only pre-vote check was structural (validateBlock), so a
     * quorum could commit a block that no node could apply, and the height was locked for ever.
     * Nothing of the live state, the token registry or storage changes.
     *
     * @throws Exception if the block cannot be applied on top of the current tip
     */
    public void verifyExecution(Block block) throws Exception {
        lock.writeLock().lock();   // same lock as createBlock: the simulation layers are per call
        try {
            Block latest = getLatestBlock();
            if (block.getIndex() != latest.getIndex() + 1 || !block.getPrevHash().equals(latest.getHash()))
                throw new Exception("Block does not extend the tip");
            if (block.getTimestamp() <= latest.getTimestamp())
                throw new Exception("Block timestamp older than previous block");
            java.util.List<Transaction> sortedTxs = checkedSortedTransactions(block);

            AccountState simState = state.cloneState();
            UTXOSet simUtxo = UTXOSet.fromMap(utxo.toJSON());
            simState.setBlockHeight(block.getIndex());
            try {
                long totalFees = 0;
                for (Transaction tx : sortedTxs) {
                    try {
                        applyTransactionToState(simState, simUtxo, tx, block.getIndex(), block.getTimestamp(),
                                block.getHash(), new ArrayList<>());
                    } catch (RevertException | ChargedFailureException charged) {
                        // a reverted or failed call: fee and nonce charged, as in applyBlockInternal
                    } catch (Exception | StackOverflowError e) {
                        throw new Exception("Block " + block.getIndex() + " contains an inapplicable transaction "
                                + tx.getId() + ": " + e.getMessage(), e);
                    }
                    totalFees = Math.addExact(totalFees, tx.getFee());
                }
                if (totalFees > 0) simState.credit(block.getValidatorId(), totalFees);
                String root = stateRoot(simState, simUtxo);
                if (!root.equals(block.getStateRoot()))
                    throw new Exception("Invalid state root: expected " + block.getStateRoot() + " got " + root);
            } finally {
                // [HC-175] the token registry is part of simState: nothing to discard
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void applyBlockInternal(Block block, Block latest) throws Exception {
        validateBlock(block);

        if (!block.getPrevHash().equals(latest.getHash()))
            throw new Exception("Hash mismatch: block " + block.getIndex() + " references " + block.getPrevHash() + " but tip is " + latest.getHash());
        if (block.getTimestamp() > System.currentTimeMillis() + Config.MAX_TIMESTAMP_DRIFT)
            throw new Exception("Block timestamp too far in future");
        if (block.getTimestamp() <= latest.getTimestamp())
            throw new Exception("Block timestamp older than previous block");
        if (!calculateTxRoot(block.getTransactions()).equals(block.getTxRoot()))
            throw new Exception("Invalid tx root");

        if (!consensus.isValidator(block.getValidatorId()))
            throw new Exception("Unknown validator");

        Validator validator = consensus.getValidators().stream()
                .filter(v -> v.getId().equals(block.getValidatorId()))
                .findFirst().orElseThrow(() -> new Exception("Validator not found"));

        if (!consensus.verifyBlock(block, validator))
            throw new Exception("Invalid validator signature");

        java.util.List<Transaction> sortedTxs = checkedSortedTransactions(block);

        // [S1-01] Rollback guard. Everything below mutates the LIVE state/utxo, but the
        // state-root check happens only after all transactions are applied. Without a
        // snapshot, a state-root mismatch (or any mid-apply exception) left the node with
        // a partially-applied block — silent state corruption. handleFork() re-enters this
        // same method after revertTip(), so the corrupting path is reachable during
        // ordinary fork resolution, not just as an edge case.
        AccountState stateBackup = state.cloneState();
        UTXOSet utxoBackup = UTXOSet.fromMap(utxo.toJSON());
        long totalMintedBackup = totalMinted;
        pendingWrites.clear();   // [HC-024] start each block with an empty side-effect buffer

        try {
        state.setBlockHeight(block.getIndex());

        long totalFees = 0;
        int txCountForFeeMkt = 0;
        // Mempool eviction is deferred until the block is known-good; otherwise a block
        // rejected at the state-root check would have already dropped its transactions.
        java.util.List<String> appliedTxIds = new java.util.ArrayList<>();
        // Apply transactions and create receipts
        for (Transaction tx : sortedTxs) {
            txCountForFeeMkt++;
            String receiptStatus = TransactionReceipt.STATUS_SUCCESS;
            String receiptError = null;
            long gasUsed = 0;
            List<ContractEvent> events = new ArrayList<>();
            ExecutionResult result;
            try {
                result = applyTransactionToState(state, utxo, tx, block.getIndex(), block.getTimestamp(), block.getHash(), events);
                gasUsed = result.getGasUsed();
                if (tx.getType() == Transaction.Type.MINT) {
                    // Handled inside applyTransactionToState or by checking canonical state
                }
            } catch (RevertException re) {
                receiptStatus = TransactionReceipt.STATUS_REVERTED;
                receiptError = re.getMessage();
                // Even on revert, some values might be known
                result = new ExecutionResult(0, null, re.getReturnData(), events);
            } catch (ChargedFailureException cf) {
                receiptStatus = TransactionReceipt.STATUS_FAILED;
                receiptError = cf.getMessage();
                result = new ExecutionResult(0, null, null, events);
            } catch (Exception ex) {
                // [HC-017] A transaction that cannot be applied makes the block invalid. Before,
                // it got a FAILED receipt while its fee — never debited — was still paid to the
                // proposer, creating money. Honest producers never include such transactions:
                // createBlock simulates each candidate and drops the ones that fail.
                throw new Exception("Block " + block.getIndex() + " contains an inapplicable transaction "
                        + tx.getId() + ": " + ex.getMessage(), ex);
            }
            // Reaching here means the fee was debited (success, or a contract REVERT, whose fee
            // and nonce are charged before execution).
            totalFees = Math.addExact(totalFees, tx.getFee());
            // Build and save receipt
            TransactionReceipt receipt = new TransactionReceipt(
                    tx.getId(), block.getHash(), (int) block.getIndex(),
                    receiptStatus, gasUsed, receiptError, events, block.getTimestamp(),
                    result.getContractAddress(), result.getReturnData());
            // [HC-024] deferred: written only if the whole block is accepted
            pendingWrites.add(() -> {
                storage.saveReceipt(tx.getId(), receipt);
                storage.indexTransaction(tx.getId(), block.getHash(), (int) block.getIndex());
                if (tx.getFrom() != null) {
                    storage.indexAddressTx(tx.getFrom(), tx.getId(), block.getTimestamp());
                }
                if (tx.getTo() != null) {
                    storage.indexAddressTx(tx.getTo(), tx.getId(), block.getTimestamp());
                }
            });
            appliedTxIds.add(tx.getId());
        }

        // Credit validator with fees
        if (totalFees > 0) {
            state.credit(validator.getId(), totalFees);
        }

        // [HC-019] No slashing inside the state transition. The previous loop debited validators
        // listed in consensus.getSlashedValidators() — evidence only THIS node had observed — so
        // a node that saw an equivocation computed a different state root from every node that
        // did not, and rejected blocks the rest of the network committed. Equivocation is still
        // detected and logged by the consensus engine; economic slashing must come back as an
        // on-chain evidence transaction that every node applies identically.

        // Finality Check: Commit deferred actions for blocks that reached 6
        // confirmations (chain size >= 7 means block at index 0 has 6 confirmations)
        if (chain.size() >= 7) {
            Block finalizedBlock = chain.get(chain.size() - 7);
            // [HC-152] the blocks still waiting for finality keep their queued actions; entries of
            // simulations, reverted calls and rejected blocks belong to none of them and are dropped
            java.util.Set<String> awaiting = new java.util.HashSet<>();
            for (int i = chain.size() - 6; i < chain.size(); i++) awaiting.add(chain.get(i).getHash());
            awaiting.add(block.getHash());
            hardwareManager.commitDeferredActions(finalizedBlock.getHash(), awaiting);
        }

        String computedStateRoot = stateRoot(state, utxo);
        if (!computedStateRoot.equals(block.getStateRoot())) {
            throw new Exception("Invalid state root: expected " + block.getStateRoot() + " got " + computedStateRoot);
        }

        chain.add(block);

        // [HC-089] everything this block persists goes into ONE atomic batch, committed at the end
        // of this try block. Before, the block, the tip (synchronously), the UTXO set, the state and
        // the snapshot were separate writes: a crash in between left a tip at block N with the
        // state, snapshot and fee metadata of N - 1.
        storage.beginBatch();
        // [HC-024] the block is accepted: now persist its receipts/indexes/telemetry/FL effects
        List<Runnable> writes = new ArrayList<>(pendingWrites);
        pendingWrites.clear();
        for (Runnable w : writes) {
            try { w.run(); } catch (Exception e) { log.warn("[BLOCKCHAIN] deferred write failed: {}", e.getMessage()); }
        }

        // [HC-026] advisory, off the consensus path: never touches state
        runAdvisoryAnomalyDetection(block);

        // Block is now accepted — safe to evict its transactions from the mempool.
        for (String appliedId : appliedTxIds) {
            mempool.remove(appliedId);
        }
        mempool.purgeStale(state, System.currentTimeMillis());   // [HC-161] superseded / expired entries

        // Update base fee for next block
        long currentBaseFee = feeMarket.getCurrentBaseFee(storage);
        long nextBaseFee = feeMarket.calculateNextBaseFee(currentBaseFee, txCountForFeeMkt, Config.TARGET_GAS_PER_BLOCK);
        feeMarket.saveBaseFee(storage, nextBaseFee);
        // // AUDIT-FIX: duplicate recordFeeDataPoint removed outside guard.
        // FIX 3: Record fee data point for prediction regression.
        // Gated by FEE_HISTORY_ENABLED so unit tests that call feeMarket.resetHistory()
        // can prevent cross-test contamination.
        if (Config.FEE_HISTORY_ENABLED) {
            feeMarket.recordFeeDataPoint(txCountForFeeMkt, nextBaseFee);
        }

        storage.putMeta("totalMinted", totalMinted);

        storage.saveBlock(block.getHash(), block);

        // Save snapshot for fork resolution (save at height index to allow revert from index+1)
        // [HC-022] the snapshot also carries the chain-level counters revertTip must restore
        // [HC-148] state and UTXO are serialised once, written once (in the snapshot), and the
        // current-state records point to it; they used to be serialised and written again in full
        Map<String, Object> snapState = state.toJSON();
        snapState.put(SNAP_TOTAL_MINTED, totalMinted);
        snapState.put(SNAP_BASE_FEE, nextBaseFee);
        storage.saveSnapshot((int)block.getIndex(), snapState, utxo.toJSON());
        storage.saveStateAt((int) block.getIndex());
        // [HC-031] bounded retention: drop the snapshot that just fell out of the window
        long expired = block.getIndex() - Config.SNAPSHOT_RETENTION;
        if (expired > 0) storage.del("snapshot:" + expired);

        pruneBlock(block);

        // Record monitoring metrics
        if (monitor != null) {
            monitor.recordMetric("blocks.validated", 1);
            monitor.recordMetric("blocks.size", block.serializeCanonical().length);
            monitor.recordMetric("transactions.validated", block.getTransactions().size());
        }

        // Audit log block creation
        if (auditLogger != null) {
            java.util.HashMap<String, Object> metadata = new java.util.HashMap<>();
            metadata.put("blockHash", block.getHash());
            metadata.put("blockHeight", block.getIndex());
            metadata.put("txCount", block.getTransactions().size());
            auditLogger.log(
                com.hybrid.blockchain.audit.AuditLogger.AuditEventType.BLOCK_CREATED,
                block.getValidatorId(),
                "Block created at height " + block.getIndex(),
                metadata);
        }

        // Checkpoint every 1000 blocks
        if (block.getIndex() > 0 && block.getIndex() % 1000 == 0) {
            try {
                Checkpoint cp = new Checkpoint(
                        (int) block.getIndex(), block.getHash(),
                        block.getStateRoot(), Crypto.bytesToHex(utxo.canonicalHash()) /* [HC-035] */,
                        block.getTimestamp(), new HashMap<>());
                // NOTE: Checkpoint is NOT saved here - it's only saved in PeerNode after quorum is reached
                log.info("[CHECKPOINT] Broadcasting checkpoint request at height {}", block.getIndex());
                if (peerNode != null) {
                    peerNode.broadcastCheckpointRequest(cp);
                }
            } catch (Exception e) {
                log.warn("[CHECKPOINT] Failed to broadcast checkpoint: {}", e.getMessage());
            }
        }

        // Publish block event
        if (eventBus != null) {
            try { eventBus.publish("blocks", block); } catch (Exception ignored) {}
        }

        // Adjust difficulty if needed
        if ((chain.size() - 1) % Config.DIFFICULTY_ADJUSTMENT_INTERVAL == 0) {
            int newDiff = Difficulty.adjustDifficulty(chain, difficulty);
            difficulty = newDiff;
            storage.putMeta("difficulty", difficulty);
        }
        storage.commitBatch();   // [HC-089] the block and everything it changed, atomically
        // [HC-128, HC-136] consensus progress follows the chain: every applied block, by any path
        // (own commit, sync), and only once it is applied. PeerNode used to mark the block
        // committed BEFORE applying it (a failed apply left consensus at a height the chain did
        // not have) and the sync path never marked it (timer never reset, stale lastSeq).
        if (consensus instanceof com.hybrid.blockchain.consensus.PBFTConsensus) {
            ((com.hybrid.blockchain.consensus.PBFTConsensus) consensus)
                    .markCommitted(block.getHash(), block.getIndex(), block.getValidatorId());
        }
        } catch (Exception | Error e) {
            // [HC-150] Error too: an Error thrown mid-block (stack or heap exhaustion) used to skip
            // this rollback and leave the live state half-applied
            storage.abortBatch();   // [HC-089] nothing of this block reaches the disk
            // [S1-01] Atomic-swap rollback: restore the pre-block snapshot so a rejected
            // block leaves no partial mutations behind, then propagate the rejection.
            this.state = stateBackup;
            this.utxo = utxoBackup;
            if (!chain.isEmpty() && chain.get(chain.size() - 1) == block) chain.remove(chain.size() - 1);   // [HC-089]
            pendingWrites.clear();   // [HC-024] a rejected block leaves nothing in storage
            // [HC-175] the token registry is restored with stateBackup
            this.totalMinted = totalMintedBackup;
            log.error("[BLOCKCHAIN] Block {} at height {} rejected — rolled back to pre-block state: {}",
                    block.getHash(), block.getIndex(), e.getMessage());
            throw e;
        }
    }

    /**
     * [HC-104] Entry point for transactions from clients (REST, CoAP, MQTT): admit the transaction
     * to the local mempool, then gossip it to the peers. Before this, a client transaction stayed in
     * the mempool of the node it was sent to and was only included when that node led a view.
     * Transactions received by gossip use {@link #addTransaction} (the gossip layer relays them).
     */
    public boolean submitTransaction(Transaction tx) throws Exception {
        boolean added = addTransaction(tx);
        java.util.function.Consumer<Transaction> b = txBroadcaster;
        if (added && b != null) b.accept(tx);   // outside the write lock
        return added;
    }

    // Add transaction to pending pool
    /**
     * [HC-146] What a transaction spends in native coins: amount + fee for the types whose amount is
     * native (ACCOUNT, CONTRACT, BURN), nothing for UTXO (paid from its inputs), and only the fee for
     * the others, whose amount is a token amount or unused. Admission counted amount + fee for every
     * type, so a token transfer or mint needed as many native coins as tokens.
     */
    static long nativeSpend(Transaction tx) {
        switch (tx.getType()) {
            case ACCOUNT:
            case CONTRACT:
            case BURN:
            case UTXO_DEPOSIT:   // [HC-176]
                return Math.addExact(tx.getAmount(), tx.getFee());
            case UTXO:
                return 0;
            default:
                return tx.getFee();
        }
    }

    public boolean addTransaction(Transaction tx) throws Exception {
        // [HC-148] the signature checks (ECDSA + ML-DSA) run here, outside the write lock; the
        // validation below hits the verification cache (it still decides, under the lock)
        if (tx.getFrom() != null) tx.verify();
        lock.writeLock().lock();
        try {
            // [HC-016] Transactions without a sender (MINT, UTXO) are created by the block
            // producer itself and are never accepted from the network or the API.
            if (tx.getFrom() == null)
                throw new Exception("System transactions (from == null) are not accepted from the network");
            // Perform deep validation (including AI audit for contracts).
            validateTransaction(tx, false);

            // Nonce check: already covered by validateTransaction(tx, false);
            // Balance check: must account for pending transactions in mempool
            if (tx.getFrom() != null) {
                long balance = getBalance(tx.getFrom());

                // Effective balance = committed balance - pending spends in mempool
                long pendingSpend = 0;
                long committedNonce = state.getNonce(tx.getFrom());
                for (Transaction ptx : mempool.pendingFrom(tx.getFrom())) {   // [HC-162] per-sender index
                    // [HC-161] an entry whose nonce is already committed can never be included: it
                    // used to lock the sender's balance on this node until a restart
                    if (ptx.getNonce() > committedNonce) {
                        try {
                            pendingSpend = Math.addExact(pendingSpend, nativeSpend(ptx));   // [HC-146]
                        } catch (ArithmeticException e) {
                            pendingSpend = Long.MAX_VALUE; // Sentinel for overflow
                        }
                    }
                }

                long totalRequired;
                try {
                    totalRequired = nativeSpend(tx);   // [HC-146]
                } catch (ArithmeticException e) {
                    throw new Exception("Invalid amount overflow");
                }

                if (balance < Math.addExact(pendingSpend, totalRequired)) {
                    throw new Exception("Insufficient funds (including pending transactions)");
                }
            }
            if (tx.getFrom() != null && !transactionRateLimiter.allowRequest(tx.getFrom())) {
                throw new Exception("Rate limit exceeded for sender");
            }
            mempool.add(tx);
            if (eventBus != null) {
                try { eventBus.publish("transactions", tx); } catch (Exception ignored) {}
            }

            // Record monitoring and audit for transaction submission
            if (monitor != null) {
                monitor.recordMetric("transactions.submitted", 1);
            }
            if (auditLogger != null) {
                java.util.HashMap<String, Object> metadata = new java.util.HashMap<>();
                metadata.put("txId", tx.getId());
                metadata.put("txType", tx.getType().toString());
                metadata.put("amount", tx.getAmount());
                metadata.put("fee", tx.getFee());
                auditLogger.log(
                    com.hybrid.blockchain.audit.AuditLogger.AuditEventType.TRANSACTION_SUBMITTED,
                    tx.getFrom() != null ? tx.getFrom() : "system",
                    "Transaction submitted: " + tx.getId(),
                    metadata);
            }

            return true;
        } finally {
            lock.writeLock().unlock();
        }
    }

    // Compute balance of an account (hybrid)
    public boolean check(String deviceId, double value) {
        return com.hybrid.blockchain.ai.TelemetryAnomalyDetector.getInstance().check(deviceId, value);
    }

    /** Alias for check() for backward compatibility with integration tests. */
    public boolean checkValue(String deviceId, double value) {
        return check(deviceId, value);
    }

    public long getBalance(String address) {
        if (address == null)
            return 0;
        lock.readLock().lock();
        try {
            long accountBalance = state.getBalance(address);
            long utxoBalance = utxo.getBalance(address);
            return accountBalance + utxoBalance;
        } finally {
            lock.readLock().unlock();
        }
    }

    // Validate the blockchain
    public boolean isChainValid() {
        for (int i = 1; i < chain.size(); i++) {
            Block current = chain.get(i);
            Block previous = chain.get(i - 1);
            if (!current.hasValidTransactions())
                return false;
            if (!current.getHash().equals(current.calculateHash()))
                return false;
            if (!current.getPrevHash().equals(previous.getHash()))
                return false;
        }
        return true;
    }

    public Block createBlock(String minerAddress, int maxTx) {
        lock.writeLock().lock();
        try {
            Block prev = getLatestBlock();
            int nextIndex = prev.getIndex() + 1;
            List<Transaction> candidateTxs = new ArrayList<>(mempool.getReadyTransactions(maxTx, state));
            candidateTxs.sort(APPLY_ORDER);   // [HC-190] simulate in the order every node applies (the pool chose which, by fee)
            List<Transaction> txsToInclude = new ArrayList<>();

            // Miner reward simulation for post-state root calculation
            long totalMintedSim = Tokenomics.getTotalMinted(this);
            long blockRewardSim = Tokenomics.getCurrentReward(nextIndex, totalMintedSim);
            Transaction simRewardTx = null;
            if (blockRewardSim > 0) {
                simRewardTx = new Transaction.Builder()
                        .type(Transaction.Type.MINT)
                        .to(minerAddress)
                        .amount(blockRewardSim)
                        .build();
                txsToInclude.add(simRewardTx);
            }

            // Simulate transactions on a clone of state to get the post-state root
            AccountState clonedState = state.cloneState();
            UTXOSet clonedUtxo = UTXOSet.fromMap(utxo.toJSON());
            clonedState.setBlockHeight(nextIndex);
            // Strictly monotonic: applyBlockInternal rejects timestamp <= previous, so two
            // blocks produced within the same millisecond must not share a timestamp.
            long timestamp = Math.max(System.currentTimeMillis(), prev.getTimestamp() + 1);
            String tempHash = "SIMULATION_" + timestamp;
            try {
                if (simRewardTx != null) {
                    applyTransactionToState(clonedState, clonedUtxo, simRewardTx, nextIndex, timestamp, tempHash, new ArrayList<>());
                }
            } catch (Exception ignored) {
            }

            // Enforce block size limit (2 MB)
            // [HC-143] measured exactly as validateBlock measures it (JSON bytes of every transaction,
            // the reward MINT included). The leader used to count canonical bytes, about 25 % fewer,
            // so a full honest block was rejected as oversized by every validator.
            int blockBytesUsed = simRewardTx != null ? serializeTransaction(simRewardTx).length : 0;
            validationTimestamp = timestamp;   // [HC-013] validate candidates at the block's time
            List<String> failedInExecution = new ArrayList<>();   // [HC-118]
            for (Transaction tx : candidateTxs) {
                boolean executing = false;
                try {
                    // [HC-025] Block semantics, not mempool semantics. validateTransaction(tx)
                    // computed the expected nonce from the mempool, which contains this very tx, so
                    // every pending ACCOUNT transfer failed with "expected n+1 got n" and was dropped.
                    // Here the nonce must follow the evolving simulated state (so a sender's txs
                    // n, n+1, ... chain within one block), and applying to the clone below catches
                    // insufficient balance cumulatively.
                    validateTransaction(tx, true);
                    if (tx.getFrom() != null && tx.getType() != Transaction.Type.UTXO
                            && tx.getNonce() != clonedState.getNonce(tx.getFrom()) + 1)
                        throw new Exception("nonce " + tx.getNonce() + " is not next for " + tx.getFrom());
                    int txSize = serializeTransaction(tx).length;   // [HC-143] validateBlock's measure

                    if (blockBytesUsed + txSize > Config.MAX_BLOCK_SIZE) {
                        log.warn("[Blockchain] Block full at {}/{} bytes. Stopping tx inclusion.", blockBytesUsed, Config.MAX_BLOCK_SIZE);
                        break;
                    }

                    executing = true;
                    try {
                        applyTransactionToState(clonedState, clonedUtxo, tx, nextIndex, timestamp, tempHash, new ArrayList<>());
                    } catch (ChargedFailureException cf) {
                        // [HC-118] fee and nonce were charged before execution failed: applyBlockInternal
                        // executes this tx the same way (FAILED receipt), so it belongs in the block
                        log.debug("[Blockchain] Candidate tx {} included as a charged failure: {}", tx.getId(), cf.getMessage());
                    }
                    txsToInclude.add(tx);
                    blockBytesUsed += txSize;
                } catch (Exception | StackOverflowError e) {
                    // [HC-150] a candidate whose execution overflows the stack is dropped like any
                    // other failing candidate instead of ending the whole proposal
                    log.debug("[Blockchain] Candidate tx {} validation failed: {}", tx.getId(), e.getMessage());
                    if (!executing) continue;   // e.g. a future nonce: it may become valid, keep it pending
                    // a tx that passed validation but cannot be executed would hold its sender's next
                    // nonce in the mempool forever: drop it (the client resubmits)
                    failedInExecution.add(tx.getId());
                    // [HC-118] a candidate can fail after changing the simulation (e.g. IOT_MANAGEMENT
                    // charges its fee, then the action throws). Dropping it while keeping those changes
                    // made the block commit to a state root no validator could reproduce, and the tx,
                    // still in the mempool, made every next proposal invalid too: the chain stopped.
                    // Rebuild the simulation from the transactions actually included.
                    AccountState replayState = state.cloneState();
                    UTXOSet replayUtxo = UTXOSet.fromMap(utxo.toJSON());
                    replayState.setBlockHeight(nextIndex);
                    for (Transaction included : txsToInclude) {
                        try {
                            applyTransactionToState(replayState, replayUtxo, included, nextIndex, timestamp, tempHash, new ArrayList<>());
                        } catch (ChargedFailureException charged) {
                            // as above: charged and included
                        } catch (Exception replayFailure) {
                            if (included != simRewardTx) throw new IllegalStateException(
                                    "[HC-118] re-simulating included tx " + included.getId() + " failed", replayFailure);
                        }
                    }
                    clonedState = replayState;
                    clonedUtxo = replayUtxo;
                }
            }

            validationTimestamp = 0;
            for (String id : failedInExecution) mempool.remove(id);   // [HC-118]
            // FIX 12: Do NOT double-credit the miner here.
            // The MINT tx already credited the block reward via applyTransactionToState().
            // The validator fee credit is applied in applyBlockInternal() after block inclusion.
            // We simulate it here only to compute an accurate post-state root.
            long simTotalFees = txsToInclude.stream()
                    .filter(t -> t.getType() != Transaction.Type.MINT)
                    .mapToLong(Transaction::getFee)
                    .sum();
            if (simTotalFees > 0) {
                // Simulate the fee credit that applyBlockInternal() will apply to the validator
                clonedState.credit(minerAddress, simTotalFees);
                log.debug("[Mining] Simulating fee credit {} to miner {} for state-root accuracy", simTotalFees, minerAddress);
            }

            String postStateRoot = stateRoot(clonedState, clonedUtxo);
            Block newBlock = new Block((int)nextIndex, timestamp, txsToInclude,
                    prev.getHash(), difficulty, postStateRoot);
            // [HC-016] the proposer id must be the address the MINT and the fees are paid to
            newBlock.setValidatorId(minerAddress);
            newBlock.setHash(newBlock.calculateHash());
            return newBlock;
        } finally {
            lock.writeLock().unlock();
        }
    }

    ExecutionResult applyTransactionToState(AccountState targetState, UTXOSet targetUtxo, Transaction tx, long blockIndex, long timestamp, String blockHash, List<ContractEvent> transactionEvents) throws Exception {
        switch (tx.getType()) {
            case UTXO:
                for (UTXOInput inp : tx.getInputs()) {
                    targetUtxo.spendOutput(inp.getTxid(), inp.getIndex());
                }
                List<UTXOOutput> outs = tx.getOutputs() == null ? List.of() : tx.getOutputs();
                for (int i = 0; i < outs.size(); i++) {
                    UTXOOutput out = outs.get(i);
                    targetUtxo.addOutput(tx.getId(), i, out.getAddress(), out.getAmount());
                }
                // [HC-176] withdrawal into an account
                if (blockIndex >= Config.UTXO_LEDGER_ACTIVATION_HEIGHT && tx.getAmount() > 0) targetState.credit(tx.getTo(), tx.getAmount());
                return new ExecutionResult(0, null, null, transactionEvents);
            case UTXO_DEPOSIT: {   // [HC-176] native balance -> outputs
                targetState.debit(tx.getFrom(), Math.addExact(tx.getAmount(), tx.getFee()));
                targetState.incrementNonce(tx.getFrom());
                List<UTXOOutput> deposits = tx.getOutputs();
                for (int i = 0; i < deposits.size(); i++) {
                    targetUtxo.addOutput(tx.getId(), i, deposits.get(i).getAddress(), deposits.get(i).getAmount());
                }
                return new ExecutionResult(0, null, null, transactionEvents);
            }
            case ACCOUNT:
                if (tx.getFrom() != null) {
                    targetState.debit(tx.getFrom(), Math.addExact(tx.getAmount(), tx.getFee()));
                    targetState.incrementNonce(tx.getFrom());
                }
                targetState.credit(tx.getTo(), tx.getAmount());
                return new ExecutionResult(0, null, null, transactionEvents);
            case CONTRACT:
                if (!Config.ENABLE_SMART_CONTRACTS)
                    throw new Exception("Contracts disabled");

                if (tx.getFrom() != null) {
                    targetState.debit(tx.getFrom(), tx.getFee());
                    targetState.incrementNonce(tx.getFrom());
                }

                byte[] code = tx.getData();
                String contractAddr = tx.getTo();
                // [HC-062] saturating: fee * 1000 used to overflow to a negative/garbage limit
                long gasLimit = Math.min(tx.getFee(), Long.MAX_VALUE / 1000) * 1000;

                if (contractAddr == null) {
                    String creator = tx.getFrom();
                    long nonce = targetState.getNonce(creator);
                    contractAddr = Crypto.deriveAddress(Crypto.hash((creator + nonce).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                    targetState.ensure(contractAddr);
                    targetState.setCode(contractAddr, code);
                    // Nonce already incremented for fee debit
                    return new ExecutionResult(0, contractAddr, null, transactionEvents);
                } else {
                    AccountState.Account account = targetState.getAccount(contractAddr);
                    boolean callRules = blockIndex >= Config.CONTRACT_CALL_RULES_ACTIVATION_HEIGHT;
                    if (account != null && account.getCode() != null && account.getCode().length > 0) {
                        code = account.getCode();
                    } else if (callRules) {
                        // [HC-142] never execute transaction data as the code of an ordinary account
                        throw new ChargedFailureException("CONTRACT call to an address without code: " + contractAddr,
                                new IllegalStateException("no code at " + contractAddr));
                    }
                    AccountState contractSimState = targetState.cloneState();
                    if (callRules && tx.getAmount() > 0) {
                        // [HC-142] the value moves with the call; a revert discards contractSimState
                        contractSimState.debit(tx.getFrom(), tx.getAmount());
                        contractSimState.credit(contractAddr, tx.getAmount());
                    }
                    Interpreter.BlockchainContext ctx = new Interpreter.BlockchainContext(
                            timestamp,
                            (int) blockIndex,
                            tx.getFrom(),
                            contractAddr,
                            tx.getAmount(),
                            contractSimState, // use cloned state for execution
                            hardwareManager,
                            blockHash);
                    ctx.events = transactionEvents;

                    // Populate address registry: map each address to a deterministic long key
                    for (String addr : contractSimState.getAllAddresses()) {
                        byte[] h = Crypto.hash(addr.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        long addrKey = java.nio.ByteBuffer.wrap(h, 0, 8)
                            .order(java.nio.ByteOrder.BIG_ENDIAN).getLong();
                        ctx.addressRegistry.put(addrKey, addr);
                    }

                    try {
                        if (isWasm(code)) {
                            WasmContractEngine wasmEngine = new WasmContractEngine(code, gasLimit, ctx);
                            wasmEngine.execute("main", new ArrayList<>());
                            targetState.merge(contractSimState);
                            return new ExecutionResult(wasmEngine.getGasConsumed(), contractAddr, null, transactionEvents);
                        } else {
                            Interpreter vm = new Interpreter(code, gasLimit, ctx);
                            vm.execute();
                            // Execution succeeded, commit state changes
                            targetState.merge(contractSimState);
                            return new ExecutionResult(gasLimit - vm.getGasRemaining(), contractAddr, vm.getReturnData(), transactionEvents);
                        }
                    } catch (RevertException re) {
                        // State changes intentionally discarded — contractSimState is not merged
                        throw re;
                    } catch (Exception e) {
                        // Execution failed (e.g. out of gas): contractSimState is discarded, but the
                        // fee and nonce above were legitimately charged. [HC-017]
                        throw new ChargedFailureException(e.getMessage(), e);
                    }
                }
            case IOT_MANAGEMENT:
                if (tx.getFrom() != null) {
                    targetState.debit(tx.getFrom(), tx.getFee());
                    targetState.incrementNonce(tx.getFrom());
                }
                if (blockIndex >= Config.CHARGED_IOT_FAILURE_ACTIVATION_HEIGHT) {
                    // [HC-145] a failed action is undone on its device and charged (fee and nonce above)
                    Runnable undo = targetState.getLifecycleManager().checkpointDevice(iotDeviceId(tx));
                    try {
                        processIoTTransactionWithState(targetState, tx, blockIndex, timestamp);
                    } catch (Exception failed) {
                        undo.run();
                        throw new ChargedFailureException(failed.getMessage(), failed);
                    }
                } else {
                    processIoTTransactionWithState(targetState, tx, blockIndex, timestamp);
                }
                return new ExecutionResult(0, null, null, transactionEvents);
            case MINT:
                targetState.credit(tx.getTo(), tx.getAmount());
                if (targetState == this.state) {
                    this.totalMinted += tx.getAmount();
                }
                return new ExecutionResult(0, null, null, transactionEvents);
            case BURN:
                targetState.debit(tx.getFrom(), Math.addExact(tx.getAmount(), tx.getFee()));
                targetState.incrementNonce(tx.getFrom());
                return new ExecutionResult(0, null, null, transactionEvents);
            case TOKEN_TRANSFER:
                if (tokenRegistry == null) throw new Exception("TokenRegistry not configured");
                {
                    String tokenId = new String(tx.getData(), java.nio.charset.StandardCharsets.UTF_8).trim();
                    if (chargedTokenFailures(blockIndex)) {
                        // [HC-145] fee and nonce first, then the transfer: a transfer that fails in
                        // execution is a charged failure (it used to be dropped for free)
                        targetState.debit(tx.getFrom(), tx.getFee());
                        targetState.incrementNonce(tx.getFrom());
                        charged(() -> tokenRegistry.transferToken(targetState, tokenId, tx.getFrom(), tx.getTo(), tx.getAmount()));
                    } else {
                        tokenRegistry.transferToken(targetState, tokenId, tx.getFrom(), tx.getTo(), tx.getAmount());
                        targetState.debit(tx.getFrom(), tx.getFee());
                        targetState.incrementNonce(tx.getFrom());
                    }
                }
                return new ExecutionResult(0, null, null, transactionEvents);
            case TELEMETRY:
                {
                    targetState.debit(tx.getFrom(), tx.getFee());
                    targetState.incrementNonce(tx.getFrom());

                    // Run AI Anomaly Detection
                    // Attempt to extract payload from ZKP envelope if present
                    byte[] rawData = tx.getData();
                    byte[] telemetryPayload = rawData;
                    try {
                        com.hybrid.blockchain.privacy.ZKProofSystem.OwnershipProof proof =
                            MAPPER.readValue(rawData, com.hybrid.blockchain.privacy.ZKProofSystem.OwnershipProof.class);
                        if (proof.getPayload() != null) {
                            telemetryPayload = proof.getPayload();
                        }
                    } catch (Exception ignored) {} // Not a ZKP proof, use raw data
                    // [HC-013] device-signed envelope relayed by a gateway: store the device's payload
                    com.hybrid.blockchain.lifecycle.DeviceReading relayed =
                            com.hybrid.blockchain.lifecycle.DeviceReading.parse(rawData);
                    if (relayed != null) telemetryPayload = relayed.payload();

                    // [HC-026] The anomaly detector is NOT consulted here. Its sliding window lives in
                    // this JVM's memory (empty after a restart, fed twice on the proposer, fed by the
                    // REST/AI endpoints), so using it made the same tx produce different post-states on
                    // different nodes. Detection now runs after the block is accepted, as an advisory
                    // signal (see runAdvisoryAnomalyDetection), and never changes state.
                    final boolean isAnomaly = false;

                    // Store telemetry data; hash large payloads (>= 1024 bytes)
                    byte[] toStore = telemetryPayload.length >= 1024 ? Crypto.hash(telemetryPayload) : telemetryPayload;
                    try {
                        String targetDeviceId = tx.getTo();
                        if (targetDeviceId == null || targetState.getLifecycleManager().getDeviceRecord(targetDeviceId) == null) {
                            targetDeviceId = tx.getFrom(); // Simplified/Legacy fallback
                        }

                        // [HC-058] make the reading available to contracts, deterministically:
                        // only when the DEVICE authenticated it (checked here against the block
                        // timestamp, never the wall clock) and the payload is a number
                        if (isDeviceAuthenticated(targetState, targetDeviceId, tx, rawData, timestamp)) {
                            Long milli = com.hybrid.blockchain.lifecycle.SensorReadings.parseMilli(telemetryPayload);
                            if (milli != null) {
                                // [HC-097] a relayed DeviceReading carries its own signed time; a reading sent
                                // by the device itself or with a bound PUF proof is tied to this transaction,
                                // so the block time stands in for it
                                com.hybrid.blockchain.lifecycle.DeviceReading signed = com.hybrid.blockchain.lifecycle.DeviceReading.parse(rawData);
                                long readingTime = signed != null ? signed.timestamp : timestamp;
                                targetState.recordReading(com.hybrid.blockchain.lifecycle.SensorReadings.sensorId(targetDeviceId), milli, readingTime);
                            }
                        }
                        if (targetState == this.state) {
                            final String telemDevice = targetDeviceId;   // [HC-024] deferred write
                            pendingWrites.add(() -> storage.saveTelemetry(telemDevice, (int) blockIndex, tx.getId(), toStore));
                        }
                        // Update device reputation on telemetry result
                        targetState.getLifecycleManager().recordDeviceActivity(targetDeviceId, !isAnomaly);
                    } catch (Exception e) {
                        log.warn("[TELEMETRY] Failed to save telemetry for {}: {}", tx.getFrom(), e.getMessage());
                    }
                }
                return new ExecutionResult(0, null, null, transactionEvents);
            case FEDERATED_UPDATE:
                {
                    targetState.debit(tx.getFrom(), tx.getFee());
                    targetState.incrementNonce(tx.getFrom());

                    // [HC-077] The FL manager is node-local. Feeding it here also ran during block
                    // simulation (createBlock) and for blocks that were later rejected, so updates were
                    // double-counted or came from blocks that never existed. Feed it only for the live
                    // state, after the block is accepted.
                    // [HC-170] only validators are FL participants: any funded account used to feed
                    // updates into every node's memory (10 MB per new identity) and skew the aggregate
                    if (targetState == this.state && consensus != null && consensus.isValidator(tx.getFrom())) {
                        final String flFrom = tx.getFrom();
                        final byte[] flData = tx.getData();
                        pendingWrites.add(() -> {
                            try {
                                double[] weights = MAPPER.readValue(flData, double[].class);
                                com.hybrid.blockchain.ai.FederatedLearningManager.getInstance().submitUpdate(flFrom, weights);
                            } catch (Exception e) {
                                log.warn("[FedLearn] Failed to parse update from {}: {}", flFrom, e.getMessage());
                            }
                        });
                    }
                }
                return new ExecutionResult(0, null, null, transactionEvents);

            case FEDERATED_COMMIT:
                {
                    targetState.debit(tx.getFrom(), tx.getFee());
                    targetState.incrementNonce(tx.getFrom());

                    String modelHash = null;
                    double[] modelWeights = null;
                    Integer round = null;
                    Integer contributors = null;

                    if (tx.getData() != null && tx.getData().length > 0) {
                        String rawPayload = new String(tx.getData(), java.nio.charset.StandardCharsets.UTF_8).trim();
                        if (rawPayload.startsWith("{")) {
                            try {
                                @SuppressWarnings("unchecked")
                                Map<String, Object> payload = MAPPER.readValue(tx.getData(), Map.class);
                                Object hashObj = payload.get("modelHash");
                                if (hashObj == null) hashObj = payload.get("hash");
                                if (hashObj instanceof String) modelHash = ((String) hashObj).trim();

                                Object modelObj = payload.get("model");
                                if (modelObj == null) modelObj = payload.get("weights");
                                modelWeights = convertToDoubleArray(modelObj);

                                if (payload.get("round") instanceof Number) {
                                    round = ((Number) payload.get("round")).intValue();
                                }
                                if (payload.get("contributors") instanceof Number) {
                                    contributors = ((Number) payload.get("contributors")).intValue();
                                }
                            } catch (Exception e) {
                                log.warn("[FedLearn] Invalid FEDERATED_COMMIT JSON payload: {}", e.getMessage());
                            }
                        } else {
                            modelHash = rawPayload;
                        }
                    }

                    if (tx.getData() != null && tx.getData().length > Config.MAX_FL_MODEL_BYTES) {
                        throw new Exception("FEDERATED_COMMIT model exceeds size limit");
                    }

                    if (modelHash == null || modelHash.isBlank()) {
                        throw new Exception("FEDERATED_COMMIT missing model hash");
                    }

                    // [HC-024] Applying/broadcasting the committed model is a side effect outside the
                    // state; it runs only for the live state and only once the block is accepted
                    // (previously it also ran in createBlock's simulation and for rejected blocks).
                    // [HC-137] only a validator's commit changes the model: any funded account used to
                    // replace it on every node with one transaction
                    if (targetState == this.state && consensus != null && consensus.isValidator(tx.getFrom())) {
                        final String mHash = modelHash;
                        final double[] mWeights = modelWeights;
                        final Integer mRound = round;
                        final Integer mContrib = contributors;
                        pendingWrites.add(() -> {
                            try {
                                com.hybrid.blockchain.ai.FederatedLearningManager.getInstance().recordCommittedHash(mHash);
                                com.hybrid.blockchain.ai.FederatedLearningManager.getInstance()
                                        .applyCommittedModel(mHash, mWeights, mRound, mContrib, storage);
                            } catch (Exception e) {
                                log.warn("[FedLearn] applyCommittedModel failed: {}", e.getMessage());
                            }
                            if (peerNode != null && mWeights != null && mWeights.length > 0) {
                                int broadcastRound = com.hybrid.blockchain.ai.FederatedLearningManager.getInstance().getRoundNumber();
                                peerNode.broadcastFLModel(broadcastRound, mHash, mWeights);
                            }
                        });
                    }
                }
                return new ExecutionResult(0, null, null, transactionEvents);

            case TOKEN_REGISTER:
                if (tx.getFrom() != null) {
                    targetState.debit(tx.getFrom(), tx.getFee());
                    targetState.incrementNonce(tx.getFrom());
                    if (tokenRegistry != null) {
                        chargedIf(chargedTokenFailures(blockIndex), () -> {   // [HC-145]
                            Map<String, Object> metadata = MAPPER.readValue(tx.getData(), Map.class);
                            tokenRegistry.registerToken(targetState,   // [HC-175]
                                (String) metadata.get("tokenId"),
                                (String) metadata.get("name"),
                                (String) metadata.get("symbol"),
                                ((Number) metadata.get("decimals")).intValue(),
                                ((Number) metadata.get("maxSupply")).longValue(),
                                tx.getFrom()
                            );
                        });
                    }
                }
                return new ExecutionResult(0, null, null, transactionEvents);

            case TOKEN_MINT:
                if (tx.getFrom() != null) {
                    targetState.debit(tx.getFrom(), tx.getFee());
                    targetState.incrementNonce(tx.getFrom());
                    if (tokenRegistry != null) {
                        String tokenId = new String(tx.getData(), java.nio.charset.StandardCharsets.UTF_8).trim();
                        chargedIf(chargedTokenFailures(blockIndex),   // [HC-145]
                                () -> tokenRegistry.mintToken(targetState, tokenId, tx.getTo(), tx.getAmount()));   // [HC-175]
                    }
                }
                return new ExecutionResult(0, null, null, transactionEvents);

            case TOKEN_BURN:
                if (tx.getFrom() != null) {
                    targetState.debit(tx.getFrom(), tx.getFee());
                    targetState.incrementNonce(tx.getFrom());
                    if (tokenRegistry != null) {
                        String tokenId = new String(tx.getData(), java.nio.charset.StandardCharsets.UTF_8).trim();
                        chargedIf(chargedTokenFailures(blockIndex),   // [HC-145]
                                () -> tokenRegistry.burnToken(targetState, tokenId, tx.getFrom(), tx.getAmount()));   // [HC-175]
                    }
                }
                return new ExecutionResult(0, null, null, transactionEvents);
            case PRIVATE_TRANSFER:
                // [PHASE-0] FIX-6: Apply ZKP Private Transfer
                if (tx.getFrom() != null) {
                    targetState.debit(tx.getFrom(), tx.getFee());
                    targetState.incrementNonce(tx.getFrom());
                }
                try {
                    com.hybrid.blockchain.privacy.ZKProofSystem.OwnershipProof proof =
                        MAPPER.readValue(tx.getData(), com.hybrid.blockchain.privacy.ZKProofSystem.OwnershipProof.class);
                    targetState.recordNullifier(proof.getNullifier());
                    // Logic to update private commitments would go here in a full implementation.
                } catch (Exception e) {
                    log.error("[ZKP] Failed to apply private transfer: {}", e.getMessage());
                }
                return new ExecutionResult(0, null, null, transactionEvents);

            case EQUIVOCATION_EVIDENCE: {
                // [O-5] jail the validator in the state (state root), then in consensus after acceptance
                com.hybrid.blockchain.consensus.PBFTConsensus.EquivocationEvidence ev = MAPPER.readValue(tx.getData(),
                        com.hybrid.blockchain.consensus.PBFTConsensus.EquivocationEvidence.class);
                if (!(consensus instanceof com.hybrid.blockchain.consensus.PBFTConsensus)
                        || !((com.hybrid.blockchain.consensus.PBFTConsensus) consensus).verifyEvidence(ev))
                    throw new Exception("Invalid equivocation evidence");
                if (targetState.isJailed(ev.validatorId))
                    throw new Exception("Validator already jailed: " + ev.validatorId);
                targetState.debit(tx.getFrom(), tx.getFee());
                targetState.incrementNonce(tx.getFrom());
                targetState.jail(ev.validatorId);
                if (targetState == this.state) {
                    pendingWrites.add(this::syncJailedValidators);
                }
                log.warn("[SLASH] Validator {} jailed by on-chain equivocation evidence (reported by {})",
                        ev.validatorId, tx.getFrom());
                return new ExecutionResult(0, null, null, transactionEvents);
            }

            case TELEMETRY_BATCH:
                // PAPER-IMPL: P1-B — Maftei et al. Sensors 2025, DOI:10.3390/s25092886
                // Decode JSON array of {deviceId, value, timestamp} tuples and run anomaly detection on each
                if (tx.getFrom() != null) {
                    targetState.debit(tx.getFrom(), tx.getFee());
                    targetState.incrementNonce(tx.getFrom());
                }
                try {
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> tuples = MAPPER.readValue(tx.getData(), List.class);
                    // [HC-077] The batch carries NO device signatures, so its readings must not train
                    // the anomaly detector: any sender could otherwise shape the baseline of any device
                    // (and this also ran during simulation and for rejected blocks, mutating a
                    // node-local window). Authenticated TELEMETRY feeds detection after acceptance.
                    int wellFormed = 0;
                    for (Map<String, Object> tuple : tuples) {
                        if (tuple.get("deviceId") instanceof String && tuple.get("value") instanceof Number) wellFormed++;
                    }
                    log.info("[TELEMETRY_BATCH] Gateway {} submitted {} readings ({} well-formed, unauthenticated)",
                            tx.getFrom(), tuples.size(), wellFormed);
                } catch (Exception e) {
                    log.warn("[TELEMETRY_BATCH] Decode error: {}", e.getMessage());
                }
                return new ExecutionResult(0, null, null, transactionEvents);
        }

        return new ExecutionResult(0, null, null, transactionEvents);  // Default return for any unhandled cases
    }

    /**
     * [HC-026] Feeds the telemetry of an ACCEPTED block to the anomaly detector for monitoring.
     * The result is published as an alert event and metric only; it never changes balances,
     * reputation or any other consensus state, so nodes with different detector history still
     * agree on every state root.
     */
    private void runAdvisoryAnomalyDetection(Block block) {
        com.hybrid.blockchain.ai.TelemetryAnomalyDetector detector =
                com.hybrid.blockchain.ai.TelemetryAnomalyDetector.getInstance();
        for (Transaction tx : block.getTransactions()) {
            if (tx.getType() != Transaction.Type.TELEMETRY || tx.getData() == null) continue;
            try {
                byte[] payload = tx.getData();
                try {
                    com.hybrid.blockchain.privacy.ZKProofSystem.OwnershipProof proof =
                            MAPPER.readValue(payload, com.hybrid.blockchain.privacy.ZKProofSystem.OwnershipProof.class);
                    if (proof.getPayload() != null) payload = proof.getPayload();
                } catch (Exception notAProof) { /* raw reading */ }
                String device = tx.getFrom();
                com.hybrid.blockchain.lifecycle.DeviceReading relayed =
                        com.hybrid.blockchain.lifecycle.DeviceReading.parse(tx.getData());
                if (relayed != null) { payload = relayed.payload(); device = relayed.deviceId; }   // [HC-013]
                if (detector.check(device, payload, block.getTimestamp()) > 1) {
                    if (monitor != null) monitor.recordMetric("telemetry.anomalies", 1);
                    if (eventBus != null) {
                        try { eventBus.publish("anomalies", tx); } catch (Exception ignored) { }
                    }
                }
            } catch (Exception e) {
                log.debug("[ANOMALY] advisory check failed for {}: {}", tx.getId(), e.getMessage());
            }
        }
    }

    private void processIoTTransactionWithState(AccountState targetState, Transaction tx, long blockHeight, long timestamp) throws Exception {
        Map<String, Object> data = MAPPER.readValue(tx.getData(), Map.class);
        String action = (String) data.get("action");
        DeviceLifecycleManager lifecycle = targetState.getLifecycleManager();
        handleIoTAction(lifecycle, action, data, tx.getFrom(), timestamp, blockHeight);
    }

    /**
     * [HC-058] True iff the device itself authenticated this reading: a DeviceReading signed with
     * the device's registered key (window checked against the BLOCK timestamp), a PUF ownership
     * proof bound to this transaction, or a transaction sent by the device's own key. A reading
     * merely submitted by the owner or a gateway is not device-authenticated.
     */
    private boolean isDeviceAuthenticated(AccountState st, String deviceId, Transaction tx, byte[] rawData, long blockTimestamp) {
        if (deviceId == null) return false;
        byte[] deviceKey = com.hybrid.blockchain.lifecycle.DeviceReading.registeredKey(st, deviceId);
        if (deviceKey == null) return false;
        com.hybrid.blockchain.lifecycle.DeviceReading reading = com.hybrid.blockchain.lifecycle.DeviceReading.parse(rawData);
        if (reading != null) return reading.verify(st, deviceId, blockTimestamp);
        try {
            com.hybrid.blockchain.privacy.ZKProofSystem.OwnershipProof proof =
                    MAPPER.readValue(rawData, com.hybrid.blockchain.privacy.ZKProofSystem.OwnershipProof.class);
            if (proof != null && proof.getPayload() != null && proof.getProof() != null) {
                return com.hybrid.blockchain.privacy.ZKProofSystem.verifyOwnership(deviceKey, proof)
                        && java.util.Arrays.equals(proof.getChallenge(), com.hybrid.blockchain.privacy.ZKProofSystem
                                .telemetryChallenge(deviceId, tx.getFrom(), tx.getNonce(), proof.getPayload()));
            }
        } catch (Exception ignored) {
            // not a proof envelope
        }
        return Crypto.deriveAddress(deviceKey).equals(tx.getFrom());
    }

    // ── [HC-154] consensus parameters committed by genesis ───────────────────

    /**
     * Digest of every parameter all nodes of a network must share: network id, the validator set
     * (sorted ids and keys), the genesis trusted manufacturers, and every
     * {@code Config.*_ACTIVATION_HEIGHT} (by name, so a new one is included automatically).
     */
    public String consensusParamsDigest() {
        List<byte[]> parts = new ArrayList<>();
        parts.add(java.nio.ByteBuffer.allocate(4).putInt(Config.NETWORK_ID).array());
        java.util.TreeMap<String, String> validators = new java.util.TreeMap<>();
        List<Validator> vs = consensus == null ? null : consensus.getValidators();
        if (vs != null) for (Validator v : vs) validators.put(v.getId(), v.getPublicKey() == null ? "" : HexUtils.encode(v.getPublicKey()));
        for (Map.Entry<String, String> e : validators.entrySet())
            parts.add((e.getKey() + "=" + e.getValue()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        parts.add("manufacturers".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        for (Map.Entry<String, byte[]> m : genesisManufacturers.entrySet())
            parts.add((m.getKey() + "=" + HexUtils.encode(m.getValue())).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        parts.add("activation".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.util.TreeMap<String, Long> heights = new java.util.TreeMap<>();
        for (java.lang.reflect.Field f : Config.class.getFields()) {
            if (f.getName().endsWith("_ACTIVATION_HEIGHT") && f.getType() == long.class
                    && java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                try { heights.put(f.getName(), f.getLong(null)); } catch (IllegalAccessException ignored) { }
            }
        }
        for (Map.Entry<String, Long> h : heights.entrySet())
            parts.add((h.getKey() + "=" + h.getValue()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        // [HC-191] nodes with another term length elect other leaders
        parts.add(("LEADER_TERM_BLOCKS=" + Config.LEADER_TERM_BLOCKS).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return Crypto.bytesToHex(Crypto.hashWithDomain("HYBRIDCHAIN-GENESIS-PARAMS-v1", parts.toArray(new byte[0][])));
    }

    /** [HC-154] The genesis block hash of this node's store (null for a store that predates it). */
    public String getGenesisHash() {
        Object h = storage.getMeta("genesisHash");
        return h instanceof String ? (String) h : null;
    }

    // ── [HC-145] charged failures for token transactions ─────────────────────
    // A token transaction that passed validation but failed in execution (the second of two
    // transfers exceeding the balance, a mint over the cap, a REGISTER with malformed metadata) was
    // dropped from the block: free for its sender, while the leader paid a full re-simulation of the
    // block for each one. Its fee and nonce are now charged and it is included with a FAILED receipt.
    // Only for operations that change nothing before they fail (every token operation checks first),
    // so the charged state is exactly "fee and nonce". IOT_MANAGEMENT can change lifecycle state
    // before an action fails: its device is checkpointed and restored (CHARGED_IOT_FAILURE_ACTIVATION_HEIGHT).

    private interface StateAction {
        void run() throws Exception;
    }

    /**
     * [HC-176] The block state root: the account-state root, combined with the UTXO set's canonical
     * hash once the set is non-empty (UTXO_LEDGER_ACTIVATION_HEIGHT). An empty set leaves the root
     * unchanged, so existing chains keep their roots; a UTXO divergence used to go unnoticed per block.
     */
    public static String stateRoot(AccountState s, UTXOSet u) {
        String root = s.calculateStateRoot();
        if (u == null || u.isEmpty() || s.getBlockHeight() < Config.UTXO_LEDGER_ACTIVATION_HEIGHT) return root;
        return Crypto.bytesToHex(Crypto.hashWithDomain("HC-STATE-ROOT-UTXO-v1", Crypto.hexToBytes(root), u.canonicalHash()));
    }

    /** [HC-176] Whether the next block is past UTXO_LEDGER_ACTIVATION_HEIGHT. */
    private boolean utxoLedgerActive() {
        long next = chain.isEmpty() ? 0 : getHeight() + 1;
        return next >= Config.UTXO_LEDGER_ACTIVATION_HEIGHT;
    }

    /** [HC-145] base fee + FEE_PER_KIB per started KiB of data beyond FREE_DATA_BYTES. */
    public static long minimumFee(long baseFee, int dataBytes) {
        long extra = Math.max(0, dataBytes - Config.FREE_DATA_BYTES);
        return Math.addExact(baseFee, Math.multiplyExact((extra + 1023) / 1024, Config.FEE_PER_KIB));
    }

    /** The device an IOT_MANAGEMENT transaction acts on, or null if its data does not name one. */
    private static String iotDeviceId(Transaction tx) {
        try {
            Object id = MAPPER.readValue(tx.getData(), Map.class).get("deviceId");
            return id instanceof String ? (String) id : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean chargedTokenFailures(long blockIndex) {
        return blockIndex >= Config.CHARGED_TOKEN_FAILURE_ACTIVATION_HEIGHT;
    }

    private static void charged(StateAction action) throws ChargedFailureException {
        try {
            action.run();
        } catch (ChargedFailureException e) {
            throw e;
        } catch (Exception e) {
            throw new ChargedFailureException(e.getMessage(), e);
        }
    }

    private static void chargedIf(boolean active, StateAction action) throws Exception {
        if (active) charged(action);
        else action.run();
    }

    /** [O-5] Mirrors the on-chain jail set into the consensus engine. */
    public void syncJailedValidators() {
        if (consensus instanceof com.hybrid.blockchain.consensus.PBFTConsensus) {
            ((com.hybrid.blockchain.consensus.PBFTConsensus) consensus).setJailedValidators(state.getJailedValidators());
        }
    }

    /** [HC-168] The IoT management actions a transaction may carry. */
    static final java.util.Set<String> IOT_ACTIONS = java.util.Set.of(
            "PROVISION", "ACTIVATE", "SUSPEND", "RESUME", "REVOKE", "DECOMMISSION", "UPDATE_FIRMWARE");

    private void handleIoTAction(DeviceLifecycleManager lifecycle, String action, Map<String, Object> data, String from, long timestamp, long blockHeight) throws Exception {
        switch (action) {
            case "PROVISION":
                String sig = (String) (data.containsKey("manufacturerSignature") ? data.get("manufacturerSignature") : data.get("signature"));
                boolean enablePUF = data.containsKey("pufEnabled") ? (Boolean) data.get("pufEnabled") : true;
                lifecycle.provisionDevice((String) data.get("deviceId"), (String) data.get("manufacturer"), (String) data.get("model"), HexUtils.decode((String) data.get("devicePublicKey")), HexUtils.decode(sig), enablePUF);
                break;
            case "ACTIVATE":
                // [HC-047] sender must be the owner; device must sign its consent with its attested key
                lifecycle.activateDevice((String) data.get("deviceId"), (String) data.get("owner"),
                        HexUtils.decode((String) data.get("devicePublicKey")), timestamp, from,
                        data.get("activationSignature") == null ? null : HexUtils.decode((String) data.get("activationSignature")));
                break;
            case "SUSPEND":
                lifecycle.suspendDevice((String) data.get("deviceId"), from, (String) data.get("reason"));
                break;
            case "RESUME":
                lifecycle.resumeDevice((String) data.get("deviceId"), from);
                break;
            case "REVOKE":
                lifecycle.revokeDevice((String) data.get("deviceId"), from, (String) data.get("reason"));
                break;
            case "DECOMMISSION":
                // [HC-168] decommissionDevice existed but no transaction could reach it
                if (blockHeight >= Config.IOT_DECOMMISSION_ACTIVATION_HEIGHT)
                    lifecycle.decommissionDevice((String) data.get("deviceId"), from);
                break;
            case "UPDATE_FIRMWARE":
                // [HC-074] optional manufacturer signature over firmwareDigest -> VERIFIED
                lifecycle.updateFirmwareSigned((String) data.get("deviceId"), (String) data.get("version"),
                        HexUtils.decode((String) data.get("hash")), from,
                        data.get("manufacturerSignature") == null ? null : HexUtils.decode((String) data.get("manufacturerSignature")));
                break;
        }
    }

    private static double[] convertToDoubleArray(Object raw) {
        if (raw == null) return null;
        if (raw instanceof double[]) return Arrays.copyOf((double[]) raw, ((double[]) raw).length);
        if (!(raw instanceof List<?>)) return null;

        List<?> values = (List<?>) raw;
        double[] out = new double[values.size()];
        for (int i = 0; i < values.size(); i++) {
            Object value = values.get(i);
            if (!(value instanceof Number)) return null;
            out[i] = ((Number) value).doubleValue();
        }
        return out;
    }

    // Expose chain height for convenience
    public int getHeight() {
        Block latest = getLatestBlock();
        return latest != null ? (int)latest.getIndex() : 0;
    }

    public int getDifficulty() {
        return difficulty;
    }

    public void recalculateStateRoot() {
        Block latest = getLatestBlock();
        if (latest != null) {
                    latest.setStateRoot(stateRoot(state, utxo));
        }
    }

    private String calculateTxRoot(List<Transaction> transactions) {
        if (transactions == null || transactions.isEmpty()) {
            return Crypto.bytesToHex(new byte[32]);
        }
        List<byte[]> leaves = new ArrayList<>();
        for (Transaction tx : transactions) {
            if (tx == null) {
                return "";
            }
            leaves.add(Crypto.hash(tx.serializeCanonical()));
        }
        return Crypto.bytesToHex(MerkleTree.computeRoot(leaves));
    }

    /**
     * [HC-034] Immutable snapshot taken under the read lock. It used to return the live list, which
     * REST handlers iterated without the lock while applyBlock/revertTip mutated it
     * (ConcurrentModificationException, torn reads).
     */
    public List<Block> getChain() {
        lock.readLock().lock();
        try {
            return List.copyOf(chain);
        } finally {
            lock.readLock().unlock();
        }
    }

    /** Test hook: append a block to the in-memory chain without validation (package-private). */
    void appendForTest(Block b) {
        lock.writeLock().lock();
        try {
            chain.add(b);
        } finally {
            lock.writeLock().unlock();
        }
    }

    public Storage getStorage() {
        return storage;
    }

    @SuppressWarnings("unchecked")
    public <T extends Consensus> T getConsensus() {
        return (T) consensus;
    }

    protected void pruneBlock(Block block) {
        // default: do nothing
    }

    // Blockchain.java
    public AccountState getState() {
        return state;
    }

    public Mempool getMempool() {
        return mempool;
    }

    public AccountState getAccountState() {
        return state;
    }


    public UTXOSet getUTXOSet() {
        return utxo;
    }

    public HardwareManager getHardwareManager() {
        return hardwareManager;
    }



    public Transaction deserializeTransaction(byte[] payload) throws Exception {
        return MAPPER.readValue(payload, Transaction.class);
    }

    public Block deserializeBlock(byte[] payload) throws Exception {
        return MAPPER.readValue(payload, Block.class);
    }

    public byte[] serializeTransaction(Transaction tx) {
        try {
            return MAPPER.writeValueAsBytes(tx);
        } catch (Exception e) {
            throw new RuntimeException("Serialization failed", e);
        }
    }

    public byte[] serializeBlock(Block block) {
        try {
            return MAPPER.writeValueAsBytes(block);
        } catch (Exception e) {
            throw new RuntimeException("Serialization failed", e);
        }
    }

    public boolean isWasm(byte[] data) {
        // WASM magic bytes: \0asm (0x00 0x61 0x73 0x6D)
        return data != null && data.length >= 4 &&
               data[0] == 0x00 && data[1] == 0x61 && data[2] == 0x73 && data[3] == 0x6D;
    }

    /**
     * Pre-validates an incoming peer block before calling {@link #applyBlock(Block)}.
     * Checks structural integrity without requiring full state replay.
     *
     * @param block the block to validate
     * @throws BlockValidationException if the block fails pre-validation
     */
    public void validateBlock(Block block) throws BlockValidationException {
        if (block == null)
            throw new BlockValidationException("Block is null", "null", -1);
        if (block.getHash() == null || block.getHash().isEmpty())
            throw new BlockValidationException("Block has no hash", "null", block.getIndex());

        if (!calculateTxRoot(block.getTransactions()).equals(block.getTxRoot()))
            throw new BlockValidationException("Invalid tx root", block.getHash(), block.getIndex());

        if (!block.getHash().equals(block.calculateHash()))
            throw new BlockValidationException("Block hash mismatch", block.getHash(), block.getIndex());
        if (block.getValidatorId() == null)
            throw new BlockValidationException("Block has no validatorId", block.getHash(), block.getIndex());
        if (!consensus.isValidator(block.getValidatorId()))
            throw new BlockValidationException("Unknown validator: " + block.getValidatorId(), block.getHash(), block.getIndex());
        if (block.getSignature() == null)
            throw new BlockValidationException("Block has no signature", block.getHash(), block.getIndex());
        // [HC-065] the signature used to be checked only for PRESENCE here, and this is the only
        // check a proposal gets before validators PREPARE-vote on it
        Validator proposer = consensus.getValidators().stream()
                .filter(v -> v.getId().equals(block.getValidatorId())).findFirst().orElse(null);
        boolean signed;
        try {
            signed = proposer != null && consensus.verifyProposerSignature(block, proposer);
        } catch (Exception e) {
            signed = false;
        }
        if (!signed)
            throw new BlockValidationException("Invalid proposer signature", block.getHash(), block.getIndex());
        lock.readLock().lock();
        try {
            Block latest = getLatestBlock();
            if (block.getIndex() != latest.getIndex() + 1)
                throw new BlockValidationException("Block height mismatch: expected "
                        + (latest.getIndex() + 1) + " got " + block.getIndex(), block.getHash(), block.getIndex());
            if (!block.getPrevHash().equals(latest.getHash()))
                throw new BlockValidationException("Block prevHash does not chain to tip", block.getHash(), block.getIndex());
        } finally {
            lock.readLock().unlock();
        }
        if (block.getTimestamp() > System.currentTimeMillis() + Config.MAX_TIMESTAMP_DRIFT)
            throw new BlockValidationException("Block timestamp too far in future", block.getHash(), block.getIndex());

        if (block.getTransactions() != null && block.getIndex() >= Config.SENDERLESS_MINT_ONLY_ACTIVATION_HEIGHT) {
            // [HC-141] structural supply rules, checked before any vote: the only sender-less
            // transaction is one MINT, paid to the proposer (HC-016)
            int mints = 0;
            for (Transaction tx : block.getTransactions()) {
                if (tx.getType() == Transaction.Type.MINT) {
                    mints++;
                    if (tx.getFrom() != null || !block.getValidatorId().equals(tx.getTo()))
                        throw new BlockValidationException("MINT must be sender-less and pay the proposer", block.getHash(), block.getIndex());
                } else if (tx.getFrom() == null) {
                    throw new BlockValidationException("[HC-141] Only a MINT may have no sender: " + tx.getType(), block.getHash(), block.getIndex());
                }
            }
            if (mints > 1)
                throw new BlockValidationException("At most one MINT per block, got " + mints, block.getHash(), block.getIndex());
        }

        if (block.getTransactions() != null) {
            int currentBlockSize = 0;
            for (Transaction tx : block.getTransactions()) {
                currentBlockSize += serializeTransaction(tx).length;
            }
            if (currentBlockSize > Config.MAX_BLOCK_SIZE) {
                throw new BlockValidationException("Block size " + currentBlockSize + " exceeds limit " + Config.MAX_BLOCK_SIZE, block.getHash(), block.getIndex());
            }
        }
    }

    /**
     * Returns the total base fee currently required for new transactions.
     *
     * @return current base fee
     */
    public long getCurrentBaseFee() {
        return feeMarket.getCurrentBaseFee(storage);
    }

    public void shutdown() throws IOException {
        if (consensus instanceof PBFTConsensus) {
            ((PBFTConsensus) consensus).shutdown();
        }
        if (storage != null) {
            storage.close();
        }
    }
}
