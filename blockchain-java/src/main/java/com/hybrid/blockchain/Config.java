package com.hybrid.blockchain;

/**
 * Central configuration constants for HybridChain.
 * All values are read from environment variables or system properties at startup.
 * No defaults contain secrets.
 */
public final class Config {

    // ─── Core Chain Parameters ────────────────────────────────────────────────
    public static final int INITIAL_DIFFICULTY = 4;
    public static final int DIFFICULTY_ADJUSTMENT_INTERVAL = 10;
    // [HC-086] final: network parameters change only through a protocol upgrade, never per node
    public static final long TARGET_BLOCK_TIME_MS = 60000; // 1 min target
    public static final int MAX_TRANSACTIONS_PER_BLOCK = 2000;
    public static final int MAX_BLOCK_SIZE = 2 * 1024 * 1024; // 2 MB
    /** Legacy constant kept for backward compatibility; prefer Tokenomics.INITIAL_REWARD. */
    public static final long MINER_REWARD = 50;
    public static final long MINING_BATCH_LIMIT = 500_000;
    public static final double MIN_TRANSACTION_AMOUNT = 0.0001;
    public static final int MEMPOOL_LIMIT = 10_000;
    public static final int SIGNATURE_LENGTH = 128;
    public static final String HASH_ALGO = "SHA-256";
    public static final String KEY_ALGO = "EC";
    public static final String EC_CURVE = "secp256k1";
    public static final boolean PRETTY_JSON = true;
    public static final boolean STRICT_JSON = true;
    public static final boolean ENABLE_SMART_CONTRACTS = true;
    public static final long CONTRACT_EXECUTION_LIMIT = 10_000;
    public static final int MAX_CONTRACT_SIZE = 32 * 1024;
    /** Test-only switch: node code never writes it, and start-up refuses it in a production profile. */
    public static boolean BYPASS_CONTRACT_AUDIT = false;

    // ─── Fee Market Prediction ────────────────────────────────────────────────
    // FIX 3: Gate FeeMarket.recordFeeDataPoint() so tests can reset history cleanly.
    /** When true, fee data points are recorded after each block for fee prediction. */
    public static final boolean FEE_HISTORY_ENABLED = getBooleanEnv("FEE_HISTORY_ENABLED", true);

    // ─── Quantum Security ─────────────────────────────────────────────────────
    /**
     * [HC-156] No longer changes transaction validity: an ML-DSA signature on an "hb" transaction
     * was checked against a key the transaction itself carried, so it protected nothing. Post-quantum
     * accounts are "hq" addresses (both keys bound, both signatures always required). Still compared
     * in the P2P handshake (HC-008), so a network keeps one value.
     */
    public static final boolean REQUIRE_QUANTUM_SIG = getBooleanEnv("REQUIRE_QUANTUM_SIG", true);

