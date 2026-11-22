package com.hybrid.blockchain.api;

import com.hybrid.blockchain.Block;
import com.hybrid.blockchain.Blockchain;
import com.hybrid.blockchain.Config;
import com.hybrid.blockchain.Crypto;
import com.hybrid.blockchain.FeeMarket;
import com.hybrid.blockchain.HexUtils;
import com.hybrid.blockchain.Mempool;
import com.hybrid.blockchain.PeerNode;
import com.hybrid.blockchain.PoAConsensus;
import com.hybrid.blockchain.Transaction;
import com.hybrid.blockchain.Validator;
import com.hybrid.blockchain.consensus.PBFTConsensus;
import com.hybrid.blockchain.security.RateLimiter;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.ResponseEntity;
import org.springframework.context.annotation.Bean;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import jakarta.annotation.PostConstruct;
import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@SpringBootApplication
@ComponentScan(basePackages = "com.hybrid")
@RestController
@RequestMapping("/api/v1")
public class IoTRestAPI {

    private static final Logger log = LoggerFactory.getLogger(IoTRestAPI.class);
    /** [HC-056] response bounds for public read endpoints */
    static final int MAX_PAGE = 100;
    static final int MAX_TELEMETRY_RANGE = 10_000;
    static final int MAX_TELEMETRY_RECORDS = 1_000;

    private Blockchain blockchain;
    private Mempool mempool;
    private PoAConsensus poa;
    // Removed ContractVM contractVM;
    private JwtManager jwtManager;
    private IoTDeviceManager deviceManager;
    private MQTTAdapter mqttAdapter;
    private CoAPAdapter coapAdapter;
    private final RateLimiter apiRateLimiter = RateLimiter.Presets.apiLimiter();
    private final RateLimiter transactionSubmitLimiter = new RateLimiter(40, 40, 60000);

    // [HC-164] the CHAIN lock (set in init): it used to be a lock private to this controller, so REST
    // reads of live state ran concurrently with block apply (500s, or values mixed from two heights)
    private java.util.concurrent.locks.ReadWriteLock blockchainLock = new ReentrantReadWriteLock();

    private static Blockchain sharedBlockchain;
    private static PeerNode sharedPeerNode;
    private static PBFTConsensus sharedPbft;

    public static void setNode(Blockchain b, PeerNode p, PBFTConsensus c) {
        sharedBlockchain = b;
        sharedPeerNode = p;
        sharedPbft = c;
    }

    @PostConstruct
    public void init() throws Exception {
        if (sharedBlockchain == null) {
            throw new RuntimeException("IoTRestAPI started without a valid sharedBlockchain. Use App.java to start the node.");
        }

        this.blockchain = sharedBlockchain;
        this.mempool = blockchain.getMempool();
        if (blockchain.getChainLock() != null) this.blockchainLock = blockchain.getChainLock();   // [HC-164]

        // PBFT specific setup
        if (sharedPbft != null) {
            this.poa = null; // We use PBFT now
        }

        this.deviceManager = new IoTDeviceManager();
        this.jwtManager = new JwtManager();
        this.mqttAdapter = new MQTTAdapter(this.blockchain);
        this.coapAdapter = new CoAPAdapter(this.blockchain);
        this.mqttAdapter.start();
        if (Config.NODE_ROLE == Config.NodeRole.GATEWAY) {
            this.coapAdapter.start();
        }
    }
    /**
     * [HC-163] The client address for rate limiting: X-Forwarded-For only when the connection comes
     * from a configured trusted proxy (Config.TRUSTED_PROXIES), otherwise the socket's address.
     */
    static String clientIp(String remoteAddr, String forwardedFor, java.util.Set<String> trustedProxies) {
        if (forwardedFor != null && !forwardedFor.isBlank() && remoteAddr != null && trustedProxies.contains(remoteAddr)) {
            String first = forwardedFor.split(",")[0].trim();
            if (!first.isEmpty()) return first;
        }
        return remoteAddr;
    }

    @Bean
    public HandlerInterceptor apiRateLimitInterceptor() {
        return new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
                String ip = clientIp(request.getRemoteAddr(), request.getHeader("X-Forwarded-For"), Config.TRUSTED_PROXIES);   // [HC-163]

                if (!apiRateLimiter.allowRequest(ip)) {
                    response.setStatus(429);
                    response.setContentType("application/json");
                    response.getWriter().write("{\"error\":\"Rate limit exceeded\"}");
                    return false;
                }
                return true;
            }
        };
    }

    @Autowired
    private MDCCorrelationInterceptor mdcInterceptor;

    @Bean
    public WebMvcConfigurer webMvcConfigurer() {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(mdcInterceptor).addPathPatterns("/api/v1/**", "/metrics");
                registry.addInterceptor(apiRateLimitInterceptor()).addPathPatterns("/api/v1/**");
            }
        };
    }

    private boolean verifyToken(String token, String deviceId) {
        return jwtManager.validateToken(token, deviceId);
    }

    private ResponseEntity<?> unauthorized() {
        return ResponseEntity.status(401).body(Map.of("error", "Unauthorized"));
    }

    private ResponseEntity<?> forbidden() {
        return ResponseEntity.status(403).body(Map.of("error", "Forbidden"));
    }

    private ResponseEntity<?> requireAdmin(String authorizationHeader) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            return unauthorized();
        }
        String token = authorizationHeader.replace("Bearer ", "").trim();
        if (!jwtManager.validateToken(token)) {
            return unauthorized();
        }
        if (!jwtManager.isAdmin(token)) {
            return forbidden();
        }
        return null;
    }

    // ============================================
    // Health Check Endpoints for Docker
    // ============================================

    @GetMapping("/health")
    public ResponseEntity<?> healthCheck() {
        return ResponseEntity.ok(Map.of(
                "status", "ok",
                "height", blockchain != null ? blockchain.getHeight() : -1,
                "peers", sharedPeerNode != null ? sharedPeerNode.getPeers().size() : 0,
                // the node's own clock: block timestamps are checked against it (MAX_TIMESTAMP_DRIFT),
                // and the clock-skew harness uses it to confirm the skew reached the JVM
                "time", System.currentTimeMillis()));
    }

    @GetMapping(value = "/metrics", produces = "text/plain")
    public String metrics() {
        blockchainLock.readLock().lock();
        try {
            if (blockchain == null || blockchain.getMonitor() == null) {
                return "# Monitor not initialized\n";
            }
            com.hybrid.blockchain.monitoring.PrometheusBridge bridge = new com.hybrid.blockchain.monitoring.PrometheusBridge(blockchain.getMonitor());
            return bridge.buildMetrics();
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @GetMapping("/chain/height")
    public ResponseEntity<?> chainHeight() {
        blockchainLock.readLock().lock();
        try {
            return ResponseEntity.ok(Map.of("height", blockchain.getHeight()));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @GetMapping("/ready")
    public ResponseEntity<?> readinessCheck() {
        blockchainLock.readLock().lock();
        try {
            boolean ready = blockchain != null && blockchain.getHeight() >= 0;
            if (ready) {
                return ResponseEntity.ok(Map.of(
                        "status", "ready",
                        "nodeId", Config.NODE_ID,
                        "blockHeight", blockchain.getHeight(),
                        "timestamp", System.currentTimeMillis()));
            } else {
                return ResponseEntity.status(503).body(Map.of(
                        "status", "not ready",
                        "nodeId", Config.NODE_ID));
            }
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @PostMapping("/account/create")
    public ResponseEntity<?> createAccount() throws Exception {
        // [HC-053] This generates the account's PRIVATE KEY on the server and returns it in the
        // HTTP response (the API is plain HTTP): the node operator and anyone on the path learn
        // every key. Debug convenience only; real clients generate keys locally and submit signed
        // transactions.
        if (!Config.isDebug()) {
            return ResponseEntity.status(403).body(Map.of("error",
                    "account/create is disabled outside DEBUG: generate keys on the client"));
        }
        // Production: Use BouncyCastle to ensure secp256k1
        org.bouncycastle.asn1.x9.X9ECParameters ecParams = org.bouncycastle.crypto.ec.CustomNamedCurves
            .getByName(Config.EC_CURVE);
        org.bouncycastle.crypto.params.ECDomainParameters domainParams = new org.bouncycastle.crypto.params.ECDomainParameters(
                ecParams.getCurve(), ecParams.getG(), ecParams.getN(), ecParams.getH());
        org.bouncycastle.crypto.generators.ECKeyPairGenerator generator = new org.bouncycastle.crypto.generators.ECKeyPairGenerator();
        generator.init(new org.bouncycastle.crypto.params.ECKeyGenerationParameters(domainParams,
                new java.security.SecureRandom()));
        org.bouncycastle.crypto.AsymmetricCipherKeyPair kp = generator.generateKeyPair();

        org.bouncycastle.crypto.params.ECPublicKeyParameters pub = (org.bouncycastle.crypto.params.ECPublicKeyParameters) kp
                .getPublic();
        org.bouncycastle.crypto.params.ECPrivateKeyParameters priv = (org.bouncycastle.crypto.params.ECPrivateKeyParameters) kp
                .getPrivate();

        byte[] pubKeyBytes = pub.getQ().getEncoded(true); // compressed
        String address = Crypto.deriveAddress(pubKeyBytes);

        // For internal compatibility, we might still need a java.security.PublicKey if
        // other parts use it
        // but for a "paranoid" design, we should move everything to raw bytes/BC
        // params.
        // Sticking to bytes for now as it's cleaner for serialization.

        String token = jwtManager.issueToken(address);
        deviceManager.registerDevice(address, pubKeyBytes);

        log.info("Created new device account: {}", address);

        return ResponseEntity.ok(Map.of(
                "address", address,
                "publicKey", HexUtils.encode(pubKeyBytes),
                "privateKey", priv.getD().toString(16),
                "token", token));
    }

    @GetMapping("/accounts/{address}")
    public ResponseEntity<?> getAccount(@PathVariable("address") String address,
            @RequestHeader("Authorization") String auth) throws Exception {
        String token = auth.replace("Bearer ", "");
        if (!verifyToken(token, address))
            return unauthorized();

        blockchainLock.readLock().lock();
        try {
            long balance = blockchain.getBalance(address);
            long nonce = blockchain.getState().getNonce(address);
            return ResponseEntity.ok(Map.of(
                    "address", address,
                    "balance", balance,
                    "nonce", nonce));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    /**
     * [HC-054] Retired. It built the transaction on the server WITHOUT any signature, so every
     * request with a sender failed "Invalid signature" (and sender-less ones are refused since
     * HC-016): the endpoint could never submit anything. Clients sign locally and use
     * {@link #submitSignedTransaction}.
     */
    @PostMapping("/transactions/submit")
    public ResponseEntity<?> submitTransaction(@RequestBody(required = false) SubmitTransactionRequest payload,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        return ResponseEntity.status(410).body(Map.of(
                "error", "Unsigned submission is not supported",
                "use", "POST /api/v1/transactions/submit-signed with a client-signed transaction"));
    }

    /**
     * [HC-054] Submits a transaction signed by the client (same JSON the P2P layer uses). The
     * caller's JWT must belong to the transaction's sender; signature, nonce, balance, fee and
     * every other rule are enforced by {@link com.hybrid.blockchain.Blockchain#addTransaction}.
     */
    @PostMapping("/transactions/submit-signed")
    public ResponseEntity<?> submitSignedTransaction(@RequestBody byte[] body,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        if (auth == null || auth.isBlank()) {
            return unauthorized();
        }
        Transaction tx;
        try {
            tx = blockchain.deserializeTransaction(body);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("error", "Malformed transaction JSON"));
        }
        if (tx == null || tx.getFrom() == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "Transaction must have a sender"));
        }
        String token = auth.replace("Bearer ", "").trim();
        if (!verifyToken(token, tx.getFrom())) {
            return unauthorized();
        }
        if (!transactionSubmitLimiter.allowRequest(tx.getFrom())) {
            return ResponseEntity.status(429).body(Map.of("error", "Rate limit exceeded"));
        }
        try {
            blockchain.submitTransaction(tx);   // [HC-104] admit and gossip
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            int status = msg.toLowerCase().contains("rate limit") ? 429 : 400;
            return ResponseEntity.status(status).body(Map.of("error", msg));
        }
        log.info("Signed transaction submitted: {} from {}", tx.getTxid(), tx.getFrom());
        return ResponseEntity.ok(Map.of("txId", tx.getTxid(), "status", "pending", "timestamp", tx.getTimestamp()));
    }

    // ── [HC-085] challenge-response login ─────────────────────────────────────────────────
    // Outside DEBUG nothing issued a token for a key the client already holds (account/create is
    // DEBUG-only and generates the key on the server), so submit-signed and the per-account
    // endpoints were unreachable for real clients.

    private final AuthChallenges authChallenges = new AuthChallenges();
    private static final java.util.regex.Pattern ADDRESS = java.util.regex.Pattern.compile("^h[bq][0-9a-f]{40}$");

    /** Body {address}. Returns a one-time challenge to sign: hashWithDomain("HYBRIDCHAIN-AUTH-v1", address, challenge). */
    @PostMapping("/auth/challenge")
    public ResponseEntity<?> authChallenge(@RequestBody(required = false) Map<String, Object> req,
            HttpServletRequest request) {
        // [HC-163] each client (IP, trusted proxies honoured) holds a bounded share of the store
        String client = request == null ? "" : clientIp(request.getRemoteAddr(), request.getHeader("X-Forwarded-For"), Config.TRUSTED_PROXIES);
        return issueChallenge(req, client);
    }

    /** Direct (non-HTTP) callers: no client address. */
    public ResponseEntity<?> authChallenge(Map<String, Object> req) {
        return issueChallenge(req, "");
    }

    private ResponseEntity<?> issueChallenge(Map<String, Object> req, String client) {
        Object address = req == null ? null : req.get("address");
        if (!(address instanceof String) || !ADDRESS.matcher((String) address).matches()) {
            return ResponseEntity.badRequest().body(Map.of("error", "address required"));
        }
        try {
            byte[] challenge = authChallenges.issue((String) address, client);
            return ResponseEntity.ok(Map.of("challenge", HexUtils.encode(challenge),
                    "expiresInMs", AuthChallenges.TTL_MS, "domain", AuthChallenges.DOMAIN));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(503).body(Map.of("error", "too many pending challenges; retry later"));
        }
    }

    /**
     * Body {address, publicKey, [mldsaPublicKey], challenge, signature} (hex). The challenge must
     * have been issued to address and not used; publicKey must derive address (an hq address
     * needs mldsaPublicKey too); signature is over {@link AuthChallenges#digest}. Any failure is
     * the same 401.
     */
    @PostMapping("/auth/token")
    public ResponseEntity<?> authToken(@RequestBody(required = false) Map<String, Object> req) {
        byte[] pub, challenge, signature, mldsa = null;
        String address;
        try {
            address = (String) req.get("address");
            if (address == null || !ADDRESS.matcher(address).matches()) throw new IllegalArgumentException();
            pub = HexUtils.decode((String) req.get("publicKey"));
            challenge = HexUtils.decode((String) req.get("challenge"));
            signature = HexUtils.decode((String) req.get("signature"));
            if (req.get("mldsaPublicKey") != null) mldsa = HexUtils.decode((String) req.get("mldsaPublicKey"));
        } catch (Exception e) {   // missing field, wrong type, bad hex
            return ResponseEntity.badRequest().body(Map.of("error", "address, publicKey, challenge and signature (hex) required"));
        }
        boolean issued = authChallenges.consume(address, challenge);   // used up before any other check
        boolean bound;
        try {
            bound = Crypto.isHybridAddress(address)
                    ? mldsa != null && Crypto.deriveHybridAddress(pub, mldsa).equals(address)
                    : Crypto.deriveAddress(pub).equals(address);
        } catch (Exception e) {
            bound = false;
        }
        if (!issued || !bound || !Crypto.verify(AuthChallenges.digest(address, challenge), signature, pub)) {
            return unauthorized();
        }
        log.info("Issued token by challenge login: {}", address);
        return ResponseEntity.ok(Map.of("token", jwtManager.issueToken(address), "address", address));
    }

    @GetMapping("/transactions/{txId}")
    public ResponseEntity<?> getTransaction(@PathVariable("txId") String txId) {
        blockchainLock.readLock().lock();
        try {
            // [HC-163] by index (the mempool's map, then txidx:): this public endpoint scanned the
            // mempool and every transaction of the chain on each request
            Transaction pendingTx = mempool.get(txId);
            if (pendingTx != null) return ResponseEntity.ok(pendingTx);
            Map<String, Object> loc = blockchain.getStorage().getTransactionLocation(txId);
            if (loc != null && loc.get("blockHash") instanceof String) {
                Block block = blockchain.getStorage().loadBlockByHash((String) loc.get("blockHash"));
                if (block != null) {
                    for (Transaction tx : block.getTransactions()) {
                        if (tx.getTxid().equals(txId))
                            return ResponseEntity.ok(tx);
                    }
                }
            }
            return ResponseEntity.status(404).body(Map.of("error", "Transaction not found"));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    /** [HC-163] Largest page of pending transactions. */
    static final int MAX_PENDING_PAGE = 100;

    @GetMapping("/transactions/pending")
    public ResponseEntity<?> getPendingTransactions(
            @RequestParam(value = "limit", required = false) Integer limit) {
        // [HC-163] public like every GET (SecurityConfig): the Authorization header it demanded was
        // never verified. The page is bounded (limit was unbounded, and negative threw a 500).
        int n = limit == null ? MAX_PENDING_PAGE : Math.max(1, Math.min(limit, MAX_PENDING_PAGE));
        blockchainLock.readLock().lock();
        try {
            List<Transaction> pending = mempool.getTop(n);
            return ResponseEntity.ok(pending);
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @GetMapping("/blocks/latest")
    public ResponseEntity<?> getLatestBlock() {
        blockchainLock.readLock().lock();
        try {
            return ResponseEntity.ok(blockchain.getLatestBlock());
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @GetMapping("/blocks/height/{height}")
    public ResponseEntity<?> getBlockByHeight(@PathVariable("height") int height) {
        blockchainLock.readLock().lock();
        try {
            // [HC-081] the height is the block INDEX, not a position in the in-memory list: after a
            // restart from a snapshot, or on a pruned node, the list does not start at genesis
            if (height < 0 || height > blockchain.getHeight())
                return ResponseEntity.status(404).body(Map.of("error", "Block not found"));
            List<Block> chain = blockchain.getChain();
            if (!chain.isEmpty()) {
                int pos = height - chain.get(0).getIndex();
                if (pos >= 0 && pos < chain.size() && chain.get(pos).getIndex() == height)
                    return ResponseEntity.ok(chain.get(pos));
            }
            Block stored = blockchain.getStorage().loadBlockByHeight(height);
            if (stored == null || stored.getIndex() != height)
                return ResponseEntity.status(404).body(Map.of("error", "Block not found"));
            return ResponseEntity.ok(stored);
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @GetMapping("/blocks/{hash}")
    public ResponseEntity<?> getBlockByHash(@PathVariable("hash") String hash) {
        blockchainLock.readLock().lock();
        try {
            Block block = blockchain.getStorage().loadBlockByHash(hash);   // [HC-163] by key, not a chain scan
            if (block != null) return ResponseEntity.ok(block);
            return ResponseEntity.status(404).body(Map.of("error", "Block not found"));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @GetMapping("/chain/status")
    public ResponseEntity<?> getChainStatus() {
        blockchainLock.readLock().lock();
        try {
            return ResponseEntity.ok(Map.of(
                "height", blockchain.getHeight(),
                "tipHash", blockchain.getLatestBlock().getHash(),
                "tipTimestamp", blockchain.getLatestBlock().getTimestamp(),
                "difficulty", blockchain.getDifficulty(),
                "mempoolSize", blockchain.getMempool().size()
            ));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @GetMapping("/consensus")
    public ResponseEntity<?> getConsensusStatus() {
        if (sharedPbft != null) {
            return ResponseEntity.ok(Map.of(
                "viewNumber", sharedPbft.getViewNumber(),
                "currentLeader", sharedPbft.getCurrentLeader(),
                "validatorCount", sharedPbft.getValidatorCount(),
                "maxFaultyNodes", sharedPbft.getMaxFaultyNodes(),
                "committedBlocks", sharedPbft.getStats().get("committedBlocks"),
                // [O-2] lets external checkers verify that every node agrees on the jail list
                "jailedValidators", new java.util.TreeSet<>(sharedPbft.getJailedValidators())
            ));
        }
        return ResponseEntity.ok(Map.of("type", "POA"));
    }

    @GetMapping("/proof/{address}")
    public ResponseEntity<?> getAccountProof(@PathVariable("address") String address) {
        blockchainLock.readLock().lock();
        try {
            byte[] proof = blockchain.getState().getCompactAccountProof(address);
            return ResponseEntity.ok(Map.of(
                "address", address,
                "proof", Base64.getEncoder().encodeToString(proof)
            ));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @GetMapping("/network/status")
    public ResponseEntity<?> getNetworkStatus() {
        blockchainLock.readLock().lock();
        try {
            List<Validator> validators = poa != null ? poa.getValidators() : Collections.emptyList();
            return ResponseEntity.ok(Map.of(
                    "nodeId", Config.NODE_ID,
                    "nodeName", Config.NODE_NAME,
                    "isSeed", Config.IS_SEED,
                    "blockHeight", blockchain.getHeight(),
                    "chainHeight", blockchain.getHeight(),
                    "networkId", Config.NETWORK_ID,
                    "protocolVersion", Config.PROTOCOL_VERSION,
                    "validatorCount", validators.size(),
                    "validators", validators.stream()
                            .map(v -> Map.of("id", v.getId()))
                            .collect(Collectors.toList())));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @GetMapping("/network/peers")
    public ResponseEntity<?> getPeers() {
        List<Validator> validators = poa != null ? poa.getValidators() : Collections.emptyList();
        return ResponseEntity.ok(validators.stream()
                .map(Validator::getId)
                .collect(Collectors.toList()));
    }

    @GetMapping("/iot/devices/{deviceId}")
    public ResponseEntity<?> getIoTDevice(@PathVariable("deviceId") String deviceId) {
        blockchainLock.readLock().lock();
        try {
            var record = blockchain.getState().getLifecycleManager().getDeviceRecord(deviceId);
            return ResponseEntity.ok(Map.of(
                    "deviceId", record.getDeviceId(),
                    "status", record.getStatus().name(),
                    "owner", record.getOwner() == null ? "" : record.getOwner(),
                    "manufacturer", record.getManufacturer(),
                    "model", record.getModel(),
                    "firmwareVersion", record.getFirmwareVersion() == null ? "" : record.getFirmwareVersion()));
        } catch (Exception e) {
            return ResponseEntity.status(404).body(Map.of("error", e.getMessage()));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @PostMapping("/contracts/deploy")
    public ResponseEntity<?> deployContract(@RequestBody ContractRequest payload) throws Exception {
        // In a hardened blockchain, deployment is just a transaction with bytecode
        log.info("Contract deployment request received (Stub)");
        return ResponseEntity
                .ok(Map.of("status", "pending", "info", "Sign a Type=CONTRACT transaction locally and POST it to /api/v1/transactions/submit-signed"));
    }

    @PostMapping("/contracts/{address}/call")
    public ResponseEntity<?> callContract(@PathVariable("address") String address,
            @RequestBody ContractRequest payload) throws Exception {
        log.info("Contract call request received (Stub)");
        return ResponseEntity
                .ok(Map.of("status", "pending", "info", "Sign a Type=CONTRACT transaction locally and POST it to /api/v1/transactions/submit-signed"));
    }

    // ============================================
    // Phase 1: Tokenomics & Fee Market
    // ============================================
    @GetMapping("/tokenomics")
    public ResponseEntity<?> getTokenomics() {
        blockchainLock.readLock().lock();
        try {
            long currentReward = com.hybrid.blockchain.Tokenomics.getCurrentReward(blockchain.getHeight() + 1, com.hybrid.blockchain.Tokenomics.getTotalMinted(blockchain));
            return ResponseEntity.ok(Map.of(
                    "maxSupply", com.hybrid.blockchain.Tokenomics.MAX_SUPPLY,
                    "totalMinted", com.hybrid.blockchain.Tokenomics.getTotalMinted(blockchain),
                    "remainingSupply", com.hybrid.blockchain.Tokenomics.getRemainingSupply(blockchain),
                    "currentBlockReward", currentReward,
                    "nextHalvingBlock", com.hybrid.blockchain.Tokenomics.getNextHalvingBlock(blockchain.getHeight())
            ));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @GetMapping("/fee/estimate")
    public ResponseEntity<?> estimateFee() {
        return ResponseEntity.ok(Map.of("baseFee", blockchain.getCurrentBaseFee()));
    }

    // ============================================
    // Phase 2: Transaction Receipts
    // ============================================
    @GetMapping("/tx/{txid}/receipt")
    public ResponseEntity<?> getTransactionReceipt(@PathVariable("txid") String txid) {
        blockchainLock.readLock().lock();
        try {
            var receipt = blockchain.getStorage().loadReceipt(txid);
            if (receipt == null) return ResponseEntity.status(404).body(Map.of("error", "Receipt not found"));
            return ResponseEntity.ok(receipt);
        } catch (Exception e) {
            return ResponseEntity.status(500).body(Map.of("error", e.getMessage()));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @GetMapping("/contracts/{address}/abi")
    public ResponseEntity<?> getContractABI(@PathVariable("address") String address) {
        blockchainLock.readLock().lock();
        try {
            var account = blockchain.getState().getAccount(address);
            if (account == null || account.getAbi() == null) {
                return ResponseEntity.status(404).body(Map.of("error", "ABI not found"));
            }
            return ResponseEntity.ok(account.getAbi());
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    // ============================================
    // Phase 3: Multi-Token Registry
    // ============================================
    @GetMapping("/tokens/{tokenId}")
    public ResponseEntity<?> getTokenInfo(@PathVariable("tokenId") String tokenId) {
        blockchainLock.readLock().lock();
        try {
            var tokenRegistry = blockchain.getTokenRegistry();
            if (tokenRegistry == null || !tokenRegistry.tokenExists(tokenId)) {
                return ResponseEntity.status(404).body(Map.of("error", "Token not found"));
            }
            return ResponseEntity.ok(tokenRegistry.getTokenInfo(tokenId));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @GetMapping("/tokens/{tokenId}/balance/{address}")
    public ResponseEntity<?> getTokenBalance(@PathVariable("tokenId") String tokenId, @PathVariable("address") String address) {
        blockchainLock.readLock().lock();
        try {
            long balance = blockchain.getState().getTokenBalance(address, tokenId);
            return ResponseEntity.ok(Map.of("address", address, "tokenId", tokenId, "balance", balance));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    // ============================================
    // Phase 5: Transaction Indexer
    // ============================================
    @GetMapping("/address/{address}/transactions")
    public ResponseEntity<?> getAddressTransactions(@PathVariable("address") String address,
            @RequestParam(value = "limit", defaultValue = "50") int limit,
            @RequestParam(value = "cursor", required = false) String cursor) {
        // [HC-056] `offset` used to be passed as the storage LIMIT and `limit` was ignored, so the
        // default call returned nothing and a large offset was an unbounded scan. Now: limit is
        // clamped to 1..MAX_PAGE and pagination uses the storage cursor.
        int pageSize = Math.max(1, Math.min(MAX_PAGE, limit));
        blockchainLock.readLock().lock();
        try {
            // [HC-158] the body stays the list of txids; the next page's cursor is a header
            com.hybrid.blockchain.Storage.AddressPage page =
                    blockchain.getStorage().getAddressTransactionPage(address, pageSize, cursor);
            if (page == null) return ResponseEntity.ok(java.util.List.of());
            ResponseEntity.BodyBuilder ok = ResponseEntity.ok();
            if (page.nextCursor != null) ok.header("X-Next-Cursor", page.nextCursor);
            return ok.body(page.txids);
        } catch (Exception e) {
            return ResponseEntity.status(500).body(Map.of("error", e.getMessage()));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    // Explorer aliases
    @GetMapping("/explorer/address/{address}")
    public ResponseEntity<?> explorerAddress(@PathVariable("address") String address,
            @RequestParam(value = "cursor", required = false) String cursor) {
        return getAddressTransactions(address, 50, cursor);   // [HC-056]
    }

    @GetMapping("/explorer/block/{hash}")
    public ResponseEntity<?> explorerBlock(@PathVariable("hash") String hash) {
        return getBlockByHash(hash);
    }

    @GetMapping("/explorer/tx/{txId}")
    public ResponseEntity<?> explorerTx(@PathVariable("txId") String txId) {
        return getTransaction(txId);
    }

    // ============================================
    // Phase 6: Device Telemetry
    // ============================================
    /**
     * The device's contract-visible value (what a contract reads through SensorReadings) and the
     * time of that reading, so a client can check that a late or replayed reading did not overwrite
     * a newer one (HC-097). 404 if no device-authenticated numeric reading was ever recorded.
     */
    @GetMapping("/devices/{deviceId}/reading")
    public ResponseEntity<?> getDeviceReading(@PathVariable("deviceId") String deviceId) {
        blockchainLock.readLock().lock();
        try {
            long sensor = com.hybrid.blockchain.lifecycle.SensorReadings.sensorId(deviceId);
            long value = blockchain.getState().getLatestReading(sensor);
            if (value == com.hybrid.blockchain.lifecycle.SensorReadings.NO_READING)
                return ResponseEntity.status(404).body(Map.of("error", "no reading recorded for " + deviceId));
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            out.put("deviceId", deviceId);
            out.put("milliValue", value);
            Long time = blockchain.getState().getLatestReadingTime(sensor);
            out.put("readingTime", time);
            out.put("height", blockchain.getHeight());
            return ResponseEntity.ok(out);
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @GetMapping("/devices/{deviceId}/telemetry")
    public ResponseEntity<?> getDeviceTelemetry(@PathVariable("deviceId") String deviceId, @RequestParam(value = "fromBlock", defaultValue = "0") int fromBlock, @RequestParam(value = "toBlock", defaultValue = "-1") int toBlock) {
        blockchainLock.readLock().lock();
        try {
            if (toBlock == -1) toBlock = blockchain.getHeight();
            // [HC-056] bounded range and response: one request could read and decrypt a device's
            // whole history
            if (fromBlock < 0 || toBlock < fromBlock)
                return ResponseEntity.badRequest().body(Map.of("error", "invalid block range"));
            if ((long) toBlock - fromBlock > MAX_TELEMETRY_RANGE)
                return ResponseEntity.badRequest().body(Map.of("error", "range exceeds " + MAX_TELEMETRY_RANGE + " blocks"));
            List<Map<String, Object>> records = blockchain.getStorage().getTelemetry(deviceId, fromBlock, toBlock);
            if (records.size() > MAX_TELEMETRY_RECORDS) records = records.subList(0, MAX_TELEMETRY_RECORDS);
            return ResponseEntity.ok(records);
        } catch (Exception e) {
            return ResponseEntity.status(500).body(Map.of("error", e.getMessage()));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    // ============================================
    // Phase 7: Checkpoints
    // ============================================
    @GetMapping("/checkpoint/latest")
    public ResponseEntity<?> getLatestCheckpoint() {
        blockchainLock.readLock().lock();
        try {
            var cp = blockchain.getStorage().loadLatestCheckpoint();
            if (cp == null) return ResponseEntity.status(404).body(Map.of("error", "No checkpoints found"));
            return ResponseEntity.ok(cp);
        } catch (Exception e) {
            return ResponseEntity.status(500).body(Map.of("error", e.getMessage()));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @GetMapping("/checkpoint/{height}")
    public ResponseEntity<?> getCheckpointByHeight(@PathVariable("height") int height) {
        blockchainLock.readLock().lock();
        try {
            var cp = blockchain.getStorage().loadCheckpointAtHeight(height);
            if (cp == null) return ResponseEntity.status(404).body(Map.of("error", "Checkpoint not found"));
            return ResponseEntity.ok(cp);
        } catch (Exception e) {
            return ResponseEntity.status(500).body(Map.of("error", e.getMessage()));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    // ============================================
    // Admin Endpoints (require authentication)
    // ============================================

    @GetMapping("/admin/status")
    public ResponseEntity<?> adminStatus(@RequestHeader(value = "Authorization", required = false) String auth) {
        ResponseEntity<?> authCheck = requireAdmin(auth);
        if (authCheck != null) {
            return authCheck;
        }
        blockchainLock.readLock().lock();
        try {
            return ResponseEntity.ok(Map.of(
                    "nodeId", Config.NODE_ID,
                    "height", blockchain.getHeight(),
                    "difficulty", blockchain.getDifficulty(),
                    "totalMinted", blockchain.getTotalMinted(),
                    "mempoolSize", mempool.size(),
                    "peers", sharedPeerNode != null ? sharedPeerNode.getPeers().size() : 0,
                    "paused", blockchain != null ? blockchain.isPaused() : false,
                    "timestamp", System.currentTimeMillis()));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @PostMapping("/admin/node/pause")
    public ResponseEntity<?> adminPauseNode(@RequestHeader(value = "Authorization", required = false) String auth) {
        ResponseEntity<?> authCheck = requireAdmin(auth);
        if (authCheck != null) {
            return authCheck;
        }
        blockchainLock.writeLock().lock();
        try {
            blockchain.setPaused(true);
            log.info("Node PAUSED by admin");
            return ResponseEntity.ok(Map.of("status", "paused"));
        } finally {
            blockchainLock.writeLock().unlock();
        }
    }

    @PostMapping("/admin/node/resume")
    public ResponseEntity<?> adminResumeNode(@RequestHeader(value = "Authorization", required = false) String auth) {
        ResponseEntity<?> authCheck = requireAdmin(auth);
        if (authCheck != null) {
            return authCheck;
        }
        blockchainLock.writeLock().lock();
        try {
            blockchain.setPaused(false);
            log.info("Node RESUMED by admin");
            return ResponseEntity.ok(Map.of("status", "resumed"));
        } finally {
            blockchainLock.writeLock().unlock();
        }
    }

    // [HC-086] POST /admin/config/update was removed: it changed block size and block time on this
    // node only. Network parameters are final in Config and change by protocol upgrade.

   @GetMapping("/admin/peers")
public ResponseEntity<?> adminPeers(@RequestHeader(value = "Authorization", required = false) String auth) {
    ResponseEntity<?> authCheck = requireAdmin(auth);
    if (authCheck != null) {
        return authCheck;
    }
    if (sharedPeerNode == null) {
        Map<String, Object> resp = new HashMap<>();
        resp.put("peers", Collections.emptyList());
        return ResponseEntity.ok(resp);
    }

    List<Map<String, Object>> peerList = sharedPeerNode.getPeers().stream()
            .map(p -> {
                Map<String, Object> map = new HashMap<>();
                map.put("id", p.getId() != null ? p.getId() : "unknown");
                map.put("address", p.getAddress() != null ? p.getAddress() : "unknown");
                map.put("port", p.getPort());
                return map;
            })
            .collect(Collectors.toList());

    Map<String, Object> response = new HashMap<>();
    response.put("peers", peerList);
    response.put("count", peerList.size());

    return ResponseEntity.ok(response);
}

    @PostMapping("/admin/broadcast-block")
    public ResponseEntity<?> adminBroadcastBlock(@RequestHeader(value = "Authorization", required = false) String auth,
            @RequestBody Map<String, Object> payload) {
        ResponseEntity<?> authCheck = requireAdmin(auth);
        if (authCheck != null) {
            return authCheck;
        }
        try {
            // This endpoint allows forcing a block broadcast to the network
            // Used for testing consensus recovery scenarios
            blockchainLock.readLock().lock();
            try {
                Block latestBlock = blockchain.getLatestBlock();
                if (sharedPeerNode != null) {
                    sharedPeerNode.broadcastBlock(latestBlock);
                    return ResponseEntity.ok(Map.of(
                            "status", "broadcasted",
                            "blockHash", latestBlock.getHash(),
                            "blockHeight", latestBlock.getIndex()));
                } else {
                    return ResponseEntity.status(400).body(Map.of("error", "PeerNode not initialized"));
                }
            } finally {
                blockchainLock.readLock().unlock();
            }
        } catch (Exception e) {
            log.error("Failed to broadcast block: {}", e.getMessage());
            return ResponseEntity.status(500).body(Map.of("error", e.getMessage()));
        }
    }

    @DeleteMapping("/admin/peers/{peerId}")
    public ResponseEntity<?> adminDisconnectPeer(@RequestHeader(value = "Authorization", required = false) String auth,
            @PathVariable("peerId") String peerId) {
        ResponseEntity<?> authCheck = requireAdmin(auth);
        if (authCheck != null) {
            return authCheck;
        }
        try {
            if (sharedPeerNode == null) {
                return ResponseEntity.status(400).body(Map.of("error", "PeerNode not initialized"));
            }

            sharedPeerNode.disconnectPeer(peerId);
            log.info("Disconnected peer: {}", peerId);

            return ResponseEntity.ok(Map.of(
                    "status", "disconnected",
                    "peerId", peerId));
        } catch (Exception e) {
            log.error("Failed to disconnect peer {}: {}", peerId, e.getMessage());
            return ResponseEntity.status(500).body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/admin/metrics")
public ResponseEntity<?> adminMetrics(@RequestHeader(value = "Authorization", required = false) String auth) {
    ResponseEntity<?> authCheck = requireAdmin(auth);
    if (authCheck != null) {
        return authCheck;
    }
    blockchainLock.readLock().lock();
    try {
        com.hybrid.blockchain.monitoring.BlockchainMonitor monitor = blockchain.getMonitor();
        if (monitor == null) {
            Map<String, Object> resp = new HashMap<>();
            resp.put("error", "Monitor not initialized");
            return ResponseEntity.status(400).body(resp);
        }

        com.hybrid.blockchain.monitoring.BlockchainMonitor.Dashboard dashboard = monitor.getDashboard();
        Map<String, Object> resp = new HashMap<>();
        resp.put("nodeId", dashboard.getNodeId());  // Use getter
        resp.put("uptime", dashboard.getUptime());  // Use getter
        resp.put("timestamp", System.currentTimeMillis());

        return ResponseEntity.ok(resp);
    } catch (Exception e) {
        log.error("Failed to retrieve metrics: {}", e.getMessage());
        Map<String, Object> resp = new HashMap<>();
        resp.put("error", e.getMessage());
        return ResponseEntity.status(500).body(resp);
    } finally {
        blockchainLock.readLock().unlock();
    }
}

    // ============================================
    // Phase 8: AI Features
    // ============================================
    @GetMapping("/ai/threat-scores")
    public ResponseEntity<?> getPredictiveThreatScores() {
        return ResponseEntity.ok(com.hybrid.blockchain.ai.PredictiveThreatScorer.getInstance().getAllScores());
    }

    // ============================================
    // AI/ML Endpoints (Task 3)
    // ============================================

    /**
     * GET /api/v1/chain/tip
     * Returns the hash of the current chain tip (used by docker-test.sh).
     */
    @GetMapping("/chain/tip")
    public ResponseEntity<?> getChainTip() {
        blockchainLock.readLock().lock();
        try {
            return ResponseEntity.ok(Map.of(
                    "hash",   blockchain.getLatestBlock().getHash(),
                    "height", blockchain.getHeight()));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    /**
     * GET /api/v1/ai/anomalies/{deviceId}
     * Returns the Z-score anomaly detection statistics for a device.
     */
    @GetMapping("/ai/anomalies/{deviceId}")
    public ResponseEntity<?> getAnomalyStats(@PathVariable("deviceId") String deviceId) {
        com.hybrid.blockchain.ai.TelemetryAnomalyDetector.AnomalyStats stats =
                com.hybrid.blockchain.ai.TelemetryAnomalyDetector.getInstance().getStats(deviceId);
        if (stats == null) {
            return ResponseEntity.status(404).body(Map.of("error", "No telemetry data for device " + deviceId));
        }
        return ResponseEntity.ok(Map.of(
                "deviceId",             stats.deviceId,
                "totalChecked",         stats.totalChecked,
                "anomaliesDetected",    stats.anomaliesDetected,
                "lastValue",            stats.lastValue,
                "lastZScore",           stats.lastZScore,
                "lastDetectedAt",       stats.lastDetectedTimestamp,
                "windowSize",           com.hybrid.blockchain.ai.TelemetryAnomalyDetector.getInstance().getWindowSize(deviceId)));
    }

    /**
     * GET /api/v1/ai/anomalies
     * Returns anomaly stats for all known devices.
     */
    @GetMapping("/ai/anomalies")
    public ResponseEntity<?> getAllAnomalyStats() {
        var all = com.hybrid.blockchain.ai.TelemetryAnomalyDetector.getInstance().getAllStats();
        return ResponseEntity.ok(all.entrySet().stream()
                .collect(java.util.stream.Collectors.toMap(
                        Map.Entry::getKey,
                        e -> Map.of(
                                "totalChecked",      e.getValue().totalChecked,
                                "anomaliesDetected", e.getValue().anomaliesDetected,
                                "lastZScore",        e.getValue().lastZScore))));
    }

    /**
     * GET /api/v1/consensus/reputation
     * Returns the reputation scores for all known validators.
     */
    @GetMapping("/consensus/reputation")
    public ResponseEntity<?> getValidatorReputation() {
        if (sharedPbft == null) {
            return ResponseEntity.status(503).body(Map.of("error", "PBFT not initialized"));
        }
        return ResponseEntity.ok(Map.of(
                "reputations",    sharedPbft.getReputationMap(),
                "currentLeader",  sharedPbft.getCurrentLeader(),
                "viewNumber",     sharedPbft.getViewNumber()));
    }

    /**
     * POST /api/v1/ai/federated/submit
     * Body: {"nodeId":"...", "weights":[1.0, 2.0, ...]}
     * Submits a local model weight update from a node.
     */
    @PostMapping("/ai/federated/submit")
    public ResponseEntity<?> submitFederatedUpdate(@RequestBody Map<String, Object> payload,
            @RequestHeader(value = "Authorization", required = false) String auth) {
        try {
            String nodeId = (String) payload.get("nodeId");
            if (nodeId == null || nodeId.isBlank())
                return ResponseEntity.status(400).body(Map.of("error", "nodeId is required"));
            // [HC-055] the update must come from the node it names: any authenticated caller could
            // submit updates for ANY nodeId and skew the aggregated model
            if (auth == null || !verifyToken(auth.replace("Bearer ", "").trim(), nodeId))
                return unauthorized();
            // [HC-170] FL participants are the validators. Any client could log in with a fresh key
            // (HC-085 challenge login) and contribute: k self-made identities controlled any robust
            // aggregate and each kept 10 MB of node memory
            com.hybrid.blockchain.Consensus fc = blockchain.getConsensus();
            if (fc == null || !fc.isValidator(nodeId))
                return ResponseEntity.status(403).body(Map.of("error", "only validators submit federated updates"));

            @SuppressWarnings("unchecked")
            java.util.List<Number> rawWeights = (java.util.List<Number>) payload.get("weights");
            if (rawWeights == null || rawWeights.isEmpty())
                return ResponseEntity.status(400).body(Map.of("error", "weights array is required"));

            double[] weights = new double[rawWeights.size()];
            for (int i = 0; i < weights.length; i++) weights[i] = rawWeights.get(i).doubleValue();

            com.hybrid.blockchain.ai.FederatedLearningManager.getInstance().submitUpdate(nodeId, weights);

            return ResponseEntity.ok(Map.of(
                    "status",         "accepted",
                    "nodeId",         nodeId,
                    "weightCount",    weights.length,
                    "pendingUpdates", com.hybrid.blockchain.ai.FederatedLearningManager.getInstance().getPendingUpdateCount()));
        } catch (Exception e) {
            return ResponseEntity.status(500).body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * GET /api/v1/ai/federated/model
     * Returns the latest aggregated model and its SHA-256 hash.
     */
    @GetMapping("/ai/federated/model")
    public ResponseEntity<?> getFederatedModel() {
        com.hybrid.blockchain.ai.FederatedLearningManager mgr =
                com.hybrid.blockchain.ai.FederatedLearningManager.getInstance();
        double[] model = mgr.getCurrentModel();
        return ResponseEntity.ok(Map.of(
                "round",                 mgr.getRoundNumber(),
                "modelHash",             mgr.getCurrentModelHash(),
                "weightCount",           model.length,
                "pendingUpdates",        mgr.getPendingUpdateCount(),
                "lastAggregatedAt",      mgr.getLastAggregatedTimestamp(),
                "model",                 model.length <= 256 ? model : "[truncated — too large to inline]"));
    }

    /**
     * GET /api/v1/ai/fee-prediction?txCount=N&blockTimeMs=M
     * Predicts the optimal fee for a transaction using OLS regression.
     */
    @GetMapping("/ai/fee-prediction")
    public ResponseEntity<?> predictFee(
            @RequestParam(value = "txCount",    defaultValue = "10")  long txCount,
            @RequestParam(value = "blockTimeMs", defaultValue = "0")  long blockTimeMs) {
        blockchainLock.readLock().lock();
        try {
            int validatorCount = (sharedPbft != null) ? sharedPbft.getValidatorCount() : 0;
            long predicted = blockchain.getFeeMarket().predictOptimalFee(txCount, blockTimeMs, blockchain.getStorage(), validatorCount);
            long current   = blockchain.getFeeMarket().getCurrentBaseFee(blockchain.getStorage());
            return ResponseEntity.ok(Map.of(
                    "predictedFee",  predicted,
                    "currentBaseFee",current,
                    "inputTxCount",  txCount,
                    "inputBlockTimeMs", blockTimeMs));
        } finally {
            blockchainLock.readLock().unlock();
        }
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<?> handleException(Exception e) {
        log.error("Error occurred: {}", e.getMessage(), e);
        return ResponseEntity.status(500).body(Map.of(
                "error", e.getMessage()));
    }

    public static class SubmitTransactionRequest {
        private String from;
        private String to;
        private long amount = 0;
        private long fee = 0;
        private String data = "";
        private Transaction.Type type;

        // getters/setters
        public String getFrom() {
            return from;
        }

        public void setFrom(String from) {
            this.from = from;
        }

        public String getTo() {
            return to;
        }

        public void setTo(String to) {
            this.to = to;
        }

        public long getAmount() {
            return amount;
        }

        public void setAmount(long amount) {
            this.amount = amount;
        }

        public long getFee() {
            return fee;
        }

        public void setFee(long fee) {
            this.fee = fee;
        }

        public String getData() {
            return data;
        }

        public void setData(String data) {
            this.data = data;
        }

        public Transaction.Type getType() {
            return type;
        }

        public void setType(Transaction.Type type) {
            this.type = type;
        }
    }

    public static class ContractRequest {
        private String code;
        private Map<String, Object> state = new HashMap<>();

        public String getCode() {
            return code;
        }

        public void setCode(String code) {
            this.code = code;
        }

        public Map<String, Object> getState() {
            return state;
        }

        public void setState(Map<String, Object> state) {
            this.state = state;
        }
    }
}