    /**
     * [HC-079] First block height at which transactions FROM hybrid ("hq") addresses are valid.
     * Consensus rule: every validator must run code that knows hq addresses before this height.
     * 0 = active from genesis (new networks); a running network must set an agreed future height.
     * NOTE: for classical "hb" accounts the ML-DSA signature required by REQUIRE_QUANTUM_SIG is NOT
     * bound to the account and gives no post-quantum protection; only hq accounts are bound.
     */
    public static final long HYBRID_ADDRESS_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-090] From this height the state root is v2: the identity registry, device registry,
     * nullifiers and jail list are hashed as {@link CanonicalEncoding} bytes instead of Jackson
     * JSON text, so a JSON library upgrade cannot change roots. 0 = every new network uses v2.
     * An existing network sets the height of a coordinated upgrade (docs/design/PROTOCOL_UPGRADES.md).
     */
    public static final long STATE_ROOT_V2_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-091] From this height the proposer signs Block.signingDigest() (domain-separated, covers
     * the proposer id) instead of the bare block hash. 0 = every new network.
     */
    public static final long BLOCK_SIG_V2_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-097] From this height a device reading replaces the contract-visible sensor value only if
     * it is newer than the one held, and the reading time is part of state root v2. 0 = every new network.
     */
    public static final long READING_ORDER_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-098] From this height WASM contracts with float or SIMD types/instructions are refused at
     * deployment and execution (non-deterministic NaN bits across CPUs). 0 = every new network.
     */
    public static final long WASM_FLOAT_BAN_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-102] From this height a quorum is q votes for one hash in ONE view, live and in commit
     * certificates and prepared proofs (signatures from different views no longer combine). 0 = every new network.
     */
    public static final long QUORUM_SAME_VIEW_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-111] From this height a device-signed DeviceReading relayed by a gateway is accepted for a
     * PUF-enabled device too (the PUF ownership proof becomes an alternative, not a gate). Before,
     * every PUF device (PROVISION's default) rejected relayed readings. 0 = every new network.
     */
    public static final long PUF_RELAY_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-141] From this height the only transaction without a sender is the block's single MINT.
     * Before, an unsigned sender-less ACCOUNT (or CONTRACT, IOT_MANAGEMENT, FEDERATED_*) transaction
     * inside a block was accepted, and an ACCOUNT one credited any amount. 0 = every new network.
     */
    public static final long SENDERLESS_MINT_ONLY_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-142] From this height a CONTRACT call must target an address that holds code (the
     * transaction data is never run as code at an ordinary account, which let anyone spend that
     * account's balance), and the call's amount moves from the sender to the contract with the
     * execution (undone on revert). 0 = every new network.
     */
    public static final long CONTRACT_CALL_RULES_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-149, HC-150] From this height the bytecode VM refuses negative CALL gas and value,
     * computes gas in long, checks memory ranges without overflow and bounds CALL nesting at
     * Interpreter.MAX_CALL_DEPTH. Below it the legacy (exploitable) rules apply, so an old chain
     * replays unchanged. 0 = every new network.
     */
    public static final long VM_SAFETY_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-123, HC-124] From this height (the height a view change resumes at) a VIEW_CHANGE signs
     * its prepared proof (height, hash, view), a VIEW_CHANGE with an invalid proof is rejected, and a
     * new view resumes at the (f+1)-th highest reported lastSeq + 1 instead of the maximum, so f
     * Byzantine reports cannot skip a prepared block. 0 = every new network.
     */
    public static final long VIEW_CHANGE_V2_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-175] From this height the token registry (id, metadata, owner, cap, minted supply) is part
     * of the state root once it is non-empty. It used to be node-local storage outside the root, so
     * forks, rejected blocks, checkpoint starts and new nodes disagreed on it. 0 = every new network.
     */
    public static final long TOKEN_STATE_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-129] From this height PBFT votes (by their height), proposer block signatures and
     * checkpoint signatures cover {@link #NETWORK_ID}: two networks sharing validator keys (test and
     * production) no longer accept each other's signed votes, blocks or checkpoints. Transactions
     * already carried and checked their networkId. 0 = every new network.
     */
    public static final long CHAIN_ID_SIG_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-151] From this height: BALANCE of an unknown address key is 0 (no scan over every account,
     * no fallback to the contract's own balance); a CALL's value moves inside the child's state, so a
     * failed child takes it back; a successful child's events are kept and the child gets its call
     * input as the start of its memory; RETURN and REVERT pay 3 gas per 32-byte word copied.
     * 0 = every new network.
     */
    public static final long VM_V2_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-171, HC-172] From this height a contract deployment must satisfy {@link ContractCodeRules}
     * (bytecode that decodes; WASM that parses, is deterministic, has a bounded call graph and bounded
     * memory and tables) instead of the heuristic SmartContractAuditor, which now only advises.
     * BYPASS_CONTRACT_AUDIT has no effect on these rules. 0 = every new network.
     */
    public static final long CONTRACT_RULES_V2_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-145] From this height a TOKEN_REGISTER/MINT/BURN/TRANSFER that fails in execution is a
     * charged failure (fee and nonce paid, FAILED receipt, included) instead of being dropped from
     * the block for free. 0 = every new network.
     */
    public static final long CHARGED_TOKEN_FAILURE_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-145] From this height an IOT_MANAGEMENT action that fails in execution is a charged failure:
     * its changes to the device are undone, fee and nonce stay paid, FAILED receipt. 0 = new networks.
     */
    public static final long CHARGED_IOT_FAILURE_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-145] From this height the minimum fee grows with the data a transaction carries: base fee +
     * FEE_PER_KIB for every started KiB of data beyond FREE_DATA_BYTES. A 64 KiB payload paid the same
     * flat fee as a 200-byte one. Protocol constants (they decide validity). 0 = new networks.
     */
    public static final long SIZE_FEE_ACTIVATION_HEIGHT = 0L;
    public static final int FREE_DATA_BYTES = 1024;
    public static final long FEE_PER_KIB = 1L;

    /** [HC-168] From this height an IOT_MANAGEMENT DECOMMISSION action executes (it was a no-op). 0 = new networks. */
    public static final long IOT_DECOMMISSION_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-168] From this height the manufacturer attestation signs DeviceLifecycleManager.attestationDigest
     * (domain, NETWORK_ID, deviceId, manufacturer, model, device key, pufEnabled, length-prefixed), not
     * hash(deviceId || manufacturer || model || key): that left pufEnabled unsigned, was replayable on
     * another network, and the concatenation was ambiguous. The manufacturer may revoke a device that
     * is still PROVISIONING (it has no owner, so nobody could). 0 = new networks.
     */
    public static final long ATTESTATION_V2_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-176] From this height the UTXO ledger is usable and verified: UTXO_DEPOSIT moves native
     * balance into outputs, a UTXO spend may withdraw (to + amount) into an account and must spend
     * its inputs exactly (outputs + withdrawal + fee), and a non-empty UTXO set joins the block state
     * root (Blockchain.stateRoot). Before, no path created a first output and the set was outside
     * the root (checkpoints only). 0 = new networks.
     */
    public static final long UTXO_LEDGER_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-191] From this height the leader rotates every {@link #LEADER_TERM_BLOCKS} blocks inside
     * a view: leader(v, h) = eligible[(v + floor(h / T)) mod n]. Before, the leader changed only on
     * a view change: in the 2026-11-25 harness run one validator led 47 of 53 blocks, took 47 of 53
     * rewards, and could have censored for as long as it liked. 0 = new networks.
     */
    public static final long LEADER_ROTATION_ACTIVATION_HEIGHT = 0L;

    /**
     * [HC-191] Blocks per leader term T (protocol constant, committed by genesis). Chosen to minimise
     * the expected extra delay per transaction:
     * <pre>
     *   J(T) = c*S^2 / (2 n T)   +   b*T / (2 n)
     *          crashed leaders       censoring leaders
     * </pre>
     * S = view-change timeout / block time = (2*60 + 15) / 60 = 2.25 blocks: a crashed leader's term
     * stalls the chain S blocks once per round of n terms, and a transaction arriving in the stall
     * waits S/2 on average. b Byzantine leaders can each hold a transaction back for the rest of their
     * term (T/2 on average). dJ/dT = 0 gives T* = S * sqrt(c / b); with as many crashed as Byzantine
     * leaders (c = b, the PBFT design point f), T* = S = 2.25, and J(2) < J(3) < J(1). Independent
     * of n. Re-derive if the block time or the view-change timeout changes.
     */
    public static final int LEADER_TERM_BLOCKS = 2;

    /**
     * [O-6] Protocol constant (not an environment flag: a per-node setting would change validity).
     * PRIVATE_TRANSFER moves no value, so it is rejected. Consensus rule: a chain that already
     * contains PRIVATE_TRANSFER transactions cannot be replayed by nodes with this rule.
     */
    public static final boolean PRIVATE_TRANSFER_DISABLED = true;

    // ─── Fee Market (EIP-1559 style) ─────────────────────────────────────────
    /** Starting base fee in smallest token units. */
    public static final long BASE_FEE_INITIAL = 0L;
    /** Denominator for max base-fee change per block (12.5% = 1/8). */
    public static final long BASE_FEE_MAX_CHANGE_DENOMINATOR = 8L;
    /** Target transaction count per block (half of maximum). */
    public static final int TARGET_GAS_PER_BLOCK = MAX_TRANSACTIONS_PER_BLOCK / 2;

    // ─── Convenience aliases used by tests ───────────────────────────────────
    /** Maximum gas (transactions) allowed in a block — alias for MAX_TRANSACTIONS_PER_BLOCK. */
    public static final int MAX_BLOCK_GAS = MAX_TRANSACTIONS_PER_BLOCK;
    /** Target gas (transactions) per block — alias for TARGET_GAS_PER_BLOCK. */
    public static final int TARGET_BLOCK_GAS = TARGET_GAS_PER_BLOCK;
    /** Maximum allowed timestamp drift in ms — alias for MAX_TIMESTAMP_DRIFT. */
    public static final long MAX_TIMESTAMP_DRIFT_MS = 15000; // alias

    // ─── Network & P2P ───────────────────────────────────────────────────────
    public static final int P2P_PORT = getIntEnv("P2P_PORT", 6001);
    /** [HC-009] REST API port, now actually used (default 8080 = the documented port). */
    public static final int API_PORT = getIntEnv("API_PORT", 8080);
    public static final long PEER_HEARTBEAT_INTERVAL_MS = 3000;
    public static final int MAX_PEERS = 50;
    public static final long MAX_TIMESTAMP_DRIFT = 15000; // 15 sec
    public static final long MAX_NONCE_ATTEMPTS = Long.MAX_VALUE / 2;
    public static final int NETWORK_ID = getIntEnv("NETWORK_ID", 101);
    /**
     * [HC-020] Genesis timestamp: part of the genesis block hash, so it must be identical on every
     * node. Fixed protocol constant (2026-01-01T00:00:00Z), deliberately NOT read from the
     * environment — a per-node value would give each node its own chain.
     */
    public static final long GENESIS_TIMESTAMP = 1_767_225_600_000L;
    /**
     * [HC-031] Number of most recent per-block state snapshots kept on disk. revertTip needs only
     * the parent's; older ones were never deleted and grew storage by a full state copy per block.
     */
    public static final int SNAPSHOT_RETENTION = 16;
    public static final String PROTOCOL_VERSION = getEnv("PROTOCOL_VERSION", "1.0.0");
    public static final int MAX_FL_MODEL_BYTES = 10 * 1024 * 1024; // 10MB
    public static final int MIN_FL_CONTRIBUTORS = getIntEnv("MIN_FL_CONTRIBUTORS", 3);

    /**
     * [HC-163] Comma-separated addresses of reverse proxies whose X-Forwarded-For header is trusted.
     * Empty by default: the header used to be taken from ANY client, so a fresh random value per
     * request defeated the per-IP rate limit.
     */
    public static final java.util.Set<String> TRUSTED_PROXIES = java.util.Set.of(
            java.util.Arrays.stream(getEnv("TRUSTED_PROXIES", "").split(","))
                    .map(String::trim).filter(x -> !x.isEmpty()).toArray(String[]::new));
    /** Privacy budget for DP-Enhanced Federated Learning. Lower = more privacy. */
    public static final double FEDERATED_DP_EPSILON = 1.0;

    // ─── Node Identity ────────────────────────────────────────────────────────
    public static final String NODE_NAME = getEnv("NODE_NAME", "HybridJavaNode");
    public static String NODE_ID = getEnv("NODE_ID", "node-" + System.currentTimeMillis());
    public static final boolean IS_SEED = getBooleanEnv("IS_SEED", false);
    public static final String SEED_PEER = getEnv("SEED_PEER", null);
    /**
     * [HC-139] The host other nodes should dial to reach this one (DNS name or IP). It is announced in
     * a record signed with the node key, and only such self-signed records are accepted from third
     * parties. Unset: other nodes learn this node's address only from a direct connection.
     */
    public static final String P2P_ADVERTISED_HOST = getEnv("P2P_ADVERTISED_HOST", null);
    public static final String STORAGE_PATH = getEnv("STORAGE_PATH", "./data");
    public static final boolean PRINT_STATS = true;

    // ─── Node Roles ───────────────────────────────────────────────────────────
    /**
     * Defines the operational role of this node in the network.
     * <ul>
     *   <li>VALIDATOR: participates in PBFT and proposes blocks</li>
     *   <li>OBSERVER: applies blocks, full state, never votes</li>
     *   <li>GATEWAY: accepts IoT submissions via MQTT/CoAP, relays to validators</li>
     *   <li>LIGHT: stores only block headers, verifies Merkle proofs</li>
     * </ul>
     */
    public enum NodeRole { VALIDATOR, OBSERVER, GATEWAY, LIGHT }

    /** The role this node operates in, configured via the NODE_ROLE environment variable. */
    public static final NodeRole NODE_ROLE = parseNodeRole(getEnv("NODE_ROLE", "OBSERVER"));

    /** UDP port for the CoAP server; only active when NODE_ROLE=GATEWAY. */
    public static final int COAP_PORT = getIntEnv("COAP_PORT", 5683);

    public static final int MAX_NONCE_GAP = 100;   // [HC-086] final

    // ─── Storage Encryption ───────────────────────────────────────────────────
    public static final byte[] STORAGE_AES_KEY;
    static {
        // [PHASE-0] FIX-9: Production Guard
        if (BYPASS_CONTRACT_AUDIT && isProductionProfile()) {
            throw new RuntimeException("BYPASS_CONTRACT_AUDIT cannot be true in production");
        }

        String keyEnv = System.getProperty("STORAGE_AES_KEY");
        if (keyEnv == null || keyEnv.isEmpty()) {
            keyEnv = System.getenv("STORAGE_AES_KEY");
        }
        if (keyEnv != null && !keyEnv.isEmpty()) {
            byte[] k = HexUtils.decode(keyEnv.trim());
            // [O-3] a key that was ever published (git history, docs, scripts) is refused
            if (!getBooleanEnv("DEBUG", false) && com.hybrid.blockchain.security.CompromisedKeys.isCompromisedSecret(k))
                throw new RuntimeException("STORAGE_AES_KEY is a publicly known key; generate a new one (docs/KEY_ROTATION.md)");
            STORAGE_AES_KEY = k;
        } else {
            // Check debug mode dynamically for initialization
            if (getBooleanEnv("DEBUG", false)) {
                STORAGE_AES_KEY = HexUtils.decode("00112233445566778899aabbccddeeff");
            } else {
                throw new RuntimeException("STORAGE_AES_KEY must be set in production mode!");
            }
        }
    }

    /**
     * [HC-003] Seed of the network-wide mTLS certificate authority (hex, env/property
     * NETWORK_CA_SEED, at least 32 bytes). It used to be STORAGE_AES_KEY, which forced every node
     * to share its disk-encryption key and let anyone holding that key mint node certificates.
     * Every node of one network sets the SAME value; it must differ from STORAGE_AES_KEY.
     * In DEBUG a fixed development seed is used.
     */
    public static byte[] requireNetworkCaSeed() {
        String hex = getEnv("NETWORK_CA_SEED", null);
        byte[] seed;
        if (hex != null && !hex.isBlank()) {
            seed = HexUtils.decode(hex.trim());
        } else if (getBooleanEnv("DEBUG", false)) {
            seed = Crypto.hash("hybridchain-DEVELOPMENT-ONLY-network-ca-seed".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } else {
            throw new IllegalStateException("NETWORK_CA_SEED must be set (hex, >= 32 bytes, same on every node, "
                    + "different from STORAGE_AES_KEY)");
        }
        if (seed.length < 32)
            throw new IllegalStateException("NETWORK_CA_SEED must be at least 32 bytes (64 hex chars)");
        if (STORAGE_AES_KEY != null && java.util.Arrays.equals(seed, STORAGE_AES_KEY))
            throw new IllegalStateException("NETWORK_CA_SEED must not equal STORAGE_AES_KEY");
        if (!getBooleanEnv("DEBUG", false) && com.hybrid.blockchain.security.CompromisedKeys.isCompromisedSecret(seed))
            throw new IllegalStateException("NETWORK_CA_SEED is publicly known; generate a new one (docs/KEY_ROTATION.md)");   // [O-3]
        return seed;
    }

    /**
     * [HC-107] The genesis manufacturer trust list, from env/property TRUSTED_MANUFACTURERS:
     * {@code id:compressedPublicKeyHex[;id:key...]}. Device PROVISION requires the attestation of a
     * trusted manufacturer, and before this nothing ever added one, so no device could be
     * registered on a live network. The list becomes part of the genesis state (and so of the
     * genesis hash): every node of a network must set the same value. Changing it later needs a
     * consensus-ordered mechanism (governance), not this variable.
     */
    public static java.util.Map<String, byte[]> genesisManufacturers() {
        return parseManufacturers(getEnv("TRUSTED_MANUFACTURERS", ""));
    }

    /** Parses {@code id:keyHex;...}; a malformed entry stops the node instead of being skipped. */
    public static java.util.Map<String, byte[]> parseManufacturers(String spec) {
        java.util.Map<String, byte[]> out = new java.util.TreeMap<>();
        if (spec == null || spec.isBlank()) return out;
        for (String entry : spec.split(";")) {
            if (entry.isBlank()) continue;
            int colon = entry.indexOf(':');
            String id = colon > 0 ? entry.substring(0, colon).trim() : "";
            byte[] key;
            try {
                key = colon > 0 ? HexUtils.decode(entry.substring(colon + 1).trim()) : null;
            } catch (Exception e) {
                key = null;
            }
            if (id.isEmpty() || key == null || key.length != 33 || (key[0] != 2 && key[0] != 3) || out.containsKey(id))
                throw new IllegalStateException("TRUSTED_MANUFACTURERS: malformed or duplicate entry '" + entry.trim()
                        + "' (expected id:<33-byte compressed secp256k1 public key, hex>)");
            out.put(id, key);
        }
        return out;
    }

    // ─── Helpers ─────────────────────────────────────────────────────────────

    private static String getEnv(String name, String def) {
        String val = System.getProperty(name);
        if (val == null) val = System.getenv(name);
        return val != null ? val : def;
    }

    // [HC-165] a malformed setting stops the node with a clear error. Every helper used to fall back
    // to the default on a parse error, so NETWORK_ID=1O1 (a letter O) silently gave 101, the shared
    // default, and NODE_ROLE=gatway silently made the node an OBSERVER.
    private static int getIntEnv(String name, int def) {
        String val = System.getProperty(name);
        if (val == null) val = System.getenv(name);
        if (val == null || val.isBlank()) return def;
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("[HC-165] " + name + "=" + val + " is not an integer");
        }
    }

    private static boolean getBooleanEnv(String name, boolean def) {
        String val = System.getProperty(name);
        if (val == null) val = System.getenv(name);
        if (val == null || val.isBlank()) return def;
        String v = val.trim();
        if ("true".equalsIgnoreCase(v) || "1".equals(v) || "yes".equalsIgnoreCase(v)) return true;
        if ("false".equalsIgnoreCase(v) || "0".equals(v) || "no".equalsIgnoreCase(v)) return false;
        throw new IllegalStateException("[HC-165] " + name + "=" + val + " is not a boolean (true/false)");
    }

    private static NodeRole parseNodeRole(String val) {
        if (val == null || val.isBlank()) return NodeRole.OBSERVER;
        try {
            return NodeRole.valueOf(val.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("[HC-165] NODE_ROLE=" + val + " is not one of "
                    + java.util.Arrays.toString(NodeRole.values()));
        }
    }

    /**
     * Returns the node's secp256k1 private key from the NODE_PRIVATE_KEY environment variable.
     *
     * @return the private key as BigInteger
     * @throws RuntimeException if the key is not set in non-debug mode
     */
    public static java.math.BigInteger getNodePrivateKey() {
        String keyHex = System.getProperty("NODE_PRIVATE_KEY");
        if (keyHex == null) keyHex = System.getenv("NODE_PRIVATE_KEY");

        if (keyHex == null || keyHex.isEmpty()) {
            if (isDebug()) return new java.math.BigInteger("1"); // Fallback for testing
            throw new RuntimeException("NODE_PRIVATE_KEY environment variable MUST be set for secure P2P.");
        }
        java.math.BigInteger key;
        try {
            key = new java.math.BigInteger(keyHex.trim(), 16);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("[HC-165] NODE_PRIVATE_KEY is not a hex number");
        }
        // [HC-165] a valid secp256k1 private key is 1 <= k < n
        if (key.signum() <= 0 || key.compareTo(org.bouncycastle.crypto.ec.CustomNamedCurves.getByName("secp256k1").getN()) >= 0)
            throw new IllegalStateException("[HC-165] NODE_PRIVATE_KEY is outside the secp256k1 key range");
        // [O-3] refuse keys derived from published seeds or found in the repository's history
        if (!isDebug() && com.hybrid.blockchain.security.CompromisedKeys.isCompromisedNodeKey(key))
            throw new RuntimeException("NODE_PRIVATE_KEY is a publicly known key; generate a new one with "
                    + "scripts/generate_keys.sh (docs/KEY_ROTATION.md)");
        return key;
    }

    /**
     * Returns whether debug mode is active.
     *
     * @return true if DEBUG=true/1/yes
     */
    public static boolean isDebug() {
        return getBooleanEnv("DEBUG", false);
    }

    /**
     * Returns true when runtime profile indicates production mode.
     */
    public static boolean isProductionProfile() {
        String profile = getEnv("SPRING_PROFILES_ACTIVE", "");
        String nodeEnv = getEnv("NODE_ENV", "");
        return profile.toLowerCase().contains("prod") || "production".equalsIgnoreCase(nodeEnv);
    }

    private Config() {}
}
